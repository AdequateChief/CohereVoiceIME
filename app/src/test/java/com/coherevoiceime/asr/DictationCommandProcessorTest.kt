package com.coherevoiceime.asr

import com.coherevoiceime.NewlineStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class DictationCommandProcessorTest {

    private fun processDouble(text: String): String =
        DictationCommandProcessor.process(
            text = text,
            voiceNewlineEnabled = true,
            newlineStyle = NewlineStyle.DOUBLE,
        )

    private fun processSingle(text: String): String =
        DictationCommandProcessor.process(
            text = text,
            voiceNewlineEnabled = true,
            newlineStyle = NewlineStyle.SINGLE,
        )

    // --- Disabled & empty/blank ---

    @Test
    fun disabledReturnsInputUnchanged() {
        val input = "Hello world. New line. Second paragraph."
        assertEquals(
            input,
            DictationCommandProcessor.process(input, voiceNewlineEnabled = false, NewlineStyle.DOUBLE),
        )
    }

    @Test
    fun emptyAndBlankStringsReturnUnchanged() {
        assertEquals("", processDouble(""))
        assertEquals("   ", processDouble("   "))
    }

    // --- Tier 1: prosody / punctuation boundaries ---

    @Test
    fun periodBeforeAndAfterNewLinePreservesPeriodAndConsumesTrailingPeriod() {
        assertEquals("Done.\n\nNext", processDouble("Done. New line. Next"))
    }

    @Test
    fun questionMarkBeforeNewLineIsPreserved() {
        assertEquals("Are you ready?\n\nLet's go.", processDouble("Are you ready? New line. Let's go."))
    }

    @Test
    fun exclamationMarkBeforeNewLineIsPreserved() {
        assertEquals("Great job!\n\nNext item.", processDouble("Great job! New line. Next item."))
    }

    @Test
    fun commasAroundNewLineAreStrippedAndNextWordCapitalized() {
        assertEquals("First part\n\nSecond part", processDouble("First part, new line, second part"))
    }

    @Test
    fun semicolonBeforeNewLineIsStripped() {
        assertEquals("First clause\n\nSecond clause", processDouble("First clause; new line; second clause"))
    }

    @Test
    fun colonBeforeNewLineIsStripped() {
        assertEquals("Header\n\nBody text", processDouble("Header: new line, body text"))
    }

    @Test
    fun startOfUtteranceNewLineWithPeriod() {
        assertEquals("\n\nNext point", processDouble("New line. Next point"))
    }

    @Test
    fun startOfUtteranceNewLineWithLowercaseFollower() {
        assertEquals("\n\nNext point", processDouble("New line, next point"))
    }

    @Test
    fun endOfUtteranceNewLineWithPrecedingComma() {
        assertEquals("See you tomorrow\n\n", processDouble("See you tomorrow, new line"))
    }

    @Test
    fun endOfUtteranceNewLineWithPrecedingPeriod() {
        assertEquals("See you tomorrow.\n\n", processDouble("See you tomorrow. New line."))
    }

    @Test
    fun standaloneNewLineOnly() {
        assertEquals("\n\n", processDouble("New line."))
    }

    @Test
    fun periodBeforeNewLineWithNoTrailingPunctuation() {
        assertEquals("First sentence.\n\nSecond sentence.", processDouble("First sentence. New line second sentence."))
    }

    @Test
    fun noPrecedingPunctuationWithTrailingPeriod() {
        assertEquals("First sentence\n\nSecond sentence.", processDouble("First sentence new line. Second sentence."))
    }

    // --- Tier 2: mid-sentence unpunctuated fast speech ---

    @Test
    fun midSentenceUnpunctuatedTriggersAndCapitalizes() {
        assertEquals("Hello world\n\nHow are you", processDouble("Hello world new line how are you"))
    }

    @Test
    fun midSentenceAfterVerbLikeWantStillTriggers() {
        assertEquals(
            "That's what I want\n\nNext point",
            processDouble("That's what I want new line next point"),
        )
    }

    @Test
    fun endOfUtteranceUnpunctuatedTriggers() {
        assertEquals("See you tomorrow\n\n", processDouble("See you tomorrow new line"))
    }

    @Test
    fun startOfUtteranceUnpunctuatedTriggers() {
        assertEquals("\n\nNext point", processDouble("new line next point"))
    }

    // --- False-positive prose guards ---

    @Test
    fun determinerBeforeNewLineIsBlockedMidSentence() {
        val input = "I started a new line of work yesterday."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun determinerBeforeNewLineIsBlockedEvenAtSentenceEnd() {
        val input = "I started a new line."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun determinerTheBeforeNewLineIsBlocked() {
        val input = "Wait in the new line, please."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun possessiveBeforeNewLineIsBlocked() {
        val input = "Check out my new line!"
        assertEquals(input, processDouble(input))
    }

    @Test
    fun modifierBeforeNewLineIsBlocked() {
        assertEquals("Try a brand new line.", processDouble("Try a brand new line."))
        assertEquals("Skip to next new line.", processDouble("Skip to next new line."))
        assertEquals("Use single newline mode.", processDouble("Use single newline mode."))
    }

    @Test
    fun determinerBeforeNewParagraphIsBlocked() {
        val input = "We need a new paragraph."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun continuationWordOfAfterNewLineIsBlocked() {
        val input = "New line of work starts Monday."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun continuationWordItemAfterNewLineIsBlocked() {
        val input = "Add new line item to the invoice."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun continuationWordIsAfterNewLineIsBlocked() {
        val input = "New line is open now."
        assertEquals(input, processDouble(input))
    }

    @Test
    fun continuationWordCharacterOrButtonAfterNewlineIsBlocked() {
        assertEquals("Insert newline character here.", processDouble("Insert newline character here."))
        assertEquals("Press newline button once.", processDouble("Press newline button once."))
        assertEquals("Toggle newline option off.", processDouble("Toggle newline option off."))
    }

    @Test
    fun punctuationBetweenNewLineAndContinuationWordStillTriggers() {
        assertEquals("First part.\n\nIs it ready?", processDouble("First part. New line. Is it ready?"))
        assertEquals("First part.\n\nOf course.", processDouble("First part. New line, of course."))
    }

    // --- Variants: "newline", "new paragraph", casing, SINGLE vs DOUBLE ---

    @Test
    fun singleWordNewlineTriggers() {
        assertEquals("First line.\n\nSecond line.", processDouble("First line. Newline. Second line."))
        assertEquals("First line\n\nSecond line", processDouble("First line newline second line"))
    }

    @Test
    fun singleNewlineStyleEmitsSingleBreakForNewLine() {
        assertEquals("Line one.\nLine two.", processSingle("Line one. New line. Line two."))
        assertEquals("Line one.\nLine two.", processSingle("Line one. Newline. Line two."))
    }

    @Test
    fun newParagraphAlwaysEmitsDoubleBreakEvenInSingleMode() {
        assertEquals(
            "Paragraph one.\n\nParagraph two.",
            processSingle("Paragraph one. New paragraph. Paragraph two."),
        )
        assertEquals(
            "Paragraph one.\n\nParagraph two.",
            processDouble("Paragraph one. New paragraph. Paragraph two."),
        )
    }

    @Test
    fun caseInsensitiveCommandMatching() {
        assertEquals("Alpha.\n\nBeta.", processDouble("Alpha. NEW LINE. beta."))
        assertEquals("Alpha.\n\nBeta.", processDouble("Alpha. New Paragraph. beta."))
    }

    // --- Consecutive commands & whitespace/capitalization edge cases ---

    @Test
    fun consecutiveCommandsEmitConsecutiveBreaksAndCapitalizeFollower() {
        assertEquals(
            "Hello.\n\n\n\nWorld.",
            processDouble("Hello. New line. New line. world."),
        )
        assertEquals(
            "Hello\n\n\n\nWorld",
            processDouble("Hello new line new line world"),
        )
        assertEquals(
            "Hello.\n\nWorld.",
            processSingle("Hello. New line. New line. world."),
        )
    }

    @Test
    fun trimsHorizontalWhitespaceAroundBreak() {
        assertEquals("Hello.\n\nWorld.", processDouble("Hello.   New line.   World."))
        assertEquals("Hello\n\nWorld", processDouble("Hello \t new line \t world"))
    }

    @Test
    fun capitalizationHandlesQuotesAndNumbersProperly() {
        assertEquals("He said.\n\n\"Hello there.\"", processDouble("He said. New line. \"hello there.\""))
        assertEquals("Totals.\n\n123 items left.", processDouble("Totals. New line. 123 items left."))
    }

    @Test
    fun mixedCommandsAndProseInSameTranscript() {
        val input = "We added a new line item today. New line. Let's review it tomorrow, new paragraph, thanks!"
        val expected = "We added a new line item today.\n\nLet's review it tomorrow\n\nThanks!"
        assertEquals(expected, processDouble(input))
    }
}
