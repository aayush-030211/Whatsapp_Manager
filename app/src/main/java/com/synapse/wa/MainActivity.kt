package com.synapse.wa

import android.content.ComponentName
import android.os.Bundle
import android.service.notification.NotificationListenerService
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.synapse.wa.data.storage.MediaStoreContentObserver
import com.synapse.wa.service.notification.SynapseNotificationListener
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.styletwin.service.StyleTwinNotificationHelper
import com.synapse.wa.ui.navigation.SynapseAppShell
import com.synapse.wa.ui.theme.SynapseTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Single-activity Compose host wiring edge-to-edge monochrome styling,
 * ON_RESUME permission re-evaluation, and listener/observer lifecycle hooks.
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject
    lateinit var permissionManager: PermissionManager

    @Inject
    lateinit var mediaStoreContentObserver: MediaStoreContentObserver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val openTwin =
            intent?.hasExtra(StyleTwinNotificationHelper.EXTRA_OPEN_CHAT_KEY) == true ||
                intent?.hasExtra(StyleTwinNotificationHelper.EXTRA_OPEN_DRAFT_ID) == true
        setContent {
            SynapseTheme {
                SynapseAppShell(openStyleTwin = openTwin)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            permissionManager.refresh()
            if (permissionManager.snapshot.value.isStorageReady) {
                mediaStoreContentObserver.register()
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
}
