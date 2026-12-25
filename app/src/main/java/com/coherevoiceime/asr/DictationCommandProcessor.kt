package com.coherevoiceime.asr

import android.content.Context
import com.coherevoiceime.AppPreferences
import com.coherevoiceime.NewlineStyle
import java.util.Locale

/**
 * Post-processes stitched transcripts to convert spoken newline commands ("new line",
 * "newline", "new paragraph") into line breaks while avoiding false positives in
 * ordinary prose.
 *
 * Must be invoked AFTER [SeamPunctuator.stitch] because seam stitching splits on
 * whitespace (`\s+`) and would collapse previously inserted newlines.
 */
object DictationCommandProcessor {
    private val COMMAND_REGEX = Regex(
        pattern = "\\b(new\\s+paragraph|new\\s+line|newline)\\b",
        option = RegexOption.IGNORE_CASE,
    )

    private val BOUNDARY_PUNCT = charArrayOf('.', '?', '!', ',', ';', ':')
    private val WEAK_PRECEDING_PUNCT = charArrayOf(',', ';', ':')
    private val CONSUMABLE_TRAILING_PUNCT = charArrayOf('.', ',', ';', ':')
    private val OPENING_QUOTE_OR_BRACKET = charArrayOf('"', '\'', '(', '[', '{', '\u201C', '\u2018')

    // Determiners, possessives, and noun modifiers that indicate "new line" / "new paragraph"
    // is being used as an ordinary noun phrase rather than a dictation command.
    private val BLOCKED_PREV_WORDS = setOf(
        "a", "an", "the", "this", "that", "my", "your", "our", "his", "her", "their",
        "one", "each", "every", "brand", "whole", "entire", "next", "first", "last",
        "another", "same", "different", "old", "single", "double",
    )

    // Immediate continuations (with no intervening punctuation) that indicate ordinary prose.
    private val BLOCKED_NEXT_WORDS = setOf(
        "of", "item", "items", "is", "was", "are", "were",
        "in", "on", "at", "to", "from", "for", "with", "that", "which",
        "character", "characters", "break", "breaks", "mode", "option", "setting",
        "button", "key",
    )

    private data class TriggeredCommand(
        val start: Int,
        val end: Int,
        val breakSequence: String,
    )

    fun process(context: Context, text: String): String {
        return process(
            text = text,
            voiceNewlineEnabled = AppPreferences.isVoiceNewlineEnabled(context),
            newlineStyle = AppPreferences.getNewlineStyle(context),
        )
    }

    fun process(
        text: String,
        voiceNewlineEnabled: Boolean,
        newlineStyle: NewlineStyle,
    ): String {
        if (!voiceNewlineEnabled || text.isBlank()) {
            return text
        }

        val triggered = mutableListOf<TriggeredCommand>()
        for (match in COMMAND_REGEX.findAll(text)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (shouldTrigger(text, start, end)) {
                val isNewParagraph = match.value.contains("paragraph", ignoreCase = true)
                val breakSeq = if (isNewParagraph) NewlineStyle.DOUBLE.sequence else newlineStyle.sequence
                triggered.add(TriggeredCommand(start = start, end = end, breakSequence = breakSeq))
            }
        }

        if (triggered.isEmpty()) {
            return text
        }

        val sb = StringBuilder(text.length)
        var cursor = 0
        var capitalizeNext = false

        for (cmd in triggered) {
            if (cmd.start > cursor) {
                val segment = text.substring(cursor, cmd.start)
                if (capitalizeNext && segment.any { !it.isWhitespace() }) {
                    sb.append(capitalizeLeadingWord(segment))
                } else {
                    sb.append(segment)
                }
            }

            cleanBeforeBreak(sb)
            sb.append(cmd.breakSequence)
            capitalizeNext = true

            var nextCursor = cmd.end
            while (nextCursor < text.length && text[nextCursor] in CONSUMABLE_TRAILING_PUNCT) {
                nextCursor++
            }
            while (nextCursor < text.length && isHorizontalWhitespace(text[nextCursor])) {
                nextCursor++
            }
            cursor = nextCursor
        }

        if (cursor < text.length) {
            val tail = text.substring(cursor)
            sb.append(if (capitalizeNext) capitalizeLeadingWord(tail) else tail)
        }

        return sb.toString()
    }

    private fun shouldTrigger(text: String, start: Int, end: Int): Boolean {
        var leftIdx = start - 1
        while (leftIdx >= 0 && isHorizontalWhitespace(text[leftIdx])) {
            leftIdx--
        }
        val leftIsBoundary = leftIdx < 0 ||
            text[leftIdx] == '\n' ||
            text[leftIdx] in BOUNDARY_PUNCT

        if (!leftIsBoundary) {
            val prevWord = extractWordEndingAt(text, leftIdx)
            if (prevWord in BLOCKED_PREV_WORDS) {
                return false
            }
        }

        var rightIdx = end
        while (rightIdx < text.length && isHorizontalWhitespace(text[rightIdx])) {
            rightIdx++
        }
        val rightIsBoundary = rightIdx >= text.length ||
            text[rightIdx] == '\n' ||
            text[rightIdx] in BOUNDARY_PUNCT

        if (!rightIsBoundary) {
            val nextWord = extractWordStartingAt(text, rightIdx)
            if (nextWord in BLOCKED_NEXT_WORDS) {
                return false
            }
        }

        return true
    }

    private fun cleanBeforeBreak(sb: StringBuilder) {
        trimTrailingHorizontalWhitespace(sb)
        var strippedWeakPunct = false
        while (sb.isNotEmpty() && sb[sb.length - 1] in WEAK_PRECEDING_PUNCT) {
            sb.setLength(sb.length - 1)
            strippedWeakPunct = true
        }
        if (strippedWeakPunct) {
            trimTrailingHorizontalWhitespace(sb)
        }
    }

    private fun trimTrailingHorizontalWhitespace(sb: StringBuilder) {
        while (sb.isNotEmpty() && isHorizontalWhitespace(sb[sb.length - 1])) {
            sb.setLength(sb.length - 1)
        }
    }

    private fun capitalizeLeadingWord(text: String): String {
        var idx = 0
        while (idx < text.length && (text[idx].isWhitespace() || text[idx] in OPENING_QUOTE_OR_BRACKET)) {
            idx++
        }
        if (idx >= text.length || !text[idx].isLetter() || !text[idx].isLowerCase()) {
            return text
        }
        return buildString(text.length) {
            append(text, 0, idx)
            append(text[idx].uppercaseChar())
            append(text, idx + 1, text.length)
        }
    }

    private fun extractWordEndingAt(text: String, endInclusive: Int): String {
        var start = endInclusive
        while (start >= 0 && isWordChar(text[start])) {
            start--
        }
        return text.substring(start + 1, endInclusive + 1).lowercase(Locale.US)
    }

    private fun extractWordStartingAt(text: String, startInclusive: Int): String {
        var end = startInclusive
        while (end < text.length && isWordChar(text[end])) {
            end++
        }
        return text.substring(startInclusive, end).lowercase(Locale.US)
    }

    private fun isWordChar(ch: Char): Boolean {
        return ch.isLetterOrDigit() || ch == '\'' || ch == '\u2019'
    }

    private fun isHorizontalWhitespace(ch: Char): Boolean {
        return ch == ' ' || ch == '\t'
    }
}
