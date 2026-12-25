package com.coherevoiceime.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OnlinePunctuation
import com.k2fsa.sherpa.onnx.OnlinePunctuationConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuationModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * Seam stitcher combining Cohere-native 3.0s audio-overlap word merging with a fallback
 * English `OnlinePunctuation` (`cnn-bilstm` int8) model for non-overlapping pause splits.
 *
 * Step A (Overlap Merge): detects matching >= 2-word sequences across the seam (allowing
 * up to 2 clipped edge words on either side) so Cohere Transcribe 2.0 Nano's own acoustic
 * punctuation and casing carry straight across the boundary.
 *
 * Step B (OnlinePunctuation Fallback): for 4s silent pauses or non-overlapping splits,
 * normalizes a 12+12 word window to lowercase unpunctuated text (preserving internal
 * contraction apostrophes), aligns the seam resiliently around the boundary, and applies
 * ONLY the boundary punctuation and first-word capitalization decision.
 */
object SeamPunctuator {
    private const val TAG = "SeamPunctuator"
    private const val COPY_BUFFER_SIZE = 64 * 1024

    const val ASSET_PUNCT_DIR = "punct-en"
    const val EXTRACTED_PUNCT_DIR = "punct-en"
    private const val MODEL_FILE = "model.int8.onnx"
    private const val VOCAB_FILE = "bpe.vocab"

    private const val OVERLAP_SEARCH_WORDS = 16
    private const val MIN_OVERLAP_MATCH_WORDS = 2
    private const val MAX_EDGE_TRIM_WORDS = 2

    private const val WINDOW_WORDS = 12
    private val ALIGNMENT_OFFSETS = intArrayOf(0, -1, 1, -2, 2, -3, 3)

    private val REQUIRED_FILES = listOf(MODEL_FILE, VOCAB_FILE)
    private val STRIPPABLE_BOUNDARY_PUNCT = charArrayOf('.', ',', ';')
    private val SENTENCE_END_CHARS = charArrayOf('.', '?', '!')
    private val PRESERVED_UPPERCASE_WORDS = setOf("I", "I'm", "I've", "I'll", "I'd")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val loadMutex = Mutex()
    private val inferenceMutex = Mutex()
    private val nativeLock = Any()

    @Volatile
    private var punctuator: OnlinePunctuation? = null

    suspend fun ensureLoaded(context: Context): Result<Unit> {
        if (punctuator != null) {
            return Result.success(Unit)
        }

        val appContext = context.applicationContext
        return loadMutex.withLock {
            if (punctuator != null) {
                return@withLock Result.success(Unit)
            }

            withContext(Dispatchers.IO) {
                try {
                    val targetDir = File(appContext.filesDir, EXTRACTED_PUNCT_DIR)
                    if (!targetDir.exists() && !targetDir.mkdirs()) {
                        return@withContext Result.failure(
                            IOException("Failed to create punctuation model dir: ${targetDir.absolutePath}"),
                        )
                    }

                    val assetEntries = runCatching {
                        appContext.assets.list(ASSET_PUNCT_DIR)?.toSet().orEmpty()
                    }.getOrDefault(emptySet())

                    for (fileName in REQUIRED_FILES) {
                        val targetFile = File(targetDir, fileName)
                        if (targetFile.isFile && targetFile.length() > 0L) {
                            continue
                        }
                        if (fileName in assetEntries) {
                            copyAssetAtomically(
                                context = appContext,
                                assetPath = "$ASSET_PUNCT_DIR/$fileName",
                                targetFile = targetFile,
                            )
                        }
                    }

                    val missing = REQUIRED_FILES.filter { fileName ->
                        val f = File(targetDir, fileName)
                        !f.isFile || f.length() == 0L
                    }
                    if (missing.isNotEmpty()) {
                        Log.w(TAG, "Punctuation model files not present (${missing.joinToString()}); falling back to space-join")
                        return@withContext Result.failure(
                            IllegalStateException("Missing punctuation files: ${missing.joinToString()}"),
                        )
                    }

                    val config = OnlinePunctuationConfig(
                        model = OnlinePunctuationModelConfig(
                            cnnBilstm = File(targetDir, MODEL_FILE).absolutePath,
                            bpeVocab = File(targetDir, VOCAB_FILE).absolutePath,
                            numThreads = 2,
                            debug = false,
                            provider = "cpu",
                        ),
                    )

                    val created = OnlinePunctuation(
                        assetManager = null,
                        config = config,
                    )

                    synchronized(nativeLock) {
                        val previous = punctuator
                        punctuator = created
                        previous?.release()
                    }

                    Log.i(TAG, "Loaded OnlinePunctuation model from ${targetDir.absolutePath}")
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to load OnlinePunctuation model; falling back to space-join", t)
                    Result.failure(t)
                }
            }
        }
    }

