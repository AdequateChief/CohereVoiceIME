package com.coherevoiceime.asr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.coherevoiceime.AppPreferences
import com.coherevoiceime.audio.AudioRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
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
import kotlin.math.abs
import kotlin.math.sqrt

data class ModelAvailability(
    val isReady: Boolean,
    val missingFiles: List<String>,
    val presentInFilesDir: Boolean,
    val presentInAssets: Boolean,
)

data class TranscriptionResult(
    val text: String,
    val latencyMs: Long,
)

/**
 * Manages the on-device sherpa-onnx Cohere Transcribe 2.0 Nano recognizer lifecycle.
 *
 * Cohere Transcribe in sherpa-onnx does not support Android AssetManager directly,
 * so model files are extracted from `assets/cohere-nano/` to `filesDir/cohere-nano-v2/`
 * and loaded via real filesystem paths with `assetManager = null`.
 */
object CohereRecognizerManager {
    private const val TAG = "CohereRecognizerManager"
    private const val COPY_BUFFER_SIZE = 64 * 1024

    const val ASSET_MODEL_DIR = "cohere-nano"
    const val EXTRACTED_MODEL_DIR = "cohere-nano-v2"
    private const val LEGACY_EXTRACTED_MODEL_DIR = "cohere-nano"

    private const val ENCODER_FILE = "cohere-encoder.int8.onnx"
    private const val DECODER_FILE = "cohere-decoder.int8.onnx"
    private const val TOKENS_FILE = "tokens.txt"

    val REQUIRED_FILES = listOf(
        ENCODER_FILE,
        DECODER_FILE,
        TOKENS_FILE,
    )

    private val loadMutex = Mutex()
    private val inferenceMutex = Mutex()
    private val nativeLock = Any()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    fun checkModelAvailability(context: Context): ModelAvailability {
        val appContext = context.applicationContext
        val modelDir = File(appContext.filesDir, EXTRACTED_MODEL_DIR)

        val filesInFilesDir = REQUIRED_FILES.filterTo(mutableSetOf()) { fileName ->
            val file = File(modelDir, fileName)
            file.isFile && file.length() > 0L
        }

        val assetEntries = runCatching {
            appContext.assets.list(ASSET_MODEL_DIR)?.toSet().orEmpty()
        }.getOrDefault(emptySet())

        val filesInAssets = REQUIRED_FILES.filterTo(mutableSetOf()) { fileName ->
            fileName in assetEntries
        }

        val missingFiles = REQUIRED_FILES.filter { fileName ->
            fileName !in filesInFilesDir && fileName !in filesInAssets
        }

        return ModelAvailability(
            isReady = missingFiles.isEmpty(),
            missingFiles = missingFiles,
            presentInFilesDir = filesInFilesDir.size == REQUIRED_FILES.size,
            presentInAssets = filesInAssets.size == REQUIRED_FILES.size,
        )
    }

