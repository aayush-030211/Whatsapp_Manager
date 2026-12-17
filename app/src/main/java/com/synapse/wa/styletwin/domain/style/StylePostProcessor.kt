package com.synapse.wa.styletwin.domain.style

import com.synapse.wa.styletwin.domain.ml.RetrievedExchangePair
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** Granular style-fidelity breakdown scoring `[0f..1f]` with targeted failure hints. */
data class StyleFidelityScore(
    val totalScore: Float,
    val lengthScore: Float,
    val punctuationScore: Float,
    val emojiScore: Float,
    val lexiconScore: Float,
    val antiCopyScore: Float,
    val maxCopySimilarity: Float,
    val failureHints: List<String>,
)

/**
 * Deterministic style post-processor and fidelity scorer.
 * Strips corporate AI fillers, aligns casing/trailing periods/emoji density/max length,
 * and scores fidelity across length, punctuation, emoji, lexicon, and anti-copy ceiling.
 */
@Singleton
class StylePostProcessor
    @Inject
    constructor() {
        fun align(
            rawDraft: String,
            profile: ResolvedStyleProfile?,
            styleBias: Float = 0f,
        ): String {
            var cleaned = stripAiBoilerplate(rawDraft).trim()
            if (cleaned.isEmpty()) return ""

            val parts =
                cleaned.split(SPLIT_DELIMITER_REGEX)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .take(3)
            val entity = profile?.profile
            val lowercaseTarget = (entity?.lowercaseRatio ?: 0.5f) + (styleBias * 0.2f)
            val dropPeriodTarget = entity?.periodDropRate ?: 0.7f
            val maxCharsPerBubble = ((entity?.p75Length ?: 60).coerceAtLeast(24) * 1.35f).toInt()

            val alignedParts =
                parts.mapIndexed { idx, part ->
                    var text = part
                    if (lowercaseTarget >= 0.72f) {
                        text = lowercasePreservingAllCapsAndI(text)
                    }
                    if (dropPeriodTarget >= 0.65f && text.endsWith(".") && !text.endsWith("...")) {
                        text = text.dropLast(1).trimEnd()
                    }
                    if (TextGraphemeUtils.graphemeLength(text) > maxCharsPerBubble) {
                        text = truncateAtWordOrGrapheme(text, maxCharsPerBubble)
                    }
                    if (idx == parts.lastIndex && profile != null) {
                        text = alignEmojiPresence(text, profile, styleBias)
                    }
                    text
                }.filter { it.isNotEmpty() }

            cleaned = alignedParts.joinToString(" ||| ")
            return cleaned
        }

        fun score(
            draft: String,
            profile: ResolvedStyleProfile?,
            exemplars: List<RetrievedExchangePair>,
            allowExactRetrieved: Boolean,
        ): StyleFidelityScore {
            val cleanDraft = draft.replace("|||", " ").trim()
            if (cleanDraft.isEmpty()) {
                return StyleFidelityScore(0f, 0f, 0f, 0f, 0f, 0f, 1f, listOf("Empty draft"))
            }
            val entity =
                profile?.profile ?: return StyleFidelityScore(0.75f, 0.8f, 0.8f, 0.8f, 0.7f, 1f, 0f, emptyList())
            val hints = mutableListOf<String>()
            val lengthScore = scoreLength(cleanDraft, entity, hints)
            val punctuationScore = scorePunctuation(cleanDraft, entity, hints)
            val emojiScore = scoreEmoji(cleanDraft, profile, hints)
            val lexiconScore = scoreLexicon(cleanDraft, profile)
            val (antiCopyScore, maxSim) = scoreAntiCopy(cleanDraft, exemplars, allowExactRetrieved, hints)
            val total =
                (
                    lengthScore * 0.25f +
                        punctuationScore * 0.20f +
                        emojiScore * 0.20f +
                        lexiconScore * 0.20f +
                        antiCopyScore * 0.15f
                ).coerceIn(0f, 1f)
            return StyleFidelityScore(
                totalScore = total,
                lengthScore = lengthScore,
                punctuationScore = punctuationScore,
                emojiScore = emojiScore,
                lexiconScore = lexiconScore,
                antiCopyScore = antiCopyScore,
                maxCopySimilarity = maxSim,
                failureHints = hints,
            )
        }

        private fun scoreLength(
            cleanDraft: String,
            entity: com.synapse.wa.styletwin.data.db.StyleProfileEntity,
            hints: MutableList<String>,
        ): Float {
            val targetMed = entity.medianLength.coerceAtLeast(8).toFloat()
            val actualLen = TextGraphemeUtils.graphemeLength(cleanDraft).toFloat()
            val relDiff = abs(actualLen - targetMed) / maxOf(targetMed, 18f)
            val lengthScore = (1f - (relDiff * 0.75f)).coerceIn(0f, 1f)
            if (lengthScore < 0.6f) {
                hints += "Target ~${entity.medianLength} chars"
            }
            return lengthScore
        }

        private fun scorePunctuation(
            cleanDraft: String,
            entity: com.synapse.wa.styletwin.data.db.StyleProfileEntity,
            hints: MutableList<String>,
        ): Float {
            val letters = cleanDraft.filter { it.isLetter() }
            val draftLower = letters.isNotEmpty() && letters.all { it.isLowerCase() }
            val caseMatch =
                when {
                    entity.lowercaseRatio >= 0.7f -> if (draftLower) 1f else 0.35f
                    entity.lowercaseRatio <= 0.25f -> if (!draftLower) 1f else 0.4f
                    else -> 0.85f
                }
            val endsWithPeriod = cleanDraft.endsWith(".") && !cleanDraft.endsWith("...")
            val periodMatch = if (entity.periodDropRate >= 0.65f && endsWithPeriod) 0.4f else 0.95f
            val punctuationScore = caseMatch * 0.55f + periodMatch * 0.45f
            if (punctuationScore < 0.65f) {
                hints +=
                    if (entity.lowercaseRatio >= 0.7f) {
                        "Use casual lowercase without trailing period"
                    } else {
                        "Match casing"
                    }
            }
            return punctuationScore
        }

        private fun scoreEmoji(
            cleanDraft: String,
            profile: ResolvedStyleProfile,
            hints: MutableList<String>,
        ): Float {
            val entity = profile.profile
            val emojis = TextGraphemeUtils.extractEmojiOccurrences(cleanDraft)
            val hasEmoji = emojis.isNotEmpty()
            val favs = profile.emojis.map { it.grapheme }.toSet()
            val favBonus = if (emojis.any { it.grapheme in favs }) 0.25f else 0f
            val emojiScore =
                when {
                    entity.emojiPerMsgRate >= 0.35f -> ((if (hasEmoji) 0.75f else 0.25f) + favBonus).coerceAtMost(1f)
                    entity.emojiPerMsgRate <= 0.08f -> if (!hasEmoji) 1f else 0.4f
                    else -> 0.85f
                }
            if (emojiScore < 0.65f && favs.isNotEmpty()) {
                hints += "Include favorite emoji (${favs.first()})"
            }
            return emojiScore
        }

        private fun scoreLexicon(
            cleanDraft: String,
            profile: ResolvedStyleProfile,
        ): Float {
            val draftScripts = TextGraphemeUtils.detectScriptDistribution(cleanDraft)
            val scriptCosine = cosineMaps(draftScripts, profile.scriptMix)
            val draftLowerTokens = WORD_REGEX.findAll(cleanDraft.lowercase()).map { it.value }.toSet()
            val lexiconPool = (profile.topSlang + profile.laughTokens + profile.greetings).toSet()
            val lexBonus = if (lexiconPool.isEmpty() || draftLowerTokens.any { it in lexiconPool }) 1f else 0.55f
            return (scriptCosine * 0.65f + lexBonus * 0.35f).coerceIn(0f, 1f)
        }

        private fun scoreAntiCopy(
            cleanDraft: String,
            exemplars: List<RetrievedExchangePair>,
            allowExactRetrieved: Boolean,
            hints: MutableList<String>,
        ): Pair<Float, Float> {
            val maxSim =
                exemplars.maxOfOrNull { ex ->
                    normalizedSimilarity(cleanDraft.lowercase(), ex.entity.userReply.lowercase())
                } ?: 0f
            val antiCopyScore =
                if (!allowExactRetrieved && maxSim > 0.85f) {
                    hints += "Avoid verbatim copy of exemplar"
                    0.1f
                } else {
                    1f - (maxSim * 0.35f)
                }
            return antiCopyScore to maxSim
        }

        private fun stripAiBoilerplate(raw: String): String {
            var s = raw.trim()
            for (prefixRegex in AI_BOILERPLATE_PREFIXES) {
                s = prefixRegex.replaceFirst(s, "")
            }
            s = s.removePrefix("\"").removeSuffix("\"")
            return s.trim()
        }

        private fun lowercasePreservingAllCapsAndI(text: String): String {
            val tokens = text.split(' ')
            return tokens.joinToString(" ") { tok ->
                if (tok == "I" || (tok.length >= 2 && tok.all { it.isUpperCase() })) {
                    tok
                } else {
                    tok.lowercase()
                }
            }
        }

        private fun alignEmojiPresence(
            text: String,
            profile: ResolvedStyleProfile,
            styleBias: Float,
        ): String {
            val rate = (profile.profile.emojiPerMsgRate + styleBias * 0.25f).coerceIn(0f, 1f)
            val existing = TextGraphemeUtils.extractEmojiOccurrences(text)
            if (rate >= 0.35f && existing.isEmpty()) {
                val fav = profile.emojis.firstOrNull()?.grapheme ?: return text
                return "$text $fav"
            }
            if (rate <= 0.05f && existing.isNotEmpty()) {
                return existing.fold(text) { acc, occ -> acc.replace(occ.grapheme, "") }.replace("  ", " ").trim()
            }
            return text
        }

        private fun truncateAtWordOrGrapheme(
            text: String,
            maxGraphemes: Int,
        ): String {
            val clusters = TextGraphemeUtils.splitGraphemes(text)
            if (clusters.size <= maxGraphemes) return text
            val sliced = clusters.take(maxGraphemes).joinToString("")
            val lastSpace = sliced.lastIndexOf(' ')
            return if (lastSpace > maxGraphemes / 2) sliced.substring(0, lastSpace).trimEnd() else sliced.trimEnd()
        }

        private fun cosineMaps(
            a: Map<String, Float>,
            b: Map<String, Float>,
        ): Float {
            if (a.isEmpty() || b.isEmpty()) return 0.6f
            var dot = 0f
            var normA = 0f
            var normB = 0f
            for ((k, v) in a) {
                normA += v * v
                dot += v * (b[k] ?: 0f)
            }
            for (v in b.values) normB += v * v
            val denom = kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB)
            return if (denom > 1e-6f) (dot / denom).coerceIn(0f, 1f) else 0.5f
        }

        fun normalizedSimilarity(
            s1: String,
            s2: String,
        ): Float {
            val maxLen = maxOf(s1.length, s2.length)
            if (maxLen == 0) return 1f
            if (s1 == s2) return 1f
            val dist = levenshtein(s1, s2)
            return (1f - (dist.toFloat() / maxLen.toFloat())).coerceIn(0f, 1f)
        }

        private fun levenshtein(
            a: String,
            b: String,
        ): Int {
            val m = a.length
            val n = b.length
            val dp = IntArray(n + 1) { it }
            for (i in 1..m) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..n) {
                    val temp = dp[j]
                    dp[j] =
                        if (a[i - 1] == b[j - 1]) {
                            prev
                        } else {
                            1 + minOf(prev, dp[j], dp[j - 1])
                        }
                    prev = temp
                }
            }
            return dp[n]
        }

        companion object {
            private val SPLIT_DELIMITER_REGEX = Regex("""\s*(?:\|\|\||<SPLIT>)\s*""")
            private val WORD_REGEX = Regex("""[\p{L}\p{N}_']+""")
            private val AI_BOILERPLATE_PREFIXES =
                listOf(
                    Regex("""^(?i)(?:Certainly|Sure|Of course|Here(?:'s| is) a draft)[:!,\s]*"""),
                    Regex("""^(?i)As an AI[^.?!]*[.?!]\s*"""),
                    Regex("""^(?i)I(?:'d| would) be happy to help[!.,\s]*"""),
                    Regex("""^(?i)USER_REPLY_DRAFT:\s*"""),
                )
        }
    }
