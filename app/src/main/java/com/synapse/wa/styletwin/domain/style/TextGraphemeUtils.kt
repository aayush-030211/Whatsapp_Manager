package com.synapse.wa.styletwin.domain.style

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/** Emoji placement relative to the host message text. */
enum class EmojiPosition {
    INLINE,
    END,
    STANDALONE,
}

/** Observed emoji grapheme occurrence preserving ZWJ / skin-tone / variation selectors. */
data class EmojiOccurrence(
    val grapheme: String,
    val position: EmojiPosition,
    val repeatLength: Int,
)

/**
 * Unicode- & ICU-safe grapheme segmentation, emoji cluster extraction,
 * script distribution analysis, and token/context classification supporting multilingual
 * and code-mixed chats (English, Hinglish/Devanagari, Arabic, CJK, Cyrillic, Latin-ext).
 */
object TextGraphemeUtils {
    private val DIRECTIONAL_MARKS = Regex("""[\u200E\u200F\u202A-\u202E\u2066-\u2069]""")
    private val KEYCAP_PATTERN = Regex("""^[#*0-9]\uFE0F?\u20E3$""")

    fun normalizeNfc(raw: String): String {
        val stripped = DIRECTIONAL_MARKS.replace(raw, "")
        return Normalizer.normalize(stripped, Normalizer.Form.NFC)
    }

    /** Segments text into Unicode extended grapheme clusters so ZWJ/skin-tone sequences stay atomic. */
    fun splitGraphemes(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val iterator =
            runCatching { android.icu.text.BreakIterator.getCharacterInstance(android.icu.util.ULocale.ROOT) }
                .getOrNull()
        val result = ArrayList<String>(text.length)
        if (iterator != null) {
            iterator.setText(text)
            var start = iterator.first()
            var end = iterator.next()
            while (end != android.icu.text.BreakIterator.DONE) {
                result += text.substring(start, end)
                start = end
                end = iterator.next()
            }
            return result
        }
        val jvmIter = BreakIterator.getCharacterInstance(Locale.ROOT)
        jvmIter.setText(text)
        var start = jvmIter.first()
        var end = jvmIter.next()
        while (end != BreakIterator.DONE) {
            result += text.substring(start, end)
            start = end
            end = jvmIter.next()
        }
        return result
    }

    fun graphemeLength(text: String): Int = splitGraphemes(text).size

    fun isEmojiGrapheme(grapheme: String): Boolean {
        if (grapheme.isBlank()) return false
        if (KEYCAP_PATTERN.matches(grapheme)) return true
        var i = 0
        var hasEmojiCp = false
        while (i < grapheme.length) {
            val cp = grapheme.codePointAt(i)
            i += Character.charCount(cp)
            if (isPictographicCodePoint(cp)) {
                hasEmojiCp = true
            }
        }
        return hasEmojiCp
    }

    fun extractEmojiOccurrences(text: String): List<EmojiOccurrence> {
        val clusters = splitGraphemes(text)
        if (clusters.isEmpty()) return emptyList()
        val nonBlankClusters = clusters.filter { it.isNotBlank() }
        val nonEmojiPresent = nonBlankClusters.any { !isEmojiGrapheme(it) }
        val lastNonEmojiIdx = nonBlankClusters.indexOfLast { !isEmojiGrapheme(it) }

        val occurrences = mutableListOf<EmojiOccurrence>()
        var idx = 0
        while (idx < nonBlankClusters.size) {
            val g = nonBlankClusters[idx]
            if (!isEmojiGrapheme(g)) {
                idx++
                continue
            }
            var runEnd = idx + 1
            while (runEnd < nonBlankClusters.size && nonBlankClusters[runEnd] == g) {
                runEnd++
            }
            val repeatLen = runEnd - idx
            val position =
                when {
                    !nonEmojiPresent -> EmojiPosition.STANDALONE
                    idx > lastNonEmojiIdx -> EmojiPosition.END
                    else -> EmojiPosition.INLINE
                }
            occurrences += EmojiOccurrence(grapheme = g, position = position, repeatLength = repeatLen)
            idx = runEnd
        }
        return occurrences
    }

    fun detectScriptDistribution(text: String): Map<String, Float> {
        val counts = LinkedHashMap<String, Int>()
        var total = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isWhitespace(cp) || isCommonPunctuation(cp)) continue
            val bucket =
                if (isPictographicCodePoint(cp)) {
                    "Emoji"
                } else {
                    when (Character.UnicodeScript.of(cp)) {
                        Character.UnicodeScript.LATIN -> "Latin"
                        Character.UnicodeScript.DEVANAGARI -> "Devanagari"
                        Character.UnicodeScript.ARABIC -> "Arabic"
                        Character.UnicodeScript.HAN,
                        Character.UnicodeScript.HIRAGANA,
                        Character.UnicodeScript.KATAKANA,
                        Character.UnicodeScript.HANGUL,
                        -> "CJK"
                        Character.UnicodeScript.CYRILLIC -> "Cyrillic"
                        else -> "Other"
                    }
                }
            counts[bucket] = (counts[bucket] ?: 0) + 1
            total++
        }
        if (total == 0) return emptyMap()
        return counts.mapValues { (_, c) -> c.toFloat() / total.toFloat() }
    }

    fun detectContextTag(text: String): String {
        val lower = text.lowercase()
        return when {
            LAUGH_CONTEXT_REGEX.containsMatchIn(lower) || lower.contains("😂") || lower.contains("🤣") -> "LAUGH"
            THANKS_CONTEXT_REGEX.containsMatchIn(lower) || lower.contains("🙏") -> "THANKS"
            GREETING_CONTEXT_REGEX.containsMatchIn(lower) -> "GREETING"
            AGREEMENT_CONTEXT_REGEX.containsMatchIn(lower) -> "AGREEMENT"
            lower.contains("?") -> "QUESTION"
            else -> "CASUAL"
        }
    }

    private fun isPictographicCodePoint(cp: Int): Boolean =
        cp in 0x1F300..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x1F1E6..0x1F1FF ||
            cp == 0x200D ||
            cp == 0xFE0F

    private fun isCommonPunctuation(cp: Int): Boolean {
        val type = Character.getType(cp)
        return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
            type == Character.DASH_PUNCTUATION.toInt() ||
            type == Character.START_PUNCTUATION.toInt() ||
            type == Character.END_PUNCTUATION.toInt() ||
            type == Character.OTHER_PUNCTUATION.toInt()
    }

    private val LAUGH_CONTEXT_REGEX = Regex("""\b(ha(ha)+|lmao|lmfao|lol|rofl|jaja+|xd+|hehe+)\b""")
    private val THANKS_CONTEXT_REGEX = Regex("""\b(thanks|thx|ty|shukriya|dhanyawad|gracias)\b""")
    private val GREETING_CONTEXT_REGEX = Regex("""\b(hi|hey|hello|yo|sup|namaste|gm|gn|morning|hola|salam)\b""")
    private val AGREEMENT_CONTEXT_REGEX = Regex("""\b(ok|okay|haan|ha|yes|yep|sure|done|aight|bet|sahi|bilkul)\b""")
}
