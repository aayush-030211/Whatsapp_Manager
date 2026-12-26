package com.synapse.wa

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.synapse.wa.companion.OverlayPermissionHelper
import com.synapse.wa.data.storage.MediaStoreContentObserver
import com.synapse.wa.service.notification.SynapseNotificationListener
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.storage.WorkScheduler
import com.synapse.wa.styletwin.service.StyleTwinNotificationHelper
import com.synapse.wa.ui.navigation.SynapseAppShell
import com.synapse.wa.ui.theme.SynapseTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Single-activity Compose host wiring edge-to-edge Aurora Glass styling,
 * ON_RESUME permission re-evaluation, floating bubble deep-links, and lifecycle hooks.
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject
    lateinit var permissionManager: PermissionManager

    @Inject
    lateinit var mediaStoreContentObserver: MediaStoreContentObserver

    private val openStyleTwinState = mutableStateOf(false)
    private val initialRouteState = mutableStateOf<String?>(null)
    private val startVoiceOnBrainState = mutableStateOf(false)
    private val launchRequestIdState = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyLaunchIntent(intent)
        setContent {
            SynapseTheme {
                SynapseAppShell(
                    openStyleTwin = openStyleTwinState.value,
                    initialRoute = initialRouteState.value,
                    startVoiceOnBrain = startVoiceOnBrainState.value,
                    launchRequestId = launchRequestIdState.intValue,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            permissionManager.refresh()
            val autoScanEnabled =
                withContext(Dispatchers.IO) {
                    WorkScheduler.isPeriodicReconcileEnabled(this@MainActivity)
                }
            if (permissionManager.snapshot.value.isStorageReady && autoScanEnabled) {
                mediaStoreContentObserver.register()
            } else {
                mediaStoreContentObserver.unregister()
            }
            if (permissionManager.snapshot.value.hasNotificationListener) {
                runCatching {
                    NotificationListenerService.requestRebind(
                        ComponentName(this@MainActivity, SynapseNotificationListener::class.java),
                    )
                }
            }
        }
    }

    private fun applyLaunchIntent(sourceIntent: Intent?) {
        val openTwin =
            sourceIntent?.hasExtra(StyleTwinNotificationHelper.EXTRA_OPEN_CHAT_KEY) == true ||
                sourceIntent?.hasExtra(StyleTwinNotificationHelper.EXTRA_OPEN_DRAFT_ID) == true
        val requestedRoute =
            sourceIntent?.getStringExtra(OverlayPermissionHelper.EXTRA_OPEN_ROUTE)
                ?.takeIf { it.isNotBlank() }
        val startVoice =
            sourceIntent?.getBooleanExtra(OverlayPermissionHelper.EXTRA_START_VOICE, false) == true

        openStyleTwinState.value = openTwin
        initialRouteState.value = requestedRoute
        startVoiceOnBrainState.value = startVoice
        launchRequestIdState.intValue += 1
    }
}
