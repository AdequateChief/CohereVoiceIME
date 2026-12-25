package com.coherevoiceime

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.coherevoiceime.asr.CohereRecognizerManager
import com.coherevoiceime.audio.AudioRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VoiceImeService : InputMethodService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioRecorder = AudioRecorder()
    private val finishingSession = AtomicBoolean(false)

    private var elapsedObserverJob: Job? = null
    private var amplitudeObserverJob: Job? = null
    private var preloadJob: Job? = null
    private var finalizeJob: Job? = null
    private var activePipeline: ChunkPipeline? = null

    private var rootView: View? = null
    private lateinit var indicatorDot: View
    private lateinit var levelBarFill: View
    private lateinit var levelBarTrack: LinearLayout
    private lateinit var spinner: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var backButton: Button
    private lateinit var doneButton: Button

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        rootView = root

        // Subtle top divider
        root.addView(
            View(this).apply {
                setBackgroundColor(COLOR_BORDER)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1),
                )
            },
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Top status row: live indicator dot / spinner, status label, elapsed timer
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        indicatorDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_RECORDING)
            }
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                marginEnd = dp(10)
            }
        }

        spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(10)
            }
        }

        statusText = TextView(this).apply {
            text = "Listening…"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        timerText = TextView(this).apply {
            text = formatElapsed(0f)
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        statusRow.addView(indicatorDot)
        statusRow.addView(spinner)
        statusRow.addView(statusText)
        statusRow.addView(timerText)

        // Compact live audio level bar
        levelBarTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect(COLOR_SURFACE_VARIANT, dp(4).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6),
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(16)
            }
        }

        levelBarFill = View(this).apply {
            background = roundedRect(COLOR_ACCENT_GREEN, dp(4).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.02f)
        }
        val levelBarSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.98f)
        }
        levelBarTrack.addView(levelBarFill)
        levelBarTrack.addView(levelBarSpacer)

        // Primary action area: large full-width Done pill (no Cancel button in recording bar).
        // A simple Back button is shown only in error states so the user is never stuck.
        val actionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        doneButton = Button(this).apply {
            text = "✓ Done"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = roundedRect(COLOR_ACCENT_BLUE, dp(18).toFloat())
            stateListAnimator = null
            minHeight = dp(68)
            minimumHeight = dp(68)
            setPadding(dp(28), dp(16), dp(28), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { onDoneClicked() }
        }

        backButton = Button(this).apply {
            text = "Back"
            isAllCaps = false
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedRect(COLOR_CANCEL_BG, dp(14).toFloat(), COLOR_BORDER)
            stateListAnimator = null
            minHeight = dp(52)
            minimumHeight = dp(52)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener { onBackClicked() }
        }

        actionContainer.addView(doneButton)
        actionContainer.addView(backButton)

        content.addView(statusRow)
        content.addView(levelBarTrack)
        content.addView(actionContainer)
        root.addView(content)

        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopActiveJobsAndRecording()

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            showErrorBar(
                message = "Grant Microphone permission in CohereVoiceIME app",
            )
            return
        }

        val availability = CohereRecognizerManager.checkModelAvailability(applicationContext)
        if (!availability.isReady) {
            showErrorBar(
                message = "Model files missing. Open CohereVoiceIME app to complete setup.",
            )
            return
        }

        // Pre-warm model in the background while the user speaks if not yet cached.
        if (!CohereRecognizerManager.isLoaded()) {
            preloadJob = serviceScope.launch {
                CohereRecognizerManager.ensureLoaded(applicationContext)
            }
        }

        val pipeline = createChunkPipeline()
        activePipeline = pipeline

        showListeningBar()
        val started = audioRecorder.startRecording(
            onMicReady = {
                rootView?.post { performCrispHaptic() }
            },
            onChunkReady = { chunk ->
                pipeline.enqueue(chunk)
            },
        )
        if (!started) {
            pipeline.cancel()
            activePipeline = null
            showErrorBar(
                message = "Unable to start microphone recording.",
            )
            return
        }

        startFlowObservers()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopActiveJobsAndRecording()
    }

    override fun onDestroy() {
        stopActiveJobsAndRecording()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createChunkPipeline(): ChunkPipeline {
        val pipeline = ChunkPipeline()
        pipeline.consumerJob = serviceScope.launch {
            for (chunk in pipeline.channel) {
                val result = CohereRecognizerManager.transcribe(applicationContext, chunk)
                result.fold(
                    onSuccess = { output ->
                        val text = output.text.trim()
                        if (text.isNotEmpty()) {
                            pipeline.transcriptParts.add(text)
                        }
                        val doneCount = pipeline.completedChunks.incrementAndGet()
                        if (!finishingSession.get() && ::statusText.isInitialized) {
                            val label = if (doneCount == 1) "1 part ready" else "$doneCount parts ready"
                            statusText.text = "Listening… ($label)"
                        }
                    },
                    onFailure = { throwable ->
                        pipeline.lastError = throwable
                    },
                )
            }
        }
        return pipeline
    }

    private fun startFlowObservers() {
        elapsedObserverJob?.cancel()
        amplitudeObserverJob?.cancel()

        elapsedObserverJob = serviceScope.launch {
            audioRecorder.elapsedSeconds.collectLatest { seconds ->
                timerText.text = formatElapsed(seconds)
            }
        }

        amplitudeObserverJob = serviceScope.launch {
            audioRecorder.amplitude.collectLatest { level ->
                updateAmplitudeVisuals(level)
            }
        }
    }

    private fun onBackClicked() {
        stopActiveJobsAndRecording()
        returnToPreviousIme()
    }

    private fun onDoneClicked() {
        if (!finishingSession.compareAndSet(false, true)) return

        performCrispHaptic()
        elapsedObserverJob?.cancel()
        amplitudeObserverJob?.cancel()

        val pipeline = activePipeline
        val tailSamples = audioRecorder.stopRecording()

        if (pipeline == null) {
            finishingSession.set(false)
            returnToPreviousIme()
            return
        }

        val hasPriorChunks = pipeline.enqueuedChunks.get() > 0
        val tailDurationSeconds = tailSamples.size.toFloat() / AudioRecorder.SAMPLE_RATE.toFloat()
        val shouldTranscribeTail = tailSamples.isNotEmpty() && (
            !hasPriorChunks ||
                (tailDurationSeconds >= MIN_TAIL_SECONDS && AudioRecorder.hasSpeech(tailSamples))
            )

        if (shouldTranscribeTail) {
            pipeline.enqueue(tailSamples)
        }
        pipeline.close()

        if (pipeline.enqueuedChunks.get() == 0) {
            activePipeline = null
            finishingSession.set(false)
            returnToPreviousIme()
            return
        }

        showTranscribingBar()

        finalizeJob = serviceScope.launch {
            try {
                pipeline.consumerJob?.join()
                val joined = pipeline.transcriptParts.joinToString(" ").trim()
                if (joined.isNotEmpty()) {
                    commitWithSmartLeadingSpace(joined)
                    returnToPreviousIme()
                } else if (pipeline.lastError != null) {
                    showErrorBar(
                        message = pipeline.lastError?.message ?: "Transcription failed.",
                    )
                } else {
                    returnToPreviousIme()
                }
            } finally {
                if (activePipeline === pipeline) {
                    activePipeline = null
                }
                finishingSession.set(false)
            }
        }
    }

    private fun commitWithSmartLeadingSpace(transcript: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)
        val needsLeadingSpace = !before.isNullOrEmpty() && run {
            val prevChar = before[before.length - 1]
            !prevChar.isWhitespace() &&
                prevChar !in NO_SPACE_AFTER_CHARS
        }
        val textToCommit = if (needsLeadingSpace) " $transcript" else transcript
        ic.commitText(textToCommit, 1)
    }

    private fun performCrispHaptic() {
        val view = rootView ?: return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        view.performHapticFeedback(constant)
    }

    private fun stopActiveJobsAndRecording() {
        elapsedObserverJob?.cancel()
        elapsedObserverJob = null
        amplitudeObserverJob?.cancel()
        amplitudeObserverJob = null
        finalizeJob?.cancel()
        finalizeJob = null
        preloadJob?.cancel()
        preloadJob = null
        activePipeline?.cancel()
        activePipeline = null
        finishingSession.set(false)
        audioRecorder.cancelRecording()
    }

    private fun showListeningBar() {
        if (!::statusText.isInitialized) return
        indicatorDot.visibility = View.VISIBLE
        indicatorDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_RECORDING)
        }
        spinner.visibility = View.GONE
        statusText.text = "Listening…"
        statusText.setTextColor(COLOR_TEXT_PRIMARY)
        timerText.visibility = View.VISIBLE
        timerText.text = formatElapsed(0f)
        levelBarTrack.visibility = View.VISIBLE
        updateAmplitudeVisuals(0f)
        doneButton.visibility = View.VISIBLE
        doneButton.isEnabled = true
        doneButton.alpha = 1f
        doneButton.text = "✓ Done"
        backButton.visibility = View.GONE
    }

    private fun showTranscribingBar() {
        if (!::statusText.isInitialized) return
        indicatorDot.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        statusText.text = "Transcribing…"
        statusText.setTextColor(COLOR_TEXT_PRIMARY)
        levelBarTrack.visibility = View.INVISIBLE
        doneButton.visibility = View.VISIBLE
        doneButton.isEnabled = false
        doneButton.alpha = 0.5f
        doneButton.text = "Transcribing…"
        backButton.visibility = View.GONE
    }

    private fun showErrorBar(message: String) {
        if (!::statusText.isInitialized) return
        indicatorDot.visibility = View.VISIBLE
        indicatorDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_WARNING)
        }
        spinner.visibility = View.GONE
        statusText.text = message
        statusText.setTextColor(COLOR_WARNING)
        timerText.visibility = View.GONE
        levelBarTrack.visibility = View.GONE
        doneButton.visibility = View.GONE
        backButton.visibility = View.VISIBLE
        backButton.text = "Back"
    }

    private fun updateAmplitudeVisuals(rawLevel: Float) {
        if (!::levelBarFill.isInitialized) return
        val clamped = rawLevel.coerceIn(0f, 1f)
        val fillWeight = 0.04f + (clamped * 0.96f)
        val fillParams = levelBarFill.layoutParams as LinearLayout.LayoutParams
        fillParams.weight = fillWeight
        levelBarFill.layoutParams = fillParams

        val spacer = levelBarTrack.getChildAt(1)
        val spacerParams = spacer.layoutParams as LinearLayout.LayoutParams
        spacerParams.weight = (1f - fillWeight).coerceAtLeast(0f)
        spacer.layoutParams = spacerParams

        val dotScale = 0.9f + (clamped * 0.45f)
        indicatorDot.scaleX = dotScale
        indicatorDot.scaleY = dotScale
    }

    private fun returnToPreviousIme() {
        val switched = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod()
            } else {
                @Suppress("DEPRECATION")
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                val token = window?.window?.attributes?.token
                if (imm != null && token != null) {
                    @Suppress("DEPRECATION")
                    imm.switchToLastInputMethod(token)
                } else {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
        if (!switched) {
            requestHideSelf(0)
        }
    }

    private fun formatElapsed(seconds: Float): String {
        val clamped = seconds.coerceAtLeast(0f)
        return if (clamped < 60f) {
            String.format(Locale.US, "%.1fs", clamped)
        } else {
            val totalSeconds = clamped.toInt()
            val minutes = totalSeconds / 60
            val remainderSeconds = totalSeconds % 60
            String.format(Locale.US, "%d:%02d", minutes, remainderSeconds)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    private fun roundedRect(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private class ChunkPipeline {
        val channel = Channel<FloatArray>(Channel.UNLIMITED)
        val enqueuedChunks = AtomicInteger(0)
        val completedChunks = AtomicInteger(0)
        val transcriptParts = mutableListOf<String>()
        var lastError: Throwable? = null
        var consumerJob: Job? = null

        fun enqueue(samples: FloatArray) {
            if (samples.isEmpty()) return
            enqueuedChunks.incrementAndGet()
            channel.trySend(samples)
        }

        fun close() {
            channel.close()
        }

        fun cancel() {
            channel.close()
            consumerJob?.cancel()
            consumerJob = null
        }
    }

    companion object {
        private const val MIN_TAIL_SECONDS = 0.25f
        private val NO_SPACE_AFTER_CHARS = charArrayOf(
            '(', '[', '{', '"', '\'', '\u201C', '\u2018', '/', '-',
        )

        private const val COLOR_BG = 0xFF10131A.toInt()
        private const val COLOR_SURFACE_VARIANT = 0xFF1F2534.toInt()
        private const val COLOR_BORDER = 0xFF2B3245.toInt()
        private const val COLOR_CANCEL_BG = 0xFF1D2230.toInt()
        private const val COLOR_ACCENT_BLUE = 0xFF3B82F6.toInt()
        private const val COLOR_ACCENT_GREEN = 0xFF34D399.toInt()
        private const val COLOR_RECORDING = 0xFFEF4444.toInt()
        private const val COLOR_WARNING = 0xFFFBBF24.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
    }
}
