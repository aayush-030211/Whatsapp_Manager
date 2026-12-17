package com.synapse.wa.security

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.logging.PiiRedactingTimberTree
import com.synapse.wa.data.db.AttributionSignalEntity
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.CleanupItemEntity
import com.synapse.wa.data.db.CleanupRunEntity
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.LearnedAttributionHintEntity
import com.synapse.wa.data.db.SortedFileEntity
import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.TtlRuleEntity
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SecurityAndPrivacyAuditTest {
    @Test
    fun `manifest enforces zero INTERNET, allowBackup false, and bound service permissions`() {
        val manifest = locateFile("app/src/main/AndroidManifest.xml", "src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val xmlText = manifest.readText()

        // Ensure INTERNET is only present with tools:node="remove"
        val usesPerms = doc.getElementsByTagName("uses-permission")
        for (i in 0 until usesPerms.length) {
            val node = usesPerms.item(i)
            val name = node.attributes.getNamedItem("android:name")?.nodeValue
            if (name == "android.permission.INTERNET") {
                val toolsNode = node.attributes.getNamedItem("tools:node")?.nodeValue
                assertThat(toolsNode).isEqualTo("remove")
            }
            // BIND_* must NEVER be declared as <uses-permission>
            assertThat(name).doesNotContain("BIND_NOTIFICATION_LISTENER_SERVICE")
            assertThat(name).doesNotContain("BIND_ACCESSIBILITY_SERVICE")
        }

        val appNode = doc.getElementsByTagName("application").item(0)
        assertThat(appNode.attributes.getNamedItem("android:allowBackup")?.nodeValue).isEqualTo("false")

        // Verify every internal receiver is explicitly exported=false
        val receivers = doc.getElementsByTagName("receiver")
        assertThat(receivers.length).isEqualTo(3)
        for (idx in 0 until receivers.length) {
            val receiverExported = receivers.item(idx).attributes.getNamedItem("android:exported")?.nodeValue
            assertThat(receiverExported).isEqualTo("false")
        }

        // Verify localOffline merged manifest strips INTERNET cleanly
        val mergedRelPath =
            "build/intermediates/merged_manifest/localOfflineDebug/" +
                "processLocalOfflineDebugMainManifest/AndroidManifest.xml"
        val mergedOffline =
            listOf(File("app/$mergedRelPath"), File(mergedRelPath)).firstOrNull { it.exists() }
        if (mergedOffline != null) {
            assertThat(mergedOffline.readText()).doesNotContain("android.permission.INTERNET")
        }

        // Verify services declare BIND_* permission
        assertThat(xmlText).contains("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")
        assertThat(xmlText).contains("android.permission.BIND_ACCESSIBILITY_SERVICE")
    }

    @Test
    fun `accessibility config is strictly package-scoped to WhatsApp`() {
        val config =
            locateFile(
                "app/src/main/res/xml/accessibility_service_config.xml",
                "src/main/res/xml/accessibility_service_config.xml",
            )
        val text = config.readText()
        assertThat(text).contains("""android:packageNames="com.whatsapp,com.whatsapp.w4b"""")
        assertThat(text).contains("""android:canRetrieveWindowContent="true"""")
    }

    @Test
    fun `room entities contain zero message-body storage fields`() {
        val entities =
            listOf(
                ChatEntity::class.java,
                SortedFileEntity::class.java,
                JunkQueueEntity::class.java,
                SpamRuleEntity::class.java,
                TtlRuleEntity::class.java,
                LearnedAttributionHintEntity::class.java,
                AttributionSignalEntity::class.java,
                CleanupRunEntity::class.java,
                CleanupItemEntity::class.java,
            )
        val forbiddenFieldParts = listOf("body", "message_text", "messagetext", "snippet", "rawcontent")
        for (cls in entities) {
            for (field in cls.declaredFields) {
                val lower = field.name.lowercase()
                for (bad in forbiddenFieldParts) {
                    assertThat(lower).doesNotContain(bad)
                }
            }
        }
    }

    @Test
    fun `timber tree redacts phone numbers, group paths, and message-like tokens`() {
        val raw = "chatTitle=VIP_Deals sender=+91 9876543210 path=Groups/SecretChat/img.jpg body=BuyNow \"Secret Text\""
        val redacted = PiiRedactingTimberTree.redact(raw)
        assertThat(redacted).doesNotContain("VIP_Deals")
        assertThat(redacted).doesNotContain("9876543210")
        assertThat(redacted).doesNotContain("SecretChat")
        assertThat(redacted).doesNotContain("BuyNow")
        assertThat(redacted).doesNotContain("Secret Text")
    }

    private fun locateFile(vararg paths: String): File = paths.map(::File).first { it.exists() }
}
