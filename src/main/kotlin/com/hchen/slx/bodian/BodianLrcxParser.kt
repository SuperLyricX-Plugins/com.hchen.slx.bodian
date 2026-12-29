/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.hchen.slx.bodian

import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.PluginLyricLine
import com.hchen.superlyricx.plugin.api.PluginLyricWord
import kotlin.math.max

/**
 * Pure-Kotlin parser for Bodian / Kuwo plaintext LRCX cached lyric files.
 *
 * Demonstrates building structured [PluginLyricDoc] with word-by-word [PluginLyricWord] timing
 * and paired translations directly from a music app's proprietary local cache format.
 */
object BodianLrcxParser {

    /** Presence of `[kuwo:...]` header identifies Kuwo/Bodian LRCX format. */
    private val KUWO_HEADER = Regex("""\[kuwo:\s*([^]]*)]""", RegexOption.IGNORE_CASE)

    private val META_PATTERN = Regex("""\[(ti|ar|al):\s*(.+?)]""", RegexOption.IGNORE_CASE)

    /** Line timestamp: `[mm:ss]`, `[mm:ss.xx]`, or `[mm:ss:xxx]`. */
    private val LINE_TIME_PATTERN = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")

    /** Word syllable tag: `<v1,v2>` or `<v1,v2,v3>`. */
    private val WORD_TAG_PATTERN = Regex("""<(-?\d+),(-?\d+)(?:,-?\d+)?>""")

    private const val MAX_LINE_DURATION_MS = 4_000L

    private class ParsedEntry(val line: PluginLyricLine, val timed: Boolean)

    /**
     * Returns true when [text] contains a `[kuwo:...]` header.
     */
    fun canParse(text: String?): Boolean =
        !text.isNullOrEmpty() && KUWO_HEADER.containsMatchIn(text)

    /**
     * Parses Bodian/Kuwo LRCX text into a [PluginLyricDoc].
     *
     * Returns `null` if [text] is not LRCX or produces no valid lyric lines.
     */
    fun parse(
        text: String?,
        fallbackTitle: String = "",
        fallbackArtist: String = "",
        fallbackAlbum: String = "",
        durationMs: Long = 0L,
        lyricId: String? = null,
    ): PluginLyricDoc? {
        if (text.isNullOrBlank()) return null

        val header = KUWO_HEADER.find(text) ?: return null
        val (c, d) = decodeKey(header.groupValues[1])

        var title = ""
        var artist = ""
        var album = ""

        val entries = ArrayList<ParsedEntry>()
        val discardedStarts = HashSet<Long>()

        for (raw in text.lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue

            val meta = META_PATTERN.find(trimmed)
            if (meta != null && !LINE_TIME_PATTERN.containsMatchIn(trimmed)) {
                when (meta.groupValues[1].lowercase()) {
                    "ti" -> if (title.isEmpty()) title = meta.groupValues[2].trim()
                    "ar" -> if (artist.isEmpty()) artist = meta.groupValues[2].trim()
                    "al" -> if (album.isEmpty()) album = meta.groupValues[2].trim()
                }
                continue
            }

            val lineMatch = LINE_TIME_PATTERN.find(trimmed) ?: continue
            val lineStart = timestampOf(
                lineMatch.groupValues[1],
                lineMatch.groupValues[2],
                lineMatch.groupValues[3],
            )
            val content = trimmed.substring(lineMatch.range.last + 1)
            if (content.isBlank()) {
                discardedStarts.add(lineStart)
                continue
            }

            val line = parseLine(content, lineStart, c, d) ?: run {
                discardedStarts.add(lineStart)
                continue
            }

            // Translation lines sometimes carry `<0,0>` zero-duration dummy tags.
            // Detect real word timing from raw tags so translations still pair with primary lines.
            val hasTimedWords = WORD_TAG_PATTERN.findAll(content).any { tag ->
                val v1 = tag.groupValues[1].toLongOrNull() ?: 0L
                val v2 = tag.groupValues[2].toLongOrNull() ?: 0L
                v1 != 0L || v2 != 0L
            }
            entries += ParsedEntry(line, hasTimedWords)
        }

        val translationByMain = HashMap<Int, String>()
        val promoted = ArrayList<PluginLyricLine>()

        for (index in entries.indices) {
            val entry = entries[index]
            if (entry.timed) continue

            val previousMain = (index - 1 downTo 0).firstOrNull { entries[it].timed }
            val nextMain = (index + 1 until entries.size).firstOrNull { entries[it].timed }
            val start = entry.line.startMs

            when {
                // Translation appears after previous primary line using the next primary line's timestamp.
                previousMain != null && nextMain != null &&
                    start == entries[nextMain].line.startMs &&
                    start != entries[previousMain].line.startMs ->
                    translationByMain.putIfAbsent(previousMain, entry.line.text)

                // Translation shares the same timestamp as the preceding primary line.
                previousMain != null && start == entries[previousMain].line.startMs ->
                    translationByMain.putIfAbsent(previousMain, entry.line.text)

                // Translation at the start of the file sharing the following primary line's timestamp.
                previousMain == null && nextMain != null && start == entries[nextMain].line.startMs ->
                    translationByMain.putIfAbsent(nextMain, entry.line.text)

                // Timestamp belongs to an empty/discarded primary line; attach trailing final translation to previousMain.
                start in discardedStarts ->
                    if (index == entries.lastIndex && previousMain != null &&
                        translationByMain[previousMain] == null
                    ) {
                        translationByMain[previousMain] = entry.line.text
                    }

                // Standalone untimed lyric line (non-karaoke line).
                else -> promoted += entry.line
            }
        }

        val lines = ArrayList<PluginLyricLine>(entries.size)
        for (index in entries.indices) {
            val entry = entries[index]
            if (!entry.timed) continue
            val translation = translationByMain[index]
            lines += if (translation != null) entry.line.copy(translation = translation) else entry.line
        }
        lines += promoted

        if (lines.isEmpty()) return null
        lines.sortBy { it.startMs }
        assignEndTimes(lines)

        return PluginLyricDoc(
            lines = lines,
            title = title.ifBlank { fallbackTitle },
            artist = artist.ifBlank { fallbackArtist },
            album = album.ifBlank { fallbackAlbum },
            durationMs = durationMs,
            lyricId = lyricId,
        )
    }

