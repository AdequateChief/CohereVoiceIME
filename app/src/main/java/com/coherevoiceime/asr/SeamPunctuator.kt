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
 * Seam-only punctuation and capitalization stitcher powered by sherpa-onnx's
 * English `OnlinePunctuation` (`cnn-bilstm` int8) model.
 *
 * Cohere Transcribe 2.0 Nano already produces high-quality punctuation and casing
 * inside each audio chunk. When multiple chunks are stitched together, this object
 * runs the punctuation model ONLY on a small window across each seam (up to 7 words
 * before and 7 words after) and applies ONLY the boundary punctuation and first-word
 * capitalization decision, preserving 100% of Cohere's words, punctuation, and casing
 * everywhere else.
 */
object SeamPunctuator {
    private const val TAG = "SeamPunctuator"
    private const val COPY_BUFFER_SIZE = 64 * 1024

    const val ASSET_PUNCT_DIR = "punct-en"
    const val EXTRACTED_PUNCT_DIR = "punct-en"
    private const val MODEL_FILE = "model.int8.onnx"
    private const val VOCAB_FILE = "bpe.vocab"

    private const val WINDOW_WORDS = 7

    private val REQUIRED_FILES = listOf(MODEL_FILE, VOCAB_FILE)
    private val STRIPPABLE_BOUNDARY_PUNCT = charArrayOf('.', ',', ';')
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
     * Stitches [parts] together, adjusting ONLY the seam punctuation and next-word
     * capitalization between adjacent chunks. Gracefully falls back to plain space-joining
     * if the punctuation model is unavailable.
     */
    suspend fun stitch(context: Context, parts: List<String>): String {
        val cleaned = parts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        if (cleaned.isEmpty()) return ""
        if (cleaned.size == 1) return cleaned[0]

        val loaded = ensureLoaded(context).isSuccess && punctuator != null
        if (!loaded) {
            return cleaned.joinToString(" ")
        }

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

        // Preserve explicit question / exclamation marks at the end of the prior chunk.
        val lastChar = leftTrimmed.last()
        if (lastChar == '?' || lastChar == '!') {
            return "$leftTrimmed $rightTrimmed"
        }

        val accTokens = leftTrimmed.split(WHITESPACE_REGEX)
        val nextTokens = rightTrimmed.split(WHITESPACE_REGEX)
        if (accTokens.isEmpty() || nextTokens.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        val leftWindowOriginal = accTokens.takeLast(WINDOW_WORDS)
        val rightWindowOriginal = nextTokens.take(WINDOW_WORDS)

        val lastLeftOriginal = leftWindowOriginal.last()
        val lastLeftStripped = stripTrailingSeamPunctuation(lastLeftOriginal)
        if (lastLeftStripped.isEmpty()) {
            return "$leftTrimmed $rightTrimmed"
        }

        val firstRightOriginal = rightWindowOriginal.first()
        val keepRightUppercaseAlways = shouldAlwaysPreserveUppercase(firstRightOriginal)
        val firstRightForModel = if (keepRightUppercaseAlways) {
            firstRightOriginal
        } else {
            lowercaseFirstLetter(firstRightOriginal)
        }

        val leftWindowForModel = leftWindowOriginal.dropLast(1) + lastLeftStripped
        val rightWindowForModel = listOf(firstRightForModel) + rightWindowOriginal.drop(1)
        val windowText = (leftWindowForModel + rightWindowForModel).joinToString(" ")

        val punctuatedWindow = runPunctuationModel(windowText) ?: return "$leftTrimmed $rightTrimmed"
        val outTokens = punctuatedWindow.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }

        val boundaryIndex = leftWindowForModel.size - 1
        if (outTokens.size <= boundaryIndex + 1) {
            return "$leftTrimmed $rightTrimmed"
        }

        val outLeftLast = outTokens[boundaryIndex]
        val outRightFirst = outTokens[boundaryIndex + 1]

        // Guard against unexpected tokenization shifts: verify the seam words still align.
        if (!sameWordCore(outLeftLast, lastLeftStripped) || !sameWordCore(outRightFirst, firstRightOriginal)) {
            return "$leftTrimmed $rightTrimmed"
        }

        val predictedPunct = extractBoundaryPunctuation(outLeftLast)
        val isSentenceEnding = predictedPunct == "." || predictedPunct == "?" || predictedPunct == "!"
        val modelPredictedUppercase = firstLetterIsUppercase(outRightFirst)

        val updatedLeft = stripTrailingSeamPunctuation(leftTrimmed) + predictedPunct
        val updatedRight = if (isSentenceEnding || keepRightUppercaseAlways || modelPredictedUppercase) {
            rightTrimmed
        } else {
            lowercaseFirstLetter(rightTrimmed)
        }

        return "$updatedLeft $updatedRight"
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

    private fun sameWordCore(a: String, b: String): Boolean {
        val normA = a.filter { it.isLetterOrDigit() }.lowercase(Locale.US)
        val normB = b.filter { it.isLetterOrDigit() }.lowercase(Locale.US)
        return normA.isNotEmpty() && normA == normB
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
