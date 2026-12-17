package com.synapse.wa.domain.spam

import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.data.db.TtlTargetType

/** Built-in spam keyword/regex rules and TTL retention presets seeded on first launch. */
object DefaultRulePacks {
    fun builtInSpamRules(nowMs: Long): List<SpamRuleEntity> =
        listOf(
            SpamRuleEntity(
                ruleId = "builtin_promo_offers",
                name = "Promotional Offer & Discount",
                pattern =
                    """\b(offer|discount|promo|promotional|sale|flat\s+\d+%|""" +
                        """cashback|coupon|limited\s+time|deal\s+of\s+the\s+day|clearance)\b""",
                isRegex = true,
                weight = 0.45f,
                isEnabled = true,
                isBuiltIn = true,
                updatedAtMs = nowMs,
            ),
            SpamRuleEntity(
                ruleId = "builtin_prize_scam",
                name = "Giveaway & Instant Loan Bait",
                pattern =
                    """\b(congratulations|you\s+won|win\s+(?:big|now|cash|prize)|""" +
                        """claim\s+now|free\s+gift|lucky\s+winner|instant\s+loan|guaranteed\s+returns)\b""",
                isRegex = true,
                weight = 0.65f,
                isEnabled = true,
                isBuiltIn = true,
                updatedAtMs = nowMs,
            ),
            SpamRuleEntity(
                ruleId = "builtin_cta_urgency",
                name = "Click-Here & Opt-Out Marketing",
                pattern =
                    """\b(click\s+here|tap\s+link|subscribe\s+now|reply\s+stop|""" +
                        """opt\s+out|unsubscribe|shop\s+now|book\s+now)\b""",
                isRegex = true,
                weight = 0.35f,
                isEnabled = true,
                isBuiltIn = true,
                updatedAtMs = nowMs,
            ),
            SpamRuleEntity(
                ruleId = "builtin_crypto_betting",
                name = "Betting & Crypto Signal Blast",
                pattern =
                    """\b(airdrop|presale|double\s+your|casino|jackpot|""" +
                        """spin\s+&?\s*win|teen\s+patti|rummy\s+bonus)\b""",
                isRegex = true,
                weight = 0.65f,
                isEnabled = true,
                isBuiltIn = true,
                updatedAtMs = nowMs,
            ),
        )

    fun builtInTtlRules(nowMs: Long): List<TtlRuleEntity> =
        listOf(
            TtlRuleEntity(
                ruleId = "ttl_promo_14d",
                name = "Flagged Promo Older Than 14 Days",
                targetType = TtlTargetType.PROMO_FLAGGED,
                retentionDays = 14,
                isEnabled = true,
                excludeAllowlisted = true,
                excludePinned = true,
                updatedAtMs = nowMs,
            ),
            TtlRuleEntity(
                ruleId = "ttl_inactive_dm_60d",
                name = "Inactive DMs Older Than 60 Days",
                targetType = TtlTargetType.INACTIVE_DM,
                retentionDays = 60,
                isEnabled = false,
                excludeAllowlisted = true,
                excludePinned = true,
                updatedAtMs = nowMs,
            ),
        )
}
