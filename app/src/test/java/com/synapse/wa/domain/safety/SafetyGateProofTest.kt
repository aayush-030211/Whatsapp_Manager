package com.synapse.wa.domain.safety

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SafetyGateProofTest {
    private class FakeUiOrigin(override val holdDurationMs: Long) : UiHoldGestureOrigin

    @Test
    fun `rejects non-UI caller from creating HoldConfirmationProof`() {
        val result = HoldConfirmationProof.fromUiOrigin(FakeUiOrigin(1500L), 100_000L)
        assertThat(result).isInstanceOf(AppResult.Failure::class.java)
        val err = (result as AppResult.Failure).error
        assertThat(err.code).isEqualTo("SAFETY_GATE_REJECTED")
    }

    @Test
    fun `enforces hold duration, selection cap, expiry, and single-use consumption`() {
        var currentMs = 1_000_000L
        val timeProvider =
            object : TimeProvider {
                override val clock: Clock
                    get() = Clock.fixed(Instant.ofEpochMilli(currentMs), ZoneOffset.UTC)
            }
        val gate = CleanupConfirmationGate(timeProvider)

        // Insufficient hold
        val shortProof = HoldConfirmationProof(holdDurationMs = 900L, issuedAtMs = currentMs)
        assertThat(gate.mintToken(shortProof, listOf(1L), isDryRun = false, maxChatsPerRun = 10))
            .isInstanceOf(AppResult.Failure::class.java)

        // Exceeds maxChatsPerRun
        val validProof = HoldConfirmationProof(holdDurationMs = 1_200L, issuedAtMs = currentMs)
        assertThat(gate.mintToken(validProof, listOf(1L, 2L, 3L), isDryRun = false, maxChatsPerRun = 2))
            .isInstanceOf(AppResult.Failure::class.java)

        // Empty selection rejected
        assertThat(gate.mintToken(validProof, emptyList(), isDryRun = false, maxChatsPerRun = 10))
            .isInstanceOf(AppResult.Failure::class.java)

        // Valid mint & single-use consume
        val minted = gate.mintToken(validProof, listOf(1L, 2L), isDryRun = false, maxChatsPerRun = 10)
        assertThat(minted).isInstanceOf(AppResult.Success::class.java)
        val token = (minted as AppResult.Success).value

        assertThat(gate.consumeToken(token)).isInstanceOf(AppResult.Success::class.java)
        // Second consume MUST fail
        assertThat(gate.consumeToken(token)).isInstanceOf(AppResult.Failure::class.java)

        // Expiry check
        val minted2 =
            (
                gate.mintToken(validProof, listOf(5L), isDryRun = true, maxChatsPerRun = 10)
                    as AppResult.Success
            ).value
        currentMs += CleanupConfirmationGate.TOKEN_TTL_MS + 1L
        assertThat(gate.consumeToken(minted2)).isInstanceOf(AppResult.Failure::class.java)
    }

    @Test
    fun `proves no non-UI background service or rule engine references safety gate or automator`() {
        val projectRoot = locateJavaRoot()
        val forbiddenDirs =
            listOf(
                "com/synapse/wa/service/notification",
                "com/synapse/wa/service/storage",
                "com/synapse/wa/domain/spam",
                "com/synapse/wa/domain/ttl",
                "com/synapse/wa/data",
            )
        val forbiddenTokens =
            listOf(
                "CleanupConfirmationGate",
                "ConfirmToken",
                "HoldConfirmationProof",
                "CleanupOrchestrator",
                "WhatsAppUiAutomator",
                "UiHoldGestureOrigin",
            )
        val violations =
            forbiddenDirs
                .map { File(projectRoot, it) }
                .filter { it.exists() }
                .flatMap { collectReferenceViolations(it, forbiddenTokens) }
        assertThat(violations).isEmpty()
    }

    private fun collectReferenceViolations(
        dir: File,
        forbiddenTokens: List<String>,
    ): List<String> =
        dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val text = file.readText()
                forbiddenTokens.filter { text.contains(it) }.map { "${file.name} references $it" }
            }
            .toList()

    private fun locateJavaRoot(): File {
        val candidates =
            listOf(
                File("app/src/main/java"),
                File("src/main/java"),
            )
        return candidates.first { it.exists() }
    }
}