    suspend fun ensureLoaded(context: Context): Result<Unit> {
        if (recognizer != null) {
            return Result.success(Unit)
        }

        val appContext = context.applicationContext
        return loadMutex.withLock {
            if (recognizer != null) {
                return@withLock Result.success(Unit)
            }

            withContext(Dispatchers.IO) {
                try {
                    val legacyDir = File(appContext.filesDir, LEGACY_EXTRACTED_MODEL_DIR)
                    if (legacyDir.exists()) {
                        val deleted = legacyDir.deleteRecursively()
                        Log.i(TAG, "Cleaned up legacy model directory ${legacyDir.absolutePath}: deleted=$deleted")
                    }

                    val modelDir = File(appContext.filesDir, EXTRACTED_MODEL_DIR)
                    if (!modelDir.exists() && !modelDir.mkdirs()) {
                        return@withContext Result.failure(
                            IOException("Failed to create model directory: ${modelDir.absolutePath}"),
                        )
                    }

                    val assetEntries = runCatching {
                        appContext.assets.list(ASSET_MODEL_DIR)?.toSet().orEmpty()
                    }.getOrDefault(emptySet())

                    for (fileName in REQUIRED_FILES) {
                        val targetFile = File(modelDir, fileName)
                        if (targetFile.isFile && targetFile.length() > 0L) {
                            continue
                        }
                        if (fileName in assetEntries) {
                            copyAssetAtomically(
                                context = appContext,
                                assetPath = "$ASSET_MODEL_DIR/$fileName",
                                targetFile = targetFile,
                            )
                        }
                    }

                    val missing = REQUIRED_FILES.filter { fileName ->
                        val file = File(modelDir, fileName)
                        !file.isFile || file.length() == 0L
                    }
                    if (missing.isNotEmpty()) {
                        return@withContext Result.failure(
                            IllegalStateException(
                                "Missing model files: ${missing.joinToString(", ")}. Run scripts/download_model.sh",
                            ),
                        )
                    }

                    val config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(
                            sampleRate = AudioRecorder.SAMPLE_RATE,
                            featureDim = 128,
                        ),
                        modelConfig = OfflineModelConfig(
                            cohereTranscribe = OfflineCohereTranscribeModelConfig(
                                encoder = File(modelDir, ENCODER_FILE).absolutePath,
                                decoder = File(modelDir, DECODER_FILE).absolutePath,
                                language = "en",
                                usePunct = true,
                                useItn = true,
                            ),
                            tokens = File(modelDir, TOKENS_FILE).absolutePath,
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                        ),
                        decodingMethod = "greedy_search",
                    )

                    val created = OfflineRecognizer(
                        assetManager = null,
                        config = config,
                    )

                    synchronized(nativeLock) {
                        val previous = recognizer
                        recognizer = created
                        previous?.release()
                    }

                    Log.i(TAG, "Loaded Cohere Transcribe 2.0 Nano model from ${modelDir.absolutePath}")
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to load Cohere Transcribe recognizer", t)
                    Result.failure(t)
                }
            }
        }
    }

    suspend fun transcribe(context: Context, samples: FloatArray): Result<TranscriptionResult> {
        val loadResult = ensureLoaded(context)
        if (loadResult.isFailure) {
            return Result.failure(
                loadResult.exceptionOrNull()
                    ?: IllegalStateException("Failed to load Cohere recognizer"),
            )
        }

        if (samples.isEmpty()) {
            Log.i(TAG, "Skipping transcription: 0 audio samples captured")
            return Result.success(TranscriptionResult(text = "", latencyMs = 0L))
        }

        var sumSquares = 0.0
        var peak = 0.0f
        for (sample in samples) {
            val absSample = abs(sample)
            if (absSample > peak) {
                peak = absSample
            }
            sumSquares += sample.toDouble() * sample.toDouble()
        }
        val rms = sqrt(sumSquares / samples.size)
        val durationSec = samples.size.toDouble() / AudioRecorder.SAMPLE_RATE
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "Transcribing audio: samples=%d (%.2fs), rms=%.5f, peak=%.5f",
                samples.size,
                durationSec,
                rms,
                peak,
            ),
        )

        val transcriptMode = AppPreferences.getTranscriptMode(context)

        return inferenceMutex.withLock {
            withContext(Dispatchers.Default) {
                try {
                    val startMs = SystemClock.elapsedRealtime()
                    var decodedText = ""

                    synchronized(nativeLock) {
                        val activeRecognizer = recognizer
                            ?: return@withContext Result.failure(
                                IllegalStateException("Cohere recognizer was released before transcription"),
                            )
                        activeRecognizer.createStream().use { stream ->
                            stream.setOption("language", "en")
                            stream.setOption("transcript_mode", transcriptMode.optionValue)
                            stream.acceptWaveform(samples, AudioRecorder.SAMPLE_RATE)
                            activeRecognizer.decode(stream)
                            decodedText = activeRecognizer.getResult(stream).text.trim()
                        }
                    }

                    val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                    Log.i(TAG, "Transcription completed in ${latencyMs}ms (${decodedText.length} chars)")
                    Result.success(TranscriptionResult(text = decodedText, latencyMs = latencyMs))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Transcription failed", t)
                    Result.failure(t)
                }
            }
        }
    }

    fun isLoaded(): Boolean = recognizer != null

    fun release() {
        synchronized(nativeLock) {
            val current = recognizer
            recognizer = null
            if (current != null) {
                runCatching { current.release() }
                    .onFailure { Log.w(TAG, "Error releasing OfflineRecognizer", it) }
            }
        }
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
