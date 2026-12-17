package com.synapse.wa.crypto

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/**
 * Unit-level enforcement mirroring `:app:forbiddenCryptoCheck` so forbidden primitives
 * (RSA, ECB, MD5, SHA-1, DES, `java.util.Random`, hardcoded keys) fail unit tests immediately.
 */
class ForbiddenCryptoPrimitiveTest {
    @Test
    fun `production source sets contain zero forbidden cryptographic primitives`() {
        val appRoot = resolveAppRoot()
        val prodDirs =
            listOf(
                File(appRoot, "src/main/java"),
                File(appRoot, "src/main/kotlin"),
                File(appRoot, "src/localOffline/java"),
                File(appRoot, "src/localOffline/kotlin"),
                File(appRoot, "src/cloudOptIn/java"),
                File(appRoot, "src/cloudOptIn/kotlin"),
            )

        val violations = mutableListOf<String>()
        prodDirs.filter { it.exists() }.forEach { dir ->
            dir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val found = scanCodeForForbiddenPrimitives(file.relativeTo(appRoot).path, file.readText())
                    violations += found
                }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `detector catches synthetic forbidden primitives`() {
        val samples =
            listOf(
                """val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")""",
                """val kpg = KeyPairGenerator.getInstance("RSA")""",
                """val md = MessageDigest.getInstance("MD5")""",
                """val sha1 = MessageDigest.getInstance("SHA-1")""",
                """val des = Cipher.getInstance("DES/CBC/PKCS5Padding")""",
                """val rng = java.util.Random()""",
                """val spec = SecretKeySpec("hardcoded-secret-key".toByteArray(), "AES")""",
            )
        for (sample in samples) {
            val hits = scanCodeForForbiddenPrimitives("crypto/Sample.kt", sample)
            assertThat(hits).isNotEmpty()
        }
    }

    private fun resolveAppRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "src/main").exists()) {
            cwd
        } else {
            File(cwd, "app")
        }
    }

    private fun scanCodeForForbiddenPrimitives(
        relativePath: String,
        sourceText: String,
    ): List<String> {
        val blockCommentRegex = Regex("/\\*.*?\\*/", setOf(RegexOption.DOT_MATCHES_ALL))
        val lineCommentRegex = Regex("//.*$")
        val rsaPattern =
            "\\b(KeyPairGenerator|KeyFactory|Cipher|Signature|KeyGenerator)\\.getInstance" +
                "\\s*\\(\\s*\"[^\"]*RSA[^\"]*\"|\"[^\"]*RSA/ECB|\"[^\"]*RSA/None|" +
                "KeyProperties\\.KEY_ALGORITHM_RSA"
        val weakDigestPattern =
            "\\b(MessageDigest|Mac|SecretKeyFactory|Cipher|Signature)\\.getInstance" +
                "\\s*\\(\\s*\"[^\"]*(MD5|SHA-?1|DES|DESede|RC4)[^\"]*\"|" +
                "KeyProperties\\.DIGEST_(MD5|SHA1)"
        val rules =
            listOf(
                "RSA" to Regex(rsaPattern, RegexOption.IGNORE_CASE),
                "ECB" to
                    Regex(
                        """\bCipher\.getInstance\s*\(\s*"[^"]*/ECB/[^"]*"|KeyProperties\.BLOCK_MODE_ECB""",
                        RegexOption.IGNORE_CASE,
                    ),
                "MD5/SHA-1/DES/RC4" to Regex(weakDigestPattern, RegexOption.IGNORE_CASE),
                "java.util.Random" to Regex("""\bjava\.util\.Random\b"""),
                "kotlin.random.Random" to Regex("""\bkotlin\.random\.Random\b"""),
                "HardcodedSecretKeySpec" to
                    Regex(
                        """\bSecretKeySpec\s*\(\s*(?:"[^"]+"\.(?:toByteArray|encodeToByteArray)|byteArrayOf\s*\()""",
                    ),
            )
        val sensitiveMarkers = listOf("/crypto/", "/security/", "/prefs/", "/domain/")
        val normalized = relativePath.replace('\\', '/')
        val stripped = sourceText.replace(blockCommentRegex, "")
        val hits = mutableListOf<String>()
        stripped.lines().forEachIndexed { idx, line ->
            val codeOnly = line.replace(lineCommentRegex, "")
            rules.forEach { (label, regex) ->
                if (label == "kotlin.random.Random" && sensitiveMarkers.none { normalized.contains(it) }) {
                    return@forEach
                }
                if (regex.containsMatchIn(codeOnly)) {
                    hits += "$relativePath:${idx + 1} [$label]: ${codeOnly.trim()}"
                }
            }
        }
        return hits
    }
}
