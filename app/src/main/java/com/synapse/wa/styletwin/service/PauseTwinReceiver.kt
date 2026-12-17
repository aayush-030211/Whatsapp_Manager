package com.synapse.wa.styletwin.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Non-exported receiver immediately halts all scheduled & pending Style Twin actions on tap. */
@AndroidEntryPoint
class PauseTwinReceiver : BroadcastReceiver() {
    @Inject
    lateinit var consentRepository: ConsentRepository

    @Inject
    lateinit var replyCache: NotificationReplyCache

    @Inject
    lateinit var notificationHelper: StyleTwinNotificationHelper

    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        if (intent?.action != ACTION_PAUSE_TWIN) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                consentRepository.setGlobalPause(true)
                replyCache.clearAll()
                notificationHelper.dismissAll()
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE_TWIN = "com.synapse.wa.styletwin.ACTION_PAUSE_TWIN"
    }
}
