package com.coherevoiceime.audio

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono 16-bit PCM audio on a dedicated background thread and converts
 * samples to normalized floats in [-1.0, 1.0].
 *
 * Supports two modes:
 * - Unlimited pause-stitched mode (when `onChunkReady` is provided): keeps `AudioRecord`
 *   open continuously, slicing audio at natural pauses, breath pauses, or a 32s hard cap
 *   (splitting at the quietest 100ms window in the last 3s and carrying the tail forward).
 * - Single-chunk mode (when `onChunkReady` is null): captures up to [maxDurationSeconds]
 *   and invokes `onMaxDurationReached`.
 */
class AudioRecorder(
    private val maxDurationSeconds: Int = MAX_DURATION_SECONDS,
) {
    private val maxSamples: Int = maxDurationSeconds.coerceAtLeast(1) * SAMPLE_RATE

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0f)
    val elapsedSeconds: StateFlow<Float> = _elapsedSeconds.asStateFlow()

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val stateLock = Any()
    private var activeSession: RecordingSession? = null

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startRecording(
        onMicReady: () -> Unit = {},
        onChunkReady: ((FloatArray) -> Unit)? = null,
        onMaxDurationReached: (FloatArray) -> Unit = {},
    ): Boolean {
        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBufferBytes")
            return false
        }

        // At least 2x min buffer or 200 ms of 16-bit PCM mono audio.
        val bufferSizeBytes = maxOf(minBufferBytes * 2, (SAMPLE_RATE / 5) * BYTES_PER_SAMPLE)
        val chunkBufferCapacity = if (onChunkReady != null) HARD_SPLIT_SAMPLES else maxSamples

        val session: RecordingSession = synchronized(stateLock) {
            if (activeSession != null) {
                Log.w(TAG, "startRecording called while already recording")
                return false
            }

            val audioRecord = createAndStartAudioRecord(bufferSizeBytes) ?: return false
            val newSession = RecordingSession(
                audioRecord = audioRecord,
                buffer = FloatArray(chunkBufferCapacity),
            )
            activeSession = newSession
            _elapsedSeconds.value = 0f
            _amplitude.value = 0f
            _isRecording.value = true
            newSession
        }

        val captureThread = Thread(
            { runCaptureLoop(session, onMicReady, onChunkReady, onMaxDurationReached) },
            "CohereVoiceIME-AudioCapture",
        ).apply {
            priority = Thread.MAX_PRIORITY
        }
        session.thread = captureThread
        captureThread.start()
        return true
    }

    fun stopRecording(): FloatArray {
        val session = synchronized(stateLock) {
            val current = activeSession ?: return FloatArray(0)
            activeSession = null
            current
        }

        session.shouldContinue.set(false)
        session.stopAudioRecordSafely()
        joinThreadSafely(session.thread)
        session.releaseAudioRecordSafely()

        _isRecording.value = false
        _amplitude.value = 0f

        return session.extractSamples()
    }

    fun cancelRecording() {
        val session = synchronized(stateLock) {
            val current = activeSession ?: return
            activeSession = null
            current
        }

        session.cancelled.set(true)
        session.shouldContinue.set(false)
        session.stopAudioRecordSafely()
        joinThreadSafely(session.thread)
        session.releaseAudioRecordSafely()

        _isRecording.value = false
        _elapsedSeconds.value = 0f
        _amplitude.value = 0f
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun createAndStartAudioRecord(bufferSizeBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            var candidate: AudioRecord? = null
            try {
                candidate = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes,
                )
                if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord failed to initialize for source=$source")
                    candidate.release()
                    continue
                }
                candidate.startRecording()
                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "AudioRecord failed to enter RECORDING state for source=$source")
                    candidate.release()
                    continue
                }
                return candidate
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord setup failed for source=$source", e)
                runCatching { candidate?.release() }
            }
        }
        Log.e(TAG, "Unable to initialize AudioRecord with any audio source")
        return null
    }

    private fun runCaptureLoop(
        session: RecordingSession,
        onMicReady: () -> Unit,
        onChunkReady: ((FloatArray) -> Unit)?,
        onMaxDurationReached: (FloatArray) -> Unit,
    ) {
        val readChunk = ShortArray(READ_CHUNK_SAMPLES)
        var reachedMaxDuration = false
        var micReadyFired = false
        var totalSamplesCaptured = 0L

        // Pause-stitching state for the current chunk (used when onChunkReady != null)
        var speechDetectedInChunk = false
        var continuousSilenceSamples = 0

        try {
            while (session.shouldContinue.get()) {
                val remaining = session.buffer.size - session.sampleCount
                if (remaining <= 0) {
                    if (onChunkReady == null) {
                        reachedMaxDuration = true
                        break
                    }
                    // Defensive fallback; hard split below normally keeps space available.
                    val splitState = emitHardSplitChunk(session, onChunkReady)
                    speechDetectedInChunk = splitState.speechDetected
                    continuousSilenceSamples = splitState.trailingSilenceSamples
                    continue
                }

                val toRead = minOf(readChunk.size, remaining)
                val readCount = session.readSafely(readChunk, toRead)
                if (readCount < 0) {
                    if (session.shouldContinue.get()) {
                        Log.e(TAG, "AudioRecord.read returned error code: $readCount")
                    }
                    break
                }
                if (readCount == 0) {
                    continue
                }

                if (!micReadyFired && !session.cancelled.get()) {
                    micReadyFired = true
                    runCatching { onMicReady() }
                        .onFailure { Log.w(TAG, "onMicReady callback threw", it) }
                }

                var sumSquares = 0.0
                val dst = session.buffer
                var offset = session.sampleCount
                for (i in 0 until readCount) {
                    val sample = (readChunk[i] / 32768.0f).coerceIn(-1.0f, 1.0f)
                    dst[offset++] = sample
                    sumSquares += (sample * sample).toDouble()
                }
                session.sampleCount = offset
                totalSamplesCaptured += readCount

                val rms = sqrt(sumSquares / readCount).toFloat()
                _amplitude.value = (rms * AMPLITUDE_GAIN).coerceIn(0f, 1f)
                _elapsedSeconds.value = totalSamplesCaptured.toFloat() / SAMPLE_RATE.toFloat()

                if (onChunkReady == null) {
                    if (offset >= maxSamples) {
                        reachedMaxDuration = true
                        break
                    }
                } else {
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        speechDetectedInChunk = true
                    }
                    if (rms < SILENCE_RMS_THRESHOLD) {
                        continuousSilenceSamples += readCount
                    } else {
                        continuousSilenceSamples = 0
                    }

                    val chunkDurationSeconds = offset.toFloat() / SAMPLE_RATE.toFloat()
                    val silenceDurationSeconds = continuousSilenceSamples.toFloat() / SAMPLE_RATE.toFloat()

                    val naturalPauseSplit =
                        chunkDurationSeconds >= MIN_CHUNK_SECONDS &&
                            chunkDurationSeconds < SOFT_SPLIT_SECONDS &&
                            speechDetectedInChunk &&
                            silenceDurationSeconds >= NATURAL_PAUSE_SILENCE_SECONDS

                    val softBreathPauseSplit =
                        chunkDurationSeconds >= SOFT_SPLIT_SECONDS &&
                            silenceDurationSeconds >= SOFT_SPLIT_SILENCE_SECONDS

                    when {
                        naturalPauseSplit || softBreathPauseSplit -> {
                            if (!session.cancelled.get()) {
                                val chunk = dst.copyOf(offset)
                                session.sampleCount = 0
                                speechDetectedInChunk = false
                                continuousSilenceSamples = 0
                                runCatching { onChunkReady(chunk) }
                                    .onFailure { Log.e(TAG, "onChunkReady callback threw", it) }
                            }
                        }
                        offset >= HARD_SPLIT_SAMPLES -> {
                            if (!session.cancelled.get()) {
                                val splitState = emitHardSplitChunk(session, onChunkReady)
                                speechDetectedInChunk = splitState.speechDetected
                                continuousSilenceSamples = splitState.trailingSilenceSamples
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error in audio capture loop", t)
        }

        // Only the thread that claims activeSession from stateLock handles completion cleanup
        // and callback delivery. If stopRecording() or cancelRecording() already claimed it,
        // they will join this thread and release AudioRecord.
        val claimedByCaptureThread = synchronized(stateLock) {
            if (activeSession === session) {
                activeSession = null
                true
            } else {
                false
            }
        }

        if (claimedByCaptureThread) {
            session.shouldContinue.set(false)
            session.stopAudioRecordSafely()
            session.releaseAudioRecordSafely()
            _isRecording.value = false
            _amplitude.value = 0f

            if (onChunkReady == null && reachedMaxDuration && !session.cancelled.get()) {
                val captured = session.extractSamples()
                onMaxDurationReached(captured)
            }
        }
    }

    private data class TailChunkState(
        val speechDetected: Boolean,
        val trailingSilenceSamples: Int,
    )

    private fun emitHardSplitChunk(
        session: RecordingSession,
        onChunkReady: (FloatArray) -> Unit,
    ): TailChunkState {
        val buffer = session.buffer
        val count = session.sampleCount
        val splitIndex = findLowestRmsSplitIndex(buffer, count)
        val prefix = buffer.copyOfRange(0, splitIndex)
        val tailCount = (count - splitIndex).coerceAtLeast(0)

        if (tailCount > 0) {
            System.arraycopy(buffer, splitIndex, buffer, 0, tailCount)
        }
        session.sampleCount = tailCount

        runCatching { onChunkReady(prefix) }
            .onFailure { Log.e(TAG, "onChunkReady callback threw on hard split", it) }

        return analyzeTailState(buffer, tailCount)
    }

    private fun findLowestRmsSplitIndex(buffer: FloatArray, count: Int): Int {
        val searchStart = (count - HARD_SPLIT_SEARCH_SAMPLES).coerceAtLeast(0)
        if (count - searchStart < HARD_SPLIT_WINDOW_SAMPLES) {
            return count
        }

        var bestWindowStart = searchStart
        var lowestMeanSquare = Double.MAX_VALUE
        var windowStart = searchStart
        while (windowStart + HARD_SPLIT_WINDOW_SAMPLES <= count) {
            var sumSq = 0.0
            val windowEnd = windowStart + HARD_SPLIT_WINDOW_SAMPLES
            for (i in windowStart until windowEnd) {
                val s = buffer[i].toDouble()
                sumSq += s * s
            }
            val meanSq = sumSq / HARD_SPLIT_WINDOW_SAMPLES
            if (meanSq < lowestMeanSquare) {
                lowestMeanSquare = meanSq
                bestWindowStart = windowStart
            }
            windowStart += HARD_SPLIT_WINDOW_SAMPLES
        }

        return (bestWindowStart + HARD_SPLIT_WINDOW_SAMPLES / 2).coerceIn(1, count)
    }

    private fun analyzeTailState(buffer: FloatArray, tailCount: Int): TailChunkState {
        if (tailCount <= 0) {
            return TailChunkState(speechDetected = false, trailingSilenceSamples = 0)
        }
        var speechDetected = false
        var trailingSilence = 0
        var offset = 0
        while (offset < tailCount) {
            val frameLen = minOf(READ_CHUNK_SAMPLES, tailCount - offset)
            var sumSq = 0.0
            for (i in offset until offset + frameLen) {
                val s = buffer[i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / frameLen).toFloat()
            if (rms >= SPEECH_RMS_THRESHOLD) {
                speechDetected = true
            }
            if (rms < SILENCE_RMS_THRESHOLD) {
                trailingSilence += frameLen
            } else {
                trailingSilence = 0
            }
            offset += frameLen
        }
        return TailChunkState(
            speechDetected = speechDetected,
            trailingSilenceSamples = trailingSilence,
        )
    }

    private fun joinThreadSafely(thread: Thread?) {
        if (thread == null || thread === Thread.currentThread()) return
        try {
            thread.join(THREAD_JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private class RecordingSession(
        val audioRecord: AudioRecord,
        val buffer: FloatArray,
    ) {
        val shouldContinue = AtomicBoolean(true)
        val cancelled = AtomicBoolean(false)
        @Volatile
        var sampleCount: Int = 0
        @Volatile
        var thread: Thread? = null

        private val recordLock = Any()
        private var stopped = false
        private var released = false

        fun readSafely(dest: ShortArray, count: Int): Int {
            // Do not hold recordLock across blocking read(); AudioRecord.stop() is designed
            // to be called concurrently from another thread to unblock read().
            if (released) return AudioRecord.ERROR_INVALID_OPERATION
            return try {
                audioRecord.read(dest, 0, count)
            } catch (_: IllegalStateException) {
                AudioRecord.ERROR_INVALID_OPERATION
            }
        }

        fun stopAudioRecordSafely() {
            synchronized(recordLock) {
                if (stopped || released) return
                stopped = true
                try {
                    if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop()
                    }
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AudioRecord.stop() threw IllegalStateException", e)
                }
            }
        }

        fun releaseAudioRecordSafely() {
            synchronized(recordLock) {
                if (released) return
                released = true
                stopped = true
                try {
                    audioRecord.release()
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord.release() threw exception", e)
                }
            }
        }

        fun extractSamples(): FloatArray {
            if (cancelled.get()) return FloatArray(0)
            val count = sampleCount.coerceIn(0, buffer.size)
            return buffer.copyOf(count)
        }
    }

    companion object {
        private const val TAG = "AudioRecorder"
        private const val BYTES_PER_SAMPLE = 2
        private const val READ_CHUNK_SAMPLES = 800 // 50 ms at 16 kHz
        private const val AMPLITUDE_GAIN = 3.0f
        private const val THREAD_JOIN_TIMEOUT_MS = 2_000L

        const val SAMPLE_RATE = 16_000
        const val MAX_DURATION_SECONDS = 34
        const val MAX_SAMPLES = SAMPLE_RATE * MAX_DURATION_SECONDS

        const val HARD_SPLIT_SECONDS = 32
        const val HARD_SPLIT_SAMPLES = SAMPLE_RATE * HARD_SPLIT_SECONDS
        private const val HARD_SPLIT_SEARCH_SECONDS = 3
        private const val HARD_SPLIT_SEARCH_SAMPLES = SAMPLE_RATE * HARD_SPLIT_SEARCH_SECONDS
        private const val HARD_SPLIT_WINDOW_SAMPLES = SAMPLE_RATE / 10 // 100 ms

        const val SPEECH_RMS_THRESHOLD = 0.015f
        const val SILENCE_RMS_THRESHOLD = 0.012f
        private const val MIN_CHUNK_SECONDS = 8.0f
        private const val NATURAL_PAUSE_SILENCE_SECONDS = 4.0f
        private const val SOFT_SPLIT_SECONDS = 25.0f
        private const val SOFT_SPLIT_SILENCE_SECONDS = 0.7f

        /**
         * Returns true if any 50 ms frame in [samples] reaches [SPEECH_RMS_THRESHOLD].
         */
        fun hasSpeech(samples: FloatArray, threshold: Float = SPEECH_RMS_THRESHOLD): Boolean {
            if (samples.isEmpty()) return false
            var offset = 0
            while (offset < samples.size) {
                val frameLen = minOf(READ_CHUNK_SAMPLES, samples.size - offset)
                var sumSq = 0.0
                for (i in offset until offset + frameLen) {
                    val s = samples[i].toDouble()
                    sumSq += s * s
                }
                if (sqrt(sumSq / frameLen).toFloat() >= threshold) {
                    return true
                }
                offset += frameLen
            }
            return false
        }
    }
}
