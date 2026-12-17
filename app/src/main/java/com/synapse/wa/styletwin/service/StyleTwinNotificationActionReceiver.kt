package com.synapse.wa.styletwin.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.styletwin.data.db.DraftAuditDao
import com.synapse.wa.styletwin.data.db.DraftOutcome
import com.synapse.wa.styletwin.domain.consent.ExplicitReplyApprovalOrigin
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Non-exported receiver processing explicit user Send or Dismiss taps from Style Twin notifications. */
@AndroidEntryPoint
class StyleTwinNotificationActionReceiver : BroadcastReceiver() {
    @Inject
    lateinit var deliveryCoordinator: ReplyDeliveryCoordinator

    @Inject
    lateinit var draftAuditDao: DraftAuditDao

    @Inject
    lateinit var timeProvider: TimeProvider

    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        val action = intent?.action ?: return
        val draftId = intent.getStringExtra(EXTRA_DRAFT_ID) ?: return
        val chatKey = intent.getStringExtra(EXTRA_CHAT_KEY) ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (action) {
                    ACTION_DISMISS_DRAFT -> {
                        draftAuditDao.updateDraftOutcome(draftId, DraftOutcome.REJECTED, null)
                    }
                    ACTION_SEND_DRAFT -> {
                        val draft = draftAuditDao.getDraftById(draftId)
                        if (draft != null && draft.safetyBlockedReason == null) {
                            deliveryCoordinator.executeApprovedDraft(
                                draftId = draftId,
                                chatKey = chatKey,
                                finalText = draft.generatedText,
                                uiOrigin = ExplicitReplyApprovalOrigin("NOTIFICATION_SEND", timeProvider.nowMs()),
                            )
                        }
                    }
                }
                if (notifId > 0 && context != null) {
                    runCatching {
                        context.getSystemService(NotificationManager::class.java)?.cancel(notifId)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_SEND_DRAFT = "com.synapse.wa.styletwin.ACTION_SEND_DRAFT"
        const val ACTION_DISMISS_DRAFT = "com.synapse.wa.styletwin.ACTION_DISMISS_DRAFT"
        const val EXTRA_DRAFT_ID = "extra_draft_id"
        const val EXTRA_CHAT_KEY = "extra_chat_key"
        const val EXTRA_NOTIFICATION_ID = "extra_notif_id"
    }
}
