package com.synapse.wa.service.notification

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.data.db.MediaType
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationMetadataParserTest {
    private val parser = NotificationMetadataParser()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `extracts MessagingStyle group title and media hint cleanly`() {
        val person = Person.Builder().setName("+91 98111 22334").build()
        val style =
            NotificationCompat.MessagingStyle(person)
                .setGroupConversation(true)
                .setConversationTitle("Backend Guild")
                .addMessage("📷 Photo", 50_000L, person)

        val notif =
            NotificationCompat.Builder(context, "wa")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setStyle(style)
                .build()

        val sbn =
            mockk<StatusBarNotification> {
                every { packageName } returns "com.whatsapp"
                every { notification } returns notif
                every { key } returns "0|com.whatsapp|1|null|100"
                every { postTime } returns 50_000L
            }

        val signal = parser.parse(sbn, "salt123")
        assertThat(signal).isNotNull()
        assertThat(signal!!.isGroup).isTrue()
        assertThat(signal.displayTitle).isEqualTo("Backend Guild")
        assertThat(signal.mediaTypeHint).isEqualTo(MediaType.IMAGE)
        assertThat(signal.isUnknownSender).isTrue()
    }

    @Test
    fun `ignores non-WhatsApp packages and group summary notifications`() {
        val summaryNotif =
            NotificationCompat.Builder(context, "wa")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setGroupSummary(true)
                .build()
        val sbnSummary =
            mockk<StatusBarNotification> {
                every { packageName } returns "com.whatsapp"
                every { notification } returns summaryNotif
            }
        assertThat(parser.parse(sbnSummary, "salt")).isNull()

        val foreignSbn =
            mockk<StatusBarNotification> {
                every { packageName } returns "com.telegram.messenger"
                every { notification } returns Notification()
            }
        assertThat(parser.parse(foreignSbn, "salt")).isNull()
    }
}