    /**
     * Decodes octal key `(c, d)` from `[kuwo:<octal>]`; degenerated or invalid values fall back to `1`.
     */
    private fun decodeKey(rawKey: String): Pair<Int, Int> {
        var key = rawKey
        if (key.contains("][")) key = key.substring(0, key.indexOf("]["))
        val value = key.trim().toIntOrNull(8) ?: return 1 to 1
        val c = value / 10
        val d = value % 10
        return (if (c > 0) c else 1) to (if (d > 0) d else 1)
    }

    private fun parseLine(content: String, lineStartMs: Long, c: Int, d: Int): PluginLyricLine? {
        val tags = WORD_TAG_PATTERN.findAll(content).toList()
        if (tags.isEmpty()) {
            val text = cleanInvisibleChars(content).trim()
            if (text.isEmpty()) return null
            return PluginLyricLine(startMs = lineStartMs, endMs = lineStartMs, text = text)
        }

        val words = ArrayList<PluginLyricWord>(tags.size)
        val textBuilder = StringBuilder()

        for ((index, tag) in tags.withIndex()) {
            val v1 = tag.groupValues[1].toLongOrNull() ?: continue
            val v2 = tag.groupValues[2].toLongOrNull() ?: continue

            val textEnd = if (index + 1 < tags.size) tags[index + 1].range.first else content.length
            val segment = content.substring(tag.range.last + 1, textEnd)
            val leading = if (index == 0) content.substring(0, tag.range.first) else ""
            val wordText = cleanInvisibleChars(leading + segment)
            if (wordText.isEmpty()) continue

            val relStart = (v1 + v2) / (c * 2L)
            val relEnd = ((v1 - v2) / (d * 2L)) + relStart
            val wordStart = lineStartMs + max(0L, relStart)
            val wordEnd = lineStartMs + max(relStart, relEnd)

            words += PluginLyricWord(
                text = wordText,
                startMs = wordStart,
                endMs = if (wordEnd > wordStart) wordEnd else wordStart + fallbackWordDuration(wordText),
            )
            textBuilder.append(wordText)
        }

        if (words.isEmpty()) {
            val text = cleanInvisibleChars(WORD_TAG_PATTERN.replace(content, "")).trim()
            if (text.isEmpty()) return null
            return PluginLyricLine(startMs = lineStartMs, endMs = lineStartMs, text = text)
        }

        return PluginLyricLine(
            startMs = lineStartMs,
            endMs = lineStartMs,
            text = textBuilder.toString(),
            words = words,
        )
    }

    private fun assignEndTimes(lines: MutableList<PluginLyricLine>) {
        for (index in lines.indices) {
            val current = lines[index]
            val lastWordEnd = current.words.maxOfOrNull { it.endMs } ?: current.startMs
            val nextStart = if (index + 1 < lines.size) {
                lines[index + 1].startMs
            } else {
                current.startMs + MAX_LINE_DURATION_MS
            }
            val hardEnd = minOf(nextStart, current.startMs + MAX_LINE_DURATION_MS)
            val end = maxOf(current.startMs + 1L, minOf(maxOf(lastWordEnd, current.startMs + 1L), maxOf(hardEnd, current.startMs + 1L)))
            lines[index] = current.copy(endMs = end)
        }
    }

    private fun timestampOf(minutesStr: String, secondsStr: String, fractionStr: String): Long {
        val minutes = minutesStr.toLongOrNull() ?: 0L
        val seconds = secondsStr.toLongOrNull() ?: 0L
        val millis = when (fractionStr.length) {
            0 -> 0L
            1 -> (fractionStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fractionStr.toLongOrNull() ?: 0L) * 10L
            else -> fractionStr.take(3).toLongOrNull() ?: 0L
        }
        return (minutes * 60L + seconds) * 1_000L + millis
    }

    private fun fallbackWordDuration(word: String): Long =
        (word.trim().length.coerceAtLeast(1) * 120L).coerceIn(120L, 600L)

    private fun cleanInvisibleChars(input: String): String =
        input.replace("\uFEFF", "").replace("\u200B", "").replace("\u0000", "")
}
