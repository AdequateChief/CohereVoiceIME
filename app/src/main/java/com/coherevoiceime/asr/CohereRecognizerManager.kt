package com.coherevoiceime.asr

import android.content.Context
import android.os.SystemClock
import android.util.Log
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
 * Manages the on-device sherpa-onnx Cohere Transcribe Nano recognizer lifecycle.
 *
 * Cohere Transcribe in sherpa-onnx v2.0.4 does not support Android AssetManager directly,
 * so model files are extracted from `assets/cohere-nano/` to `filesDir/cohere-nano/` and
 * loaded via real filesystem paths with `assetManager = null`.
 */
object CohereRecognizerManager {
    private const val TAG = "CohereRecognizerManager"
    private const val COPY_BUFFER_SIZE = 64 * 1024

    const val ASSET_MODEL_DIR = "cohere-nano"
    val REQUIRED_FILES = listOf(
        "encoder.onnx",
        "encoder.onnx.data",
        "decoder.onnx",
        "decoder.onnx.data",
        "tokens.txt",
    )

    private val loadMutex = Mutex()
    private val inferenceMutex = Mutex()
    private val nativeLock = Any()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    fun checkModelAvailability(context: Context): ModelAvailability {
        val appContext = context.applicationContext
        val modelDir = File(appContext.filesDir, ASSET_MODEL_DIR)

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
                    val modelDir = File(appContext.filesDir, ASSET_MODEL_DIR)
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
                            featureDim = 80,
                        ),
                        modelConfig = OfflineModelConfig(
                            cohereTranscribe = OfflineCohereTranscribeModelConfig(
                                encoder = File(modelDir, "encoder.onnx").absolutePath,
                                decoder = File(modelDir, "decoder.onnx").absolutePath,
                                language = "en",
                                usePunct = true,
                                useItn = true,
                            ),
                            tokens = File(modelDir, "tokens.txt").absolutePath,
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

                    Log.i(TAG, "Loaded Cohere Transcribe model from ${modelDir.absolutePath}")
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
            return Result.success(TranscriptionResult(text = "", latencyMs = 0L))
        }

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
                            stream.acceptWaveform(samples, AudioRecorder.SAMPLE_RATE)
                            activeRecognizer.decode(stream)
                            decodedText = activeRecognizer.getResult(stream).text.trim()
                        }
                    }

                    val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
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
