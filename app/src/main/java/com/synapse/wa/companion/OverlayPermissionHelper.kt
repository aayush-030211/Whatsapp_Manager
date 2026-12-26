package com.synapse.wa.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Manages overlay permission checks, navigation intent extras, and lifecycle control for the
 * opt-in floating WhatsApp companion bubble ([SynapseCompanionOverlayService]).
 */
object OverlayPermissionHelper {
    const val EXTRA_OPEN_ROUTE = "synapse_open_route"
    const val EXTRA_START_VOICE = "synapse_start_voice"

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    /** Returns `true` when this app is permitted to draw overlays above other apps. */
    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Builds the system settings intent to grant overlay permission for this package. */
    fun createOverlayPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:${context.packageName}".toUri(),
        ).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    /**
     * Starts [SynapseCompanionOverlayService] when overlay permission is granted.
     * Returns `false` if permission is missing or the service could not be started.
     */
    fun startOverlay(context: Context): Boolean {
        if (!canDrawOverlays(context)) {
            return false
        }
        val intent = Intent(context, SynapseCompanionOverlayService::class.java)
        return runCatching {
            context.startService(intent)
            true
        }.getOrElse { error ->
            Timber.w(error, "Unable to start companion overlay service")
            false
        }
    }

    /** Stops [SynapseCompanionOverlayService] and removes its floating window. */
    fun stopOverlay(context: Context) {
        val intent = Intent(context, SynapseCompanionOverlayService::class.java)
        runCatching {
            context.stopService(intent)
        }.onFailure { error ->
            Timber.w(error, "Unable to stop companion overlay service")
        }
    }

    internal fun setRunning(running: Boolean) {
        _isRunning.value = running
    }
}
