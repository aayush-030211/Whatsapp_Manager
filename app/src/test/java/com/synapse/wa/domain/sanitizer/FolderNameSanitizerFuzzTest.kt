package com.synapse.wa.domain.sanitizer

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppResult
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FolderNameSanitizerFuzzTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sanitizer = FolderNameSanitizer()

    @Test
    fun `strips dangerous filesystem chars and traversal sequences`() {
        val hostileInputs =
            listOf(
                "../../etc/passwd",
                "..\\..\\Windows\\System32",
                "Group/With:Invalid*?\"<>|Chars",
                "...",
                ".",
                "..",
                "CON",
                "prn",
                "NUL",
                "COM1",
                "LPT9",
                "\u0000\u0007\u001F",
                "\u202Egpj.exe",
                "   .   ",
                "____",
            )
        val root = tempFolder.newFolder("SynapseWA_Groups")
        for (raw in hostileInputs) {
            val sanitized = sanitizer.sanitize(raw)
            assertThat(sanitized).isNotEmpty()
            assertThat(sanitized).doesNotContain("..")
            assertThat(sanitized).doesNotContain("/")
            assertThat(sanitized).doesNotContain("\\")
            assertThat(sanitized).doesNotContain("\u202E")

            val childResult = sanitizer.ensureSafeChild(root, raw, "../../evil.jpg")
            assertThat(childResult).isInstanceOf(AppResult.Success::class.java)
            val resolved = (childResult as AppResult.Success).value
            assertThat(resolved.canonicalPath).startsWith(root.canonicalPath + File.separator)
        }
    }

    @Test
    fun `handles emoji, RTL Arabic, long UTF8 names, and identical group collisions`() {
        val emoji = sanitizer.sanitize("🔥 Crypto & Dev 🚀")
        assertThat(emoji).contains("Crypto")

        val rtl = sanitizer.sanitize("مجموعة الأخبار التقنية")
        assertThat(rtl).isNotEmpty()

        val huge = "A".repeat(300)
        val trimmed = sanitizer.sanitize(huge)
        assertThat(trimmed.toByteArray(Charsets.UTF_8).size).isAtMost(64)

        val g1 = sanitizer.sanitize("Family", collisionKey = "com.whatsapp:G:111")
        val g2 = sanitizer.sanitize("Family", collisionKey = "com.whatsapp.w4b:G:222")
        assertThat(g1).isNotEqualTo(g2)
        assertThat(g1).startsWith("Family_")
        assertThat(g2).startsWith("Family_")
    }

    @Test
    fun `fuzzes 60 randomized adversarial strings without escaping root`() {
        val root = tempFolder.newFolder("FuzzRoot")
        val fragments =
            listOf(
                "../", "..\\", "/", "\\", ":", "*", "?", "\"", "<", ">", "|",
                "\u0000", "\u202E", "CON", "αβγ", "🔥", " ",
            )
        for (seed in 0 until 60) {
            val fuzzed =
                buildString {
                    repeat((seed % 7) + 1) { idx ->
                        append(fragments[(seed * 13 + idx * 7) % fragments.size])
                    }
                }
            val result = sanitizer.ensureSafeChild(root, fuzzed, "$fuzzed.mp4")
            assertThat(result).isInstanceOf(AppResult.Success::class.java)
            val file = (result as AppResult.Success).value
            assertThat(file.canonicalPath).startsWith(root.canonicalPath + File.separator)
        }
    }
}
