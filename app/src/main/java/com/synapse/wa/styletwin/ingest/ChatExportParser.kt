package com.synapse.wa.styletwin.ingest

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Single message parsed cleanly from a WhatsApp `.txt` or `.zip` export stream. */
data class ParsedExportMessage(
    val timestampMs: Long,
    val senderName: String,
    val body: String,
    val isMediaOmitted: Boolean = false,
)

/** Result summary of a streaming WhatsApp export parse including participant counts. */
data class ParsedChatExport(
    val messages: List<ParsedExportMessage>,
    val participantCounts: Map<String, Int>,
    val skippedSystemLines: Int,
    val omittedMediaCount: Int,
) {
    val participantsSortedByCount: List<Pair<String, Int>>
        get() = participantCounts.entries.sortedByDescending { it.value }.map { it.key to it.value }
}

/**
 * Streaming, zip-bomb-safe parser supporting Android & iOS WhatsApp chat exports
 * across locales (DD/MM/YYYY, MM/DD/YY, YYYY-MM-DD, 12h AM/PM w/ narrow NBSP & 24h),
 * multi-line wraps, RTL directional marks, and system notices.
 */
@Singleton
class ChatExportParser
    @Inject
    constructor() {
        fun parse(
            inputStream: InputStream,
            filenameHint: String = "chat.txt",
            maxMessages: Int = DEFAULT_MAX_MESSAGES,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): ParsedChatExport {
            val isZip = filenameHint.lowercase().endsWith(".zip")
            return if (isZip) {
                parseZip(inputStream, maxMessages, zoneId)
            } else {
                parseTextStream(inputStream, maxMessages, zoneId)
            }
        }

        private fun parseZip(
            inputStream: InputStream,
            maxMessages: Int,
            zoneId: ZoneId,
        ): ParsedChatExport {
            val acc = ZipAccumulator(maxMessages)
            ZipInputStream(inputStream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null && acc.canContinue()) {
                    val name = entry.name
                    val validTextEntry = !entry.isDirectory && !name.contains("..") && name.lowercase().endsWith(".txt")
                    if (validTextEntry) {
                        acc.consumeEntry(zis, zoneId)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            return acc.toParsedChatExport()
        }

        private inner class ZipAccumulator(
            private val maxMessages: Int,
        ) {
            private val allMessages = mutableListOf<ParsedExportMessage>()
            private val counts = LinkedHashMap<String, Int>()
            private var skippedSystem = 0
            private var omittedMedia = 0
            private var totalBytesRead = 0L
            private var entriesProcessed = 0

            fun canContinue(): Boolean =
                entriesProcessed < MAX_ZIP_ENTRIES &&
                    allMessages.size < maxMessages &&
                    totalBytesRead < MAX_ZIP_UNCOMPRESSED_BYTES

            fun consumeEntry(
                zis: ZipInputStream,
                zoneId: ZoneId,
            ) {
                entriesProcessed++
                val remainingBudget = (MAX_ZIP_UNCOMPRESSED_BYTES - totalBytesRead).coerceAtLeast(0L)
                val bounded = BoundedZipEntryInputStream(zis, remainingBudget)
                val parsed = parseTextStream(bounded, maxMessages - allMessages.size, zoneId)
                totalBytesRead += bounded.bytesRead
                allMessages += parsed.messages
                parsed.participantCounts.forEach { (sender, c) -> counts[sender] = (counts[sender] ?: 0) + c }
                skippedSystem += parsed.skippedSystemLines
                omittedMedia += parsed.omittedMediaCount
            }

            fun toParsedChatExport(): ParsedChatExport =
                ParsedChatExport(allMessages, counts, skippedSystem, omittedMedia)
        }

        fun parseTextStream(
            inputStream: InputStream,
            maxMessages: Int = DEFAULT_MAX_MESSAGES,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): ParsedChatExport {
            val state = StreamParseState(maxMessages, zoneId)
            val reader = BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8))
            var line = reader.readLine()
            var isFirstLine = true
            while (line != null && !state.limitReached) {
                val cleaned = cleanLine(line, isFirstLine)
                isFirstLine = false
                state.consumeLine(cleaned)
                line = reader.readLine()
            }
            state.flushPending()
            return state.buildResult()
        }

        private fun cleanLine(
            raw: String,
            stripBom: Boolean,
        ): String {
            var s = if (stripBom && raw.startsWith("\uFEFF")) raw.substring(1) else raw
            s = DIRECTIONAL_ISOLATES.replace(s, "")
            return s.replace('\u202F', ' ').replace('\u00A0', ' ')
        }

        private inner class StreamParseState(
            private val maxMessages: Int,
            private val zoneId: ZoneId,
        ) {
            private val messages = mutableListOf<ParsedExportMessage>()
            private val participantCounts = LinkedHashMap<String, Int>()
            private var skippedSystem = 0
            private var omittedMedia = 0
            private var currentTimestampMs = 0L
            private var currentSender: String? = null
            private val currentBody = StringBuilder()
            private var monotonicFallbackMs = 1_700_000_000_000L
            private var preferMonthFirst: Boolean? = null

            val limitReached: Boolean
                get() = messages.size >= maxMessages

            fun consumeLine(line: String) {
                val header = matchHeader(line)
                if (header == null) {
                    if (currentSender != null && line.isNotEmpty()) {
                        if (currentBody.isNotEmpty()) currentBody.append('\n')
                        currentBody.append(line)
                    }
                    return
                }
                flushPending()
                val (dateStr, timeStr, rest) = header
                val sepIdx = rest.indexOf(": ")
                if (sepIdx <= 0) {
                    skippedSystem++
                    return
                }
                val sender = Normalizer.normalize(rest.substring(0, sepIdx).trim(), Normalizer.Form.NFC)
                val content = rest.substring(sepIdx + 2)
                if (isSystemSenderOrNotice(sender, content)) {
                    skippedSystem++
                    return
                }
                currentTimestampMs = parseTimestampMs(dateStr, timeStr)
                currentSender = sender
                currentBody.clear()
                currentBody.append(content)
            }

            fun flushPending() {
                val sender = currentSender ?: return
                currentSender = null
                val rawBody = Normalizer.normalize(currentBody.toString().trim(), Normalizer.Form.NFC)
                currentBody.clear()
                if (rawBody.isEmpty() || limitReached) return

                if (OMITTED_MARKER_REGEX.matches(rawBody)) {
                    omittedMedia++
                    return
                }
                if (SYSTEM_BODY_REGEX.containsMatchIn(rawBody)) {
                    skippedSystem++
                    return
                }
                messages += ParsedExportMessage(currentTimestampMs, sender, rawBody, isMediaOmitted = false)
                participantCounts[sender] = (participantCounts[sender] ?: 0) + 1
            }

            fun buildResult(): ParsedChatExport =
                ParsedChatExport(messages, participantCounts, skippedSystem, omittedMedia)

            private fun matchHeader(line: String): Triple<String, String, String>? {
                val m1 = ANDROID_HEADER_REGEX.matchEntire(line)
                if (m1 != null) {
                    return Triple(m1.groupValues[1], m1.groupValues[2], m1.groupValues[3])
                }
                val m2 = IOS_HEADER_REGEX.matchEntire(line)
                if (m2 != null) {
                    return Triple(m2.groupValues[1], m2.groupValues[2], m2.groupValues[3])
                }
                return null
            }

            private fun parseTimestampMs(
                dateStr: String,
                timeStr: String,
            ): Long {
                val parsed =
                    runCatching {
                        val date = parseDate(dateStr)
                        val time = parseTime(timeStr)
                        LocalDateTime.of(date, time).atZone(zoneId).toInstant().toEpochMilli()
                    }.getOrNull()
                return if (parsed != null && parsed > 0L) {
                    monotonicFallbackMs = maxOf(monotonicFallbackMs, parsed)
                    parsed
                } else {
                    monotonicFallbackMs += 60_000L
                    monotonicFallbackMs
                }
            }

            private fun parseDate(rawDate: String): LocalDate {
                val parts = rawDate.trim().split('/', '-', '.')
                require(parts.size == 3)
                val p0 = parts[0].toInt()
                val p1 = parts[1].toInt()
                val p2 = parts[2].toInt()
                return if (p0 >= 1000) {
                    LocalDate.of(p0, p1, p2)
                } else {
                    val year = if (p2 < 100) 2000 + p2 else p2
                    if (preferMonthFirst == null) {
                        if (p1 > 12) {
                            preferMonthFirst = true
                        } else if (p0 > 12) {
                            preferMonthFirst = false
                        }
                    }
                    val monthFirst = preferMonthFirst == true || (p1 > 12 && p0 <= 12)
                    val month = if (monthFirst) p0 else p1
                    val day = if (monthFirst) p1 else p0
                    LocalDate.of(year, month.coerceIn(1, 12), day.coerceIn(1, 31))
                }
            }

            private fun parseTime(rawTime: String): LocalTime {
                val trimmed = rawTime.trim().lowercase()
                val isAm = trimmed.endsWith("am")
                val isPm = trimmed.endsWith("pm")
                val core = trimmed.removeSuffix("am").removeSuffix("pm").trim()
                val parts = core.split(':')
                var hour = parts[0].toInt().coerceIn(0, 23)
                val minute = parts.getOrElse(1) { "0" }.toInt().coerceIn(0, 59)
                val second = parts.getOrElse(2) { "0" }.toInt().coerceIn(0, 59)
                if (isPm && hour < 12) hour += 12
                if (isAm && hour == 12) hour = 0
                return LocalTime.of(hour, minute, second)
            }
        }

        private class BoundedZipEntryInputStream(
            private val delegate: InputStream,
            private val maxBytes: Long,
        ) : InputStream() {
            var bytesRead: Long = 0L
                private set

            override fun read(): Int {
                if (bytesRead >= maxBytes) return -1
                val b = delegate.read()
                if (b >= 0) bytesRead++
                return b
            }

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int {
                if (bytesRead >= maxBytes) return -1
                val allowed = minOf(len.toLong(), maxBytes - bytesRead).toInt()
                val n = delegate.read(b, off, allowed)
                if (n > 0) bytesRead += n
                return n
            }
        }

        companion object {
            const val DEFAULT_MAX_MESSAGES = 20_000
            const val MAX_ZIP_UNCOMPRESSED_BYTES = 32L * 1024L * 1024L
            const val MAX_ZIP_ENTRIES = 10

            private val DIRECTIONAL_ISOLATES = Regex("""[\u200E\u200F\u202A-\u202E\u2066-\u2069]""")
            private val ANDROID_HEADER_REGEX =
                Regex(
                    """^(\d{1,4}[/\-.]\d{1,2}[/\-.]\d{2,4}),?\s+""" +
                        """(\d{1,2}:\d{2}(?::\d{2})?(?:\s*[AaPp][Mm])?)\s+[-\u2013]\s+(.+)$""",
                )
            private val IOS_HEADER_REGEX =
                Regex(
                    """^\[(\d{1,4}[/\-.]\d{1,2}[/\-.]\d{2,4}),?\s+""" +
                        """(\d{1,2}:\d{2}(?::\d{2})?(?:\s*[AaPp][Mm])?)]\s+(.+)$""",
                )
            private val OMITTED_MARKER_REGEX =
                Regex(
                    """^(?:<Media omitted>|(?:image|video|audio|sticker|GIF|document|Contact card)\s+omitted)$""",
                    RegexOption.IGNORE_CASE,
                )
            private val SYSTEM_BODY_REGEX =
                Regex(
                    """(?i)^(?:Messages and calls are end-to-end encrypted|This message was deleted|""" +
                        """You deleted this message|Missed (?:voice|video) call|Waiting for this message)""",
                )

            private fun isSystemSenderOrNotice(
                sender: String,
                body: String,
            ): Boolean =
                sender.isBlank() ||
                    body.contains("end-to-end encrypted", ignoreCase = true) ||
                    sender.equals("WhatsApp", ignoreCase = true)
        }
    }
