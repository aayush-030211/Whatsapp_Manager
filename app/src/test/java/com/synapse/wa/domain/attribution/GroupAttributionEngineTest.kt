package com.synapse.wa.domain.attribution

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.data.db.AttributionSignalEntity
import com.synapse.wa.data.db.AttributionStatus
import com.synapse.wa.data.db.LearnedAttributionHintEntity
import com.synapse.wa.data.db.MediaType
import org.junit.Test

class GroupAttributionEngineTest {
    private val engine = GroupAttributionEngine()

    private fun candidate(
        modifiedMs: Long = 100_000L,
        type: MediaType = MediaType.IMAGE,
    ) = MediaCandidate(
        sourceUri = "file:///WhatsApp/Media/WhatsApp Images/IMG-1.jpg",
        sourcePath = "/sdcard/WhatsApp/Media/WhatsApp Images/IMG-1.jpg",
        fileName = "IMG-1.jpg",
        sourceSubdir = "WhatsApp Images",
        sourcePackageHint = "com.whatsapp",
        mediaType = type,
        sizeBytes = 123_456L,
        modifiedAtMs = modifiedMs,
    )

    @Test
    fun `attributes uniquely matched media notification inside 10s window`() {
        val signal =
            AttributionSignalEntity(
                chatKey = "g1",
                chatTitle = "Core Team",
                sourcePackage = "com.whatsapp",
                isGroup = true,
                mediaTypeHint = MediaType.IMAGE,
                postedAtMs = 95_000L,
                expiresAtMs = 695_000L,
            )
        val decision = engine.attribute(candidate(), listOf(signal), emptyList())
        assertThat(decision.status).isEqualTo(AttributionStatus.AUTO_ATTRIBUTED)
        assertThat(decision.assignedGroupTitle).isEqualTo("Core Team")
        assertThat(decision.confidence).isAtLeast(0.70f)
    }

    @Test
    fun `falls back to Unsorted when multiple groups clash in window`() {
        val s1 =
            AttributionSignalEntity(
                1L,
                "g1",
                "Team Alpha",
                "com.whatsapp",
                true,
                MediaType.IMAGE,
                94_000L,
                694_000L,
            )
        val s2 =
            AttributionSignalEntity(
                2L,
                "g2",
                "Team Beta",
                "com.whatsapp",
                true,
                MediaType.IMAGE,
                96_000L,
                696_000L,
            )
        val decision = engine.attribute(candidate(), listOf(s1, s2), emptyList())
        assertThat(decision.status).isEqualTo(AttributionStatus.UNSORTED)
        assertThat(decision.assignedGroupTitle).isEqualTo("Unsorted")
        assertThat(decision.reason).isEqualTo("AMBIGUOUS_WINDOW")
    }

    @Test
    fun `falls back to Unsorted for muted chats with zero signals`() {
        val decision = engine.attribute(candidate(), emptyList(), emptyList())
        assertThat(decision.status).isEqualTo(AttributionStatus.UNSORTED)
        assertThat(decision.reason).isEqualTo("NO_NOTIFICATION_SIGNAL")
    }

    @Test
    fun `uses dominant learned pattern override when manual reassignments reach threshold`() {
        val cand = candidate(modifiedMs = 1_700_000_000_000L, type = MediaType.DOCUMENT)
        val hour =
            java.time.Instant.ofEpochMilli(cand.modifiedAtMs)
                .atZone(java.time.ZoneId.systemDefault())
                .hour
        val hints =
            listOf(
                LearnedAttributionHintEntity(
                    1L,
                    "WhatsApp Documents",
                    MediaType.DOCUMENT,
                    hour,
                    "g_ops",
                    hitCount = 6,
                    lastUsedAtMs = 1L,
                ),
                LearnedAttributionHintEntity(
                    2L,
                    "WhatsApp Documents",
                    MediaType.DOCUMENT,
                    hour,
                    "g_other",
                    hitCount = 1,
                    lastUsedAtMs = 1L,
                ),
            )
        val decision = engine.attribute(cand, emptyList(), hints, mapOf("g_ops" to "Ops Invoices"))
        assertThat(decision.status).isEqualTo(AttributionStatus.AUTO_ATTRIBUTED)
        assertThat(decision.assignedGroupTitle).isEqualTo("Ops Invoices")
        assertThat(decision.reason).isEqualTo("LEARNED_PATTERN_OVERRIDE")
    }
}
