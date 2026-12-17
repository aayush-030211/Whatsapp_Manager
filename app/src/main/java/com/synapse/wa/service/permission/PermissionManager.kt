package com.synapse.wa.service.permission

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.service.accessibility.SynapseAccessibilityService
import com.synapse.wa.service.notification.SynapseNotificationListener
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Storage permission posture distinguishing primary All-Files from SAF/Media fallback. */
enum class StorageAccessTier {
    MANAGE_EXTERNAL_STORAGE,
    SAF_WITH_READ_MEDIA,
    NONE,
}

/** Reactive permission snapshot refreshed on every Activity `ON_RESUME` lifecycle transition. */
data class PermissionSnapshot(
    val storageTier: StorageAccessTier = StorageAccessTier.NONE,
    val hasAllFilesAccess: Boolean = false,
    val hasSafTreeGrant: Boolean = false,
    val hasReadMediaPermissions: Boolean = false,
    val hasPostNotifications: Boolean = false,
    val hasNotificationListener: Boolean = false,
    val hasAccessibilityEnabled: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = false,
    val isSideloadInstalled: Boolean = true,
) {
    val isStorageReady: Boolean
        get() = storageTier != StorageAccessTier.NONE

    val isFullyArmed: Boolean
        get() = isStorageReady && hasNotificationListener && hasAccessibilityEnabled && hasPostNotifications
}

/**
 * Evaluates system permissions & service bindings and builds safe Settings intents
 * with OEM fallbacks (including Android 13+ Restricted Settings guidance).
 */
@Singleton
class PermissionManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val preferencesDataStore: SynapsePreferencesDataStore,
    ) {
        private val _snapshot = MutableStateFlow(PermissionSnapshot())
        val snapshot: StateFlow<PermissionSnapshot> = _snapshot.asStateFlow()

        /** Re-evaluates all permission & bound-service states. Call on `ON_RESUME`. */
        suspend fun refresh() {
            val prefs = preferencesDataStore.preferencesFlow.first()
            val hasAllFiles = runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            val hasSaf = !prefs.safTreeUri.isNullOrBlank() && hasPersistedTreeGrant(prefs.safTreeUri)
            val hasReadMedia = hasReadMediaGrants()
            val storageTier =
                when {
                    hasAllFiles -> StorageAccessTier.MANAGE_EXTERNAL_STORAGE
                    hasSaf && hasReadMedia -> StorageAccessTier.SAF_WITH_READ_MEDIA
                    hasSaf -> StorageAccessTier.SAF_WITH_READ_MEDIA
                    else -> StorageAccessTier.NONE
                }
            val hasNotif =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            val hasListener =
                NotificationManagerCompat
                    .getEnabledListenerPackages(context)
                    .contains(context.packageName)
            val hasA11y = isAccessibilityServiceEnabled()
            val pm = context.getSystemService(PowerManager::class.java)
            val batteryIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false

            _snapshot.value =
                PermissionSnapshot(
                    storageTier = storageTier,
                    hasAllFilesAccess = hasAllFiles,
                    hasSafTreeGrant = hasSaf,
                    hasReadMediaPermissions = hasReadMedia,
                    hasPostNotifications = hasNotif,
                    hasNotificationListener = hasListener,
                    hasAccessibilityEnabled = hasA11y,
                    isBatteryOptimizationIgnored = batteryIgnored,
                    isSideloadInstalled = detectSideloadedInstall(),
                )
        }

        /** Primary intent for `MANAGE_EXTERNAL_STORAGE`, falling back to global all-files settings. */
        fun buildAllFilesAccessIntents(): List<Intent> =
            listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                },
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                buildAppInfoIntent(),
            )

        /** Opens notification listener detail settings (with generic fallback). */
        fun buildNotificationListenerIntents(): List<Intent> {
            val detail =
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                    putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(context, SynapseNotificationListener::class.java).flattenToString(),
                    )
                }
            return listOf(
                detail,
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                buildAppInfoIntent(),
            )
        }

        /** Opens system accessibility settings. */
        fun buildAccessibilityIntents(): List<Intent> =
            listOf(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                buildAppInfoIntent(),
            )

        /** Opens App Info so the user can toggle Android 13+ "Allow restricted settings". */
        fun buildAppInfoIntent(): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }

        /** SAF tree picker intent targeting WhatsApp media or user-chosen destination root. */
        fun buildSafTreePickerIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                )
            }

        /** Launches the first intent from [candidates] that resolves cleanly on this device. */
        fun launchFirstResolvable(
            activityContext: Context,
            candidates: List<Intent>,
        ): Boolean {
            for (intent in candidates) {
                if (intent.resolveActivity(activityContext.packageManager) != null) {
                    runCatching {
                        activityContext.startActivity(intent)
                        return true
                    }
                }
            }
            return false
        }

        private fun hasPersistedTreeGrant(uriString: String): Boolean {
            val targetUri = runCatching { uriString.toUri() }.getOrNull() ?: return false
            return context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == targetUri && perm.isReadPermission && perm.isWritePermission
            }
        }

        private fun hasReadMediaGrants(): Boolean {
            val perms =
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO,
                )
            return perms.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        }

        private fun isAccessibilityServiceEnabled(): Boolean {
            val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val expectedComponent = ComponentName(context, SynapseAccessibilityService::class.java)
            val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            return enabled.any { info ->
                ComponentName.unflattenFromString(info.id) == expectedComponent
            }
        }

        private fun detectSideloadedInstall(): Boolean {
            val installer =
                runCatching {
                    context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
                }.getOrNull()
            return installer != "com.android.vending"
        }
    }
