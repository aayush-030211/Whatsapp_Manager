package com.synapse.wa.domain.spam

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.data.db.MediaType
import com.synapse.wa.data.db.SpamRuleEntity
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SpamClassifierTableTest(
    private val caseName: String,
    private val body: String,
    private val isUnknownSender: Boolean,
    private val isAllowlisted: Boolean,
    private val expectedSpam: Boolean,
) {
    private val classifier = SpamClassifier()
    private val rules = DefaultRulePacks.builtInSpamRules(nowMs = 1_000L)

    @Test
    fun `evaluates rule pack accurately`() {
        val signal =
            TransientNotificationSignal(
                dedupeKey = "k-$caseName",
                chatKey = "com.whatsapp:D:123",
                sourcePackage = "com.whatsapp",
                displayTitle = if (isUnknownSender) "+91 98765 43210" else "Alice",
                isGroup = false,
                senderSaltedHash = "abc123",
                timestampMs = 2_000L,
                mediaTypeHint = MediaType.IMAGE,
                transientBodyForClassifierOnly = body,
                isUnknownSender = isUnknownSender,
            )
        val result = classifier.classify(signal, rules, isAllowlisted = isAllowlisted)
        assertThat(result.isSpam).isEqualTo(expectedSpam)
        if (isAllowlisted) {
            assertThat(result.totalScore).isEqualTo(0f)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{index}: {0} -> spam={4}")
        fun cases(): Collection<Array<Any>> =
            listOf(
                arrayOf(
                    "promo_plus_cta",
                    "Flash sale! Flat 50% discount, click here to claim!",
                    false,
                    false,
                    true,
                ),
                arrayOf(
                    "prize_scam",
                    "Congratulations you won a free gift! Claim now",
                    false,
                    false,
                    true,
                ),
                arrayOf(
                    "unknown_sender_promo_link",
                    "Limited time offer at https://bit.ly/deals-now",
                    true,
                    false,
                    true,
                ),
                arrayOf(
                    "crypto_airdrop",
                    "Join our airdrop presale now for guaranteed returns",
                    false,
                    false,
                    true,
                ),
                arrayOf(
                    "allowlisted_overrides_spam",
                    "Flash sale 50% discount click here!",
                    true,
                    true,
                    false,
                ),
                arrayOf(
                    "normal_friend_msg",
                    "Hey, are we still meeting at 6pm for coffee?",
                    false,
                    false,
                    false,
                ),
                arrayOf(
                    "known_sender_with_link",
                    "Check out the docs at https://developer.android.com",
                    false,
                    false,
                    false,
                ),
                arrayOf("blank_body", "   ", true, false, false),
            )
    }
}

class SpamClassifierCustomRuleTest {
    @Test
    fun `handles invalid custom regex safely without crashing`() {
        val classifier = SpamClassifier()
        val brokenRule =
            SpamRuleEntity(
                ruleId = "bad",
                name = "Broken Regex",
                pattern = "[unclosed(",
                isRegex = true,
                weight = 0.9f,
                isEnabled = true,
                isBuiltIn = false,
                updatedAtMs = 0L,
            )
        val signal =
            TransientNotificationSignal(
                dedupeKey = "k",
                chatKey = "c",
                sourcePackage = "com.whatsapp",
                displayTitle = "Test",
                isGroup = false,
                senderSaltedHash = "h",
                timestampMs = 10L,
                mediaTypeHint = null,
                transientBodyForClassifierOnly = "hello",
                isUnknownSender = false,
            )
        val result = classifier.classify(signal, listOf(brokenRule), isAllowlisted = false)
        assertThat(result.isSpam).isFalse()
    }
}