    /**
     * Stitches [parts] together: first attempts Cohere-native overlap word-merging, then
     * falls back to seam-only punctuation and next-word capitalization via OnlinePunctuation
     * for non-overlapping splits. Gracefully falls back to plain space-joining if the
     * punctuation model is unavailable.
     */
    suspend fun stitch(context: Context, parts: List<String>): String {
        val cleaned = parts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        if (cleaned.isEmpty()) return ""
        if (cleaned.size == 1) return cleaned[0]

        // Best-effort load of OnlinePunctuation; Step A overlap merge still runs even if unavailable.
        ensureLoaded(context)

        var acc = cleaned[0]
        for (i in 1 until cleaned.size) {
            acc = joinAtSeam(acc, cleaned[i])
        }
        return acc
    }

    fun release() {
        synchronized(nativeLock) {
            val current = punctuator
            punctuator = null
            if (current != null) {
                runCatching { current.release() }
                    .onFailure { Log.w(TAG, "Error releasing OnlinePunctuation", it) }
            }
        }
    }

    private suspend fun joinAtSeam(acc: String, next: String): String {
        val leftTrimmed = acc.trimEnd()
        val rightTrimmed = next.trimStart()
        if (leftTrimmed.isEmpty()) return rightTrimmed
        if (rightTrimmed.isEmpty()) return leftTrimmed

        val accTokens = leftTrimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val nextTokens = rightTrimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (accTokens.isEmpty() || nextTokens.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        // Step A: Cohere-native overlap word merge (for 3.0s audio-overlap soft/hard splits).
        tryOverlapMerge(accTokens, nextTokens)?.let { merged ->
            return merged
        }

        // Step B: OnlinePunctuation fallback for 4s silent pauses / non-overlapping splits.
        // Preserve explicit question / exclamation marks at the end of the prior chunk.
        val lastChar = leftTrimmed.last()
        if (lastChar == '?' || lastChar == '!') {
            return "$leftTrimmed $rightTrimmed"
        }

        if (punctuator == null) {
            return "$leftTrimmed $rightTrimmed"
        }

        val leftWindowOriginal = accTokens.takeLast(WINDOW_WORDS)
        val rightWindowOriginal = nextTokens.take(WINDOW_WORDS)

        val lastLeftOriginal = leftWindowOriginal.last()
        val lastLeftCore = wordCore(lastLeftOriginal)
        if (lastLeftCore.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        val firstRightOriginal = rightWindowOriginal.first()
        val firstRightCore = wordCore(firstRightOriginal)
        if (firstRightCore.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        val leftWindowForModel = leftWindowOriginal.mapNotNull {
            normalizeForPunctuationModel(it).takeIf(String::isNotEmpty)
        }
        val rightWindowForModel = rightWindowOriginal.mapNotNull {
            normalizeForPunctuationModel(it).takeIf(String::isNotEmpty)
        }
        if (leftWindowForModel.isEmpty() || rightWindowForModel.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        val windowText = (leftWindowForModel + rightWindowForModel).joinToString(" ")
        val punctuatedWindow = runPunctuationModel(windowText) ?: return "$leftTrimmed $rightTrimmed"
        val outTokens = punctuatedWindow.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }

        val boundaryIndex = leftWindowForModel.size - 1
        var matchedIdx = -1
        for (delta in ALIGNMENT_OFFSETS) {
            val idx = boundaryIndex + delta
            if (idx >= 0 && idx + 1 < outTokens.size) {
                if (wordCore(outTokens[idx]) == lastLeftCore &&
                    wordCore(outTokens[idx + 1]) == firstRightCore
                ) {
                    matchedIdx = idx
                    break
                }
            }
        }
        if (matchedIdx < 0) {
            return "$leftTrimmed $rightTrimmed"
        }

        val outLeftLast = outTokens[matchedIdx]
        val outRightFirst = outTokens[matchedIdx + 1]

        val predictedPunct = extractBoundaryPunctuation(outLeftLast)
        val isSentenceEnding = predictedPunct == "." || predictedPunct == "?" || predictedPunct == "!"
        val keepRightUppercaseAlways = shouldAlwaysPreserveUppercase(firstRightOriginal)
        val modelPredictedUppercase = firstLetterIsUppercase(outRightFirst)

        val updatedLeft = stripTrailingSeamPunctuation(leftTrimmed) + predictedPunct
        val updatedRight = if (isSentenceEnding || keepRightUppercaseAlways || modelPredictedUppercase) {
            rightTrimmed
        } else {
            lowercaseFirstLetter(rightTrimmed)
        }

        return "$updatedLeft $updatedRight"
    }

    private fun tryOverlapMerge(
        accTokens: List<String>,
        nextTokens: List<String>,
    ): String? {
        val leftWindowStart = (accTokens.size - OVERLAP_SEARCH_WORDS).coerceAtLeast(0)
        val leftCount = accTokens.size - leftWindowStart
        val rightCount = minOf(nextTokens.size, OVERLAP_SEARCH_WORDS)
        if (leftCount < MIN_OVERLAP_MATCH_WORDS || rightCount < MIN_OVERLAP_MATCH_WORDS) {
            return null
        }

        val leftCores = Array(leftCount) { i -> wordCore(accTokens[leftWindowStart + i]) }
        val rightCores = Array(rightCount) { i -> wordCore(nextTokens[i]) }

        var bestMatchLen = 0
        var bestEdgePenalty = Int.MAX_VALUE
        var bestRightLead = Int.MAX_VALUE
        var bestLeftIdx = -1
        var bestRightIdx = -1

        val maxRightStart = minOf(MAX_EDGE_TRIM_WORDS, rightCount - MIN_OVERLAP_MATCH_WORDS)
        for (rIdx in 0..maxRightStart) {
            for (lIdx in 0..(leftCount - MIN_OVERLAP_MATCH_WORDS)) {
                val maxPossible = minOf(leftCount - lIdx, rightCount - rIdx)
                if (maxPossible < MIN_OVERLAP_MATCH_WORDS) continue

                var matched = 0
                while (matched < maxPossible) {
                    val lc = leftCores[lIdx + matched]
                    val rc = rightCores[rIdx + matched]
                    if (lc.isEmpty() || lc != rc) break
                    matched++
                }

                if (matched < MIN_OVERLAP_MATCH_WORDS) continue

                val leftTrail = (leftCount - 1) - (lIdx + matched - 1)
                if (leftTrail > MAX_EDGE_TRIM_WORDS) continue

                val edgePenalty = leftTrail + rIdx
                val isBetter = when {
                    matched > bestMatchLen -> true
                    matched < bestMatchLen -> false
                    edgePenalty < bestEdgePenalty -> true
                    edgePenalty > bestEdgePenalty -> false
                    rIdx < bestRightLead -> true
                    else -> false
                }
                if (isBetter) {
                    bestMatchLen = matched
                    bestEdgePenalty = edgePenalty
                    bestRightLead = rIdx
                    bestLeftIdx = lIdx
                    bestRightIdx = rIdx
                }
            }
        }

        if (bestMatchLen < MIN_OVERLAP_MATCH_WORDS) {
            return null
        }

        val leftStartIdx = leftWindowStart + bestLeftIdx
        val rightStartIdx = bestRightIdx

        val prefixTokens = accTokens.subList(0, leftStartIdx)
        val suffixTokens = nextTokens.subList(rightStartIdx, nextTokens.size).toMutableList()

        if (rightStartIdx == 0 && leftStartIdx > 0 && suffixTokens.isNotEmpty()) {
            val prevWord = accTokens[leftStartIdx - 1]
            val prevEndsSentence = prevWord.isNotEmpty() && prevWord.last() in SENTENCE_END_CHARS
            if (!prevEndsSentence && !shouldAlwaysPreserveUppercase(suffixTokens[0])) {
                suffixTokens[0] = lowercaseFirstLetter(suffixTokens[0])
            }
        }

        Log.i(TAG, "Overlap-merged seam (matched $bestMatchLen words)")

        return buildString {
            for (i in prefixTokens.indices) {
                if (i > 0) append(' ')
                append(prefixTokens[i])
            }
            for (i in suffixTokens.indices) {
                if (isNotEmpty()) append(' ')
                append(suffixTokens[i])
            }
        }
    }

    private suspend fun runPunctuationModel(text: String): String? {
        return inferenceMutex.withLock {
            withContext(Dispatchers.Default) {
                try {
                    synchronized(nativeLock) {
                        val active = punctuator ?: return@withContext null
                        active.addPunctuation(text)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "OnlinePunctuation.addPunctuation failed", t)
                    null
                }
            }
        }
    }

    private fun stripTrailingSeamPunctuation(text: String): String {
        var end = text.length
        while (end > 0 && text[end - 1] in STRIPPABLE_BOUNDARY_PUNCT) {
            end--
        }
        return text.substring(0, end)
    }

    private fun extractBoundaryPunctuation(token: String): String {
        if (token.isEmpty()) return ""
        return when (token.last()) {
            '.' -> "."
            '?' -> "?"
            '!' -> "!"
            ',' -> ","
            else -> ""
        }
    }

    private fun shouldAlwaysPreserveUppercase(word: String): Boolean {
        val core = word.trimEnd('.', ',', ';', '!', '?', ':', '"', '\'', ')', ']')
            .trimStart('"', '\'', '(', '[')
        if (core.isEmpty()) return false
        if (core in PRESERVED_UPPERCASE_WORDS) return true

        // Preserve all-caps acronyms (2+ letters, all uppercase, e.g. API, USA, FUTO, IME)
        val letters = core.filter { it.isLetter() }
        if (letters.length >= 2 && letters.all { it.isUpperCase() }) {
            return true
        }
        return false
    }

    private fun lowercaseFirstLetter(text: String): String {
        val idx = text.indexOfFirst { it.isLetter() }
        if (idx < 0 || !text[idx].isUpperCase()) return text
        val lowerChar = text[idx].lowercaseChar()
        return buildString(text.length) {
            append(text, 0, idx)
            append(lowerChar)
            append(text, idx + 1, text.length)
        }
    }

    private fun firstLetterIsUppercase(text: String): Boolean {
        val idx = text.indexOfFirst { it.isLetter() }
        return idx >= 0 && text[idx].isUpperCase()
    }

    private fun wordCore(token: String): String {
        return token.filter { it.isLetterOrDigit() }.lowercase(Locale.US)
    }

    private fun normalizeForPunctuationModel(token: String): String {
        val lowered = token.lowercase(Locale.US)
        val sb = StringBuilder(lowered.length)
        for (i in lowered.indices) {
            val ch = lowered[i]
            when {
                ch.isLetterOrDigit() -> sb.append(ch)
                (ch == '\'' || ch == '\u2019') &&
                    i > 0 && i < lowered.lastIndex &&
                    lowered[i - 1].isLetter() && lowered[i + 1].isLetter() -> {
                    sb.append('\'')
                }
            }
        }
        return sb.toString()
    }

    private fun copyAssetAtomically(
        context: Context,
        assetPath: String,
        targetFile: File,
    ) {
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        try {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            context.assets.open(assetPath).use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                    output.flush()
                }
            }
            if (!tempFile.renameTo(targetFile)) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }
}
