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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class VoiceImeService : InputMethodService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioRecorder = AudioRecorder()
    private val transcriptionInFlight = AtomicBoolean(false)

    private var elapsedObserverJob: Job? = null
    private var amplitudeObserverJob: Job? = null
    private var preloadJob: Job? = null
    private var transcriptionJob: Job? = null

    private lateinit var indicatorDot: View
    private lateinit var levelBarFill: View
    private lateinit var levelBarTrack: LinearLayout
    private lateinit var spinner: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var cancelButton: Button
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
            setPadding(dp(16), dp(14), dp(16), dp(18))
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
            text = "Listening..."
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
                bottomMargin = dp(14)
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

        // Action button row: Cancel + Done / Transcribe
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        cancelButton = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedRect(COLOR_CANCEL_BG, dp(12).toFloat(), COLOR_BORDER)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(10)
            }
            setOnClickListener { onCancelClicked() }
        }

        doneButton = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = roundedRect(COLOR_ACCENT_BLUE, dp(12).toFloat())
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1.4f)
            setOnClickListener { onDoneClicked() }
        }

        buttonRow.addView(cancelButton)
        buttonRow.addView(doneButton)

        content.addView(statusRow)
        content.addView(levelBarTrack)
        content.addView(buttonRow)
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
                cancelLabel = "Back",
            )
            return
        }

        val availability = CohereRecognizerManager.checkModelAvailability(applicationContext)
        if (!availability.isReady) {
            showErrorBar(
                message = "Model files missing. Open CohereVoiceIME app to complete setup.",
                cancelLabel = "Back",
            )
            return
        }

        // Pre-warm model in the background while the user speaks if not yet cached.
        if (!CohereRecognizerManager.isLoaded()) {
            preloadJob = serviceScope.launch {
                CohereRecognizerManager.ensureLoaded(applicationContext)
            }
        }

        showListeningBar()
        val started = audioRecorder.startRecording { maxSamples ->
            // AudioRecorder may invoke this callback from its recording thread.
            serviceScope.launch {
                transcribeAndCommit(maxSamples)
            }
        }
        if (!started) {
            showErrorBar(
                message = "Unable to start microphone recording.",
                cancelLabel = "Back",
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

    private fun onCancelClicked() {
        stopActiveJobsAndRecording()
        returnToPreviousIme()
    }

    private fun onDoneClicked() {
        if (transcriptionInFlight.get()) return
        val samples = audioRecorder.stopRecording()
        transcribeAndCommit(samples)
    }

    private fun transcribeAndCommit(samples: FloatArray) {
        if (!transcriptionInFlight.compareAndSet(false, true)) return

        elapsedObserverJob?.cancel()
        amplitudeObserverJob?.cancel()

        if (samples.isEmpty()) {
            transcriptionInFlight.set(false)
            returnToPreviousIme()
            return
        }

        showTranscribingBar()

        transcriptionJob = serviceScope.launch {
            try {
                val result = CohereRecognizerManager.transcribe(applicationContext, samples)
                result.fold(
                    onSuccess = { output ->
                        val text = output.text.trim()
                        if (text.isNotEmpty()) {
                            currentInputConnection?.commitText(text, 1)
                        }
                        returnToPreviousIme()
                    },
                    onFailure = { throwable ->
                        showErrorBar(
                            message = throwable.message ?: "Transcription failed.",
                            cancelLabel = "Back",
                        )
                    },
                )
            } finally {
                transcriptionInFlight.set(false)
            }
        }
    }

    private fun stopActiveJobsAndRecording() {
        elapsedObserverJob?.cancel()
        elapsedObserverJob = null
        amplitudeObserverJob?.cancel()
        amplitudeObserverJob = null
        transcriptionJob?.cancel()
        transcriptionJob = null
        preloadJob?.cancel()
        preloadJob = null
        transcriptionInFlight.set(false)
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
        statusText.text = "Listening..."
        statusText.setTextColor(COLOR_TEXT_PRIMARY)
        timerText.visibility = View.VISIBLE
        timerText.text = formatElapsed(0f)
        levelBarTrack.visibility = View.VISIBLE
        updateAmplitudeVisuals(0f)
        cancelButton.text = "Cancel"
        doneButton.visibility = View.VISIBLE
        doneButton.isEnabled = true
        doneButton.alpha = 1f
        doneButton.text = "Done"
    }

    private fun showTranscribingBar() {
        if (!::statusText.isInitialized) return
        indicatorDot.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        statusText.text = "Transcribing..."
        statusText.setTextColor(COLOR_TEXT_PRIMARY)
        levelBarTrack.visibility = View.INVISIBLE
        cancelButton.text = "Cancel"
        doneButton.visibility = View.VISIBLE
        doneButton.isEnabled = false
        doneButton.alpha = 0.5f
        doneButton.text = "Transcribing..."
    }

    private fun showErrorBar(message: String, cancelLabel: String) {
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
        cancelButton.text = cancelLabel
        doneButton.visibility = View.GONE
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
        return String.format(Locale.US, "%.1fs / %ds", seconds, AudioRecorder.MAX_DURATION_SECONDS)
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

    companion object {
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
