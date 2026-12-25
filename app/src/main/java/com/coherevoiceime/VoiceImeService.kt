package com.coherevoiceime

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.coherevoiceime.asr.CohereRecognizerManager
import com.coherevoiceime.asr.DictationCommandProcessor
import com.coherevoiceime.asr.SeamPunctuator
import com.coherevoiceime.audio.AudioRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceImeService : InputMethodService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioRecorder = AudioRecorder()
    private val finishingSession = AtomicBoolean(false)

    private var elapsedObserverJob: Job? = null
    private var amplitudeObserverJob: Job? = null
    private var preloadJob: Job? = null
    private var finalizeJob: Job? = null
    private var graceTimerJob: Job? = null
    private var activePipeline: ChunkPipeline? = null

    private var activePackageName: String? = null
    private val pendingDraftParts = mutableListOf<String>()
    private var pendingDraftPackageName: String? = null
    private var pendingDraftTimestampMs: Long = 0L

    private var pendingCommitText: String? = null
    private var pendingCommitPackageName: String? = null
    private var pendingCommitTimestampMs: Long = 0L

    @Volatile
    private var lastSpeechTimestampMs: Long = 0L

    private var screenOffReceiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                handleScreenOff()
            }
        }
    }

    private var rootView: View? = null
    private lateinit var indicatorDot: View
    private var indicatorDotDrawable: GradientDrawable? = null
    private lateinit var listeningLabel: TextView
    private lateinit var timerText: TextView
    private lateinit var partStatusPill: TextView

    private lateinit var finishCanvas: LinearLayout
    private lateinit var waveformView: WaveformView
    private lateinit var finishSpinner: ProgressBar
    private lateinit var canvasHintText: TextView
    private lateinit var errorText: TextView

    private lateinit var backspaceButton: TextView
    private lateinit var clearButton: TextView
    private lateinit var keyboardButton: TextView

    private lateinit var floatingOverlay: FloatingListeningOverlay

    override fun onCreate() {
        super.onCreate()
        floatingOverlay = FloatingListeningOverlay(
            context = this,
            onFinishClicked = { onFinishRequested() },
            onDismissClicked = { onDismissRequested() },
        )
        if (!screenOffReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenOffReceiverRegistered = true
        }
    }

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
            setPadding(dp(14), dp(8), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // 1. Top status strip (~22dp):
        //    Left: Always-visible pulsing dot + "Listening" + live timer ("0:24")
        //    Right: Compact status pill ("Transcribing part N…" -> "N parts saved")
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(24),
            )
        }

        val leftStatusGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        indicatorDotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_LIVE_DOT_IDLE)
        }
        indicatorDot = View(this).apply {
            background = indicatorDotDrawable
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(7)
            }
        }

        listeningLabel = TextView(this).apply {
            text = "Listening"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8)
            }
        }

        timerText = TextView(this).apply {
            text = formatElapsed(0f)
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        leftStatusGroup.addView(indicatorDot)
        leftStatusGroup.addView(listeningLabel)
        leftStatusGroup.addView(timerText)

        partStatusPill = TextView(this).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        statusRow.addView(leftStatusGroup)
        statusRow.addView(partStatusPill)

        // 2. Huge central tap-to-finish canvas (~88dp):
        //    Full-width rounded dark interactive surface with live 19-bar waveform + subtle label
        finishCanvas = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = rippleRoundedRect(
                fillColor = COLOR_CANVAS_BG,
                rippleColor = COLOR_CANVAS_RIPPLE,
                radiusPx = dp(16).toFloat(),
                strokeColor = COLOR_CANVAS_BORDER,
            )
            setPadding(dp(16), dp(10), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(88),
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            }
            setOnClickListener { onFinishCanvasClicked() }
        }

        val visualSlot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46),
            )
        }

        waveformView = WaveformView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        finishSpinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        }

        errorText = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setTextColor(COLOR_WARNING)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }

        visualSlot.addView(waveformView)
        visualSlot.addView(finishSpinner)
        visualSlot.addView(errorText)

        canvasHintText = TextView(this).apply {
            text = "Tap anywhere to finish & insert"
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
            }
        }

        finishCanvas.addView(visualSlot)
        finishCanvas.addView(canvasHintText)

        // 3. Low-profile bottom utility row (~30dp): Backspace, Clear, Keyboard
        val utilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(30),
            )
        }

        backspaceButton = createUtilityButton("⌫") {
            currentInputConnection?.deleteSurroundingText(1, 0)
        }
        clearButton = createUtilityButton("✕") {
            onClearClicked()
        }
        keyboardButton = createUtilityButton("⌨") {
            onKeyboardClicked()
        }

        utilityRow.addView(backspaceButton)
        utilityRow.addView(clearButton)
        utilityRow.addView(keyboardButton)

        content.addView(statusRow)
        content.addView(finishCanvas)
        content.addView(utilityRow)
        root.addView(content)

        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        cancelGraceTimer()

        val incomingPackage = info?.packageName

        // Auto-commit any ready-to-insert transcript finished from the floating orb while scrolled away.
        val readyText = pendingCommitText
        if (readyText != null) {
            if (isPendingCommitValidFor(incomingPackage)) {
                val isEditable = (info?.inputType ?: EditorInfo.TYPE_NULL) != EditorInfo.TYPE_NULL &&
                    currentInputConnection != null
                if (!isEditable) {
                    if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
                        floatingOverlay.showReadyToInsertState()
                    }
                    return
                }
                val committed = commitWithSmartLeadingSpace(readyText)
                if (committed) {
                    clearPendingCommit()
                    hideFloatingOverlay()
                    returnToPreviousIme()
                } else {
                    // Rare race while EditText is still attaching: retry once after 80ms.
                    serviceScope.launch {
                        delay(80L)
                        val stillPending = pendingCommitText
                        if (stillPending != null && isPendingCommitValidFor(incomingPackage)) {
                            val retryCommitted = currentInputConnection != null &&
                                commitWithSmartLeadingSpace(stillPending)
                            if (retryCommitted) {
                                clearPendingCommit()
                                hideFloatingOverlay()
                                returnToPreviousIme()
                            } else if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
                                floatingOverlay.showReadyToInsertState()
                            }
                        }
                    }
                }
                return
            } else {
                // Different app or expired (> 2 min): discard pending commit cleanly.
                clearPendingCommit()
                hideFloatingOverlay()
            }
        }

        hideFloatingOverlay()

        // If already listening live in the same app (e.g., user scrolled chat and tapped back),
        // seamlessly reattach UI without restarting mic or re-firing mic-ready haptic.
        val livePipeline = activePipeline
        if (audioRecorder.isRecording.value && livePipeline != null && !finishingSession.get()) {
            val sameApp = activePackageName == null ||
                incomingPackage == null ||
                incomingPackage == activePackageName
            if (sameApp) {
                if (activePackageName == null) {
                    activePackageName = incomingPackage
                }
                showListeningState(resetTimer = false)
                timerText.text = formatElapsed(audioRecorder.elapsedSeconds.value)
                updatePartStatusPill(livePipeline)
                startFlowObservers()
                return
            } else {
                // Different app opened while recording in background: stop old session cleanly.
                stopActiveJobsAndRecording(clearDraft = true)
            }
        } else if (finishingSession.get()) {
            // Still finalizing a previous tap; keep UI in finishing state.
            showFinishingState()
            return
        }

        // Discard pending draft if it belongs to a different app or has expired (> 2 min).
        prunePendingDraft(incomingPackage)

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            showErrorState("Grant Microphone permission in CohereVoiceIME app")
            return
        }

        val availability = CohereRecognizerManager.checkModelAvailability(applicationContext)
        if (!availability.isReady) {
            showErrorState("Model files missing. Open CohereVoiceIME app to complete setup.")
            return
        }

        activePackageName = incomingPackage
        startFreshListeningSession()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)

        // Continuous scroll-safe listening: if recording is live, immediately attach the
        // non-focusable floating orb BEFORE the IME window finishes hiding so the process
        // never drops to 0 visible windows on Android 14/15, keeping AudioRecord unmuted
        // and satisfying Android 15's visible-overlay FGS exemption.
        val livePipeline = activePipeline
        if (audioRecorder.isRecording.value && livePipeline != null && !finishingSession.get()) {
            lastSpeechTimestampMs = SystemClock.elapsedRealtime()
            val overlayShown = if (Settings.canDrawOverlays(this)) {
                showFloatingOverlay(livePipeline)
            } else {
                false
            }
            if (overlayShown) {
                MicForegroundService.start(applicationContext)
            }
            if (elapsedObserverJob?.isActive != true || amplitudeObserverJob?.isActive != true) {
                startFlowObservers()
            }
            startGraceTimer()
        } else if (pendingCommitText != null || (finishingSession.get() && ::floatingOverlay.isInitialized && floatingOverlay.isShowing)) {
            // Keep the finishing / ready-to-insert floating orb visible while scrolled away.
            elapsedObserverJob?.cancel()
            elapsedObserverJob = null
            amplitudeObserverJob?.cancel()
            amplitudeObserverJob = null
        } else {
            hideFloatingOverlay()
            elapsedObserverJob?.cancel()
            elapsedObserverJob = null
            amplitudeObserverJob?.cancel()
            amplitudeObserverJob = null
        }
    }

    override fun onDestroy() {
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            }
            screenOffReceiverRegistered = false
        }
        cancelGraceTimer()
        clearPendingCommit()
        hideFloatingOverlay()
        stopActiveJobsAndRecording(clearDraft = true)
        MicForegroundService.stop(applicationContext)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startFreshListeningSession() {
        stopActiveJobsAndRecording(clearDraft = false)
        lastSpeechTimestampMs = SystemClock.elapsedRealtime()

        // Pre-warm ASR and punctuation models in the background while the user speaks.
        preloadJob = serviceScope.launch {
            if (!CohereRecognizerManager.isLoaded()) {
                CohereRecognizerManager.ensureLoaded(applicationContext)
            }
            SeamPunctuator.ensureLoaded(applicationContext)
        }

        // Consume any non-expired pending draft for the same app.
        val seededParts = if (pendingDraftParts.isNotEmpty() && isPendingDraftValidFor(activePackageName)) {
            pendingDraftParts.toList().also { clearPendingDraft() }
        } else {
            clearPendingDraft()
            emptyList()
        }

        val pipeline = createChunkPipeline(seededParts)
        activePipeline = pipeline

        showListeningState(resetTimer = true)
        updatePartStatusPill(pipeline)

        // Start microphone foreground service while the IME window is visible so Android 14/15
        // does not silence AudioRecord if the host chat app hides the keyboard during scrolling.
        MicForegroundService.start(applicationContext)

        val started = audioRecorder.startRecording(
            onMicReady = {
                // Single crisp haptic at the very start of a fresh recording session.
                rootView?.post { performCrispHaptic() }
            },
            onChunkReady = { chunk ->
                lastSpeechTimestampMs = SystemClock.elapsedRealtime()
                pipeline.enqueue(chunk)
                serviceScope.launch {
                    if (activePipeline === pipeline && !finishingSession.get()) {
                        updatePartStatusPill(pipeline)
                    }
                }
            },
        )
        if (!started) {
            MicForegroundService.stop(applicationContext)
            pipeline.cancel()
            activePipeline = null
            showErrorState("Unable to start microphone recording.")
            return
        }

        startFlowObservers()
    }

    private fun handleScreenOff() {
        cancelGraceTimer()
        hideFloatingOverlay()
        elapsedObserverJob?.cancel()
        elapsedObserverJob = null
        amplitudeObserverJob?.cancel()
        amplitudeObserverJob = null
        MicForegroundService.stop(applicationContext)

        if (finishingSession.get()) return
        val pipeline = activePipeline ?: return
        if (!audioRecorder.isRecording.value) return

        val savedPackage = activePackageName
        val tailSamples = audioRecorder.stopRecording()
        preserveStoppedPipelineDraft(pipeline, savedPackage, tailSamples)
    }

    private fun startGraceTimer() {
        cancelGraceTimer()
        lastSpeechTimestampMs = SystemClock.elapsedRealtime()
        graceTimerJob = serviceScope.launch {
            while (true) {
                delay(GRACE_POLL_INTERVAL_MS)
                if (finishingSession.get()) return@launch
                if (!audioRecorder.isRecording.value) {
                    hideFloatingOverlay()
                    MicForegroundService.stop(applicationContext)
                    return@launch
                }
                val silentMs = SystemClock.elapsedRealtime() - lastSpeechTimestampMs
                if (silentMs >= GRACE_TIMEOUT_MS) {
                    break
                }
            }
            if (finishingSession.get()) return@launch
            hideFloatingOverlay()
            elapsedObserverJob?.cancel()
            elapsedObserverJob = null
            amplitudeObserverJob?.cancel()
            amplitudeObserverJob = null
            val pipeline = activePipeline ?: return@launch
            if (!audioRecorder.isRecording.value) {
                MicForegroundService.stop(applicationContext)
                return@launch
            }

            val savedPackage = activePackageName
            val tailSamples = audioRecorder.stopRecording()
            MicForegroundService.stop(applicationContext)
            preserveStoppedPipelineDraft(pipeline, savedPackage, tailSamples)
        }
    }

    private fun preserveStoppedPipelineDraft(
        pipeline: ChunkPipeline,
        savedPackage: String?,
        tailSamples: FloatArray,
    ) {
        val hasPriorChunks = pipeline.enqueuedChunks.get() > 0 || pipeline.transcriptParts.isNotEmpty()
        val tailDurationSeconds = tailSamples.size.toFloat() / AudioRecorder.SAMPLE_RATE.toFloat()
        val shouldTranscribeTail = tailSamples.isNotEmpty() && (
            !hasPriorChunks ||
                (tailDurationSeconds >= MIN_TAIL_SECONDS && AudioRecorder.hasSpeech(tailSamples))
            )

        if (shouldTranscribeTail) {
            pipeline.enqueue(tailSamples)
        }
        pipeline.close()

        serviceScope.launch {
            try {
                pipeline.consumerJob?.join()
                if (pipeline.transcriptParts.isNotEmpty()) {
                    pendingDraftParts.clear()
                    pendingDraftParts.addAll(pipeline.transcriptParts)
                    pendingDraftPackageName = savedPackage
                    pendingDraftTimestampMs = SystemClock.elapsedRealtime()
                }
            } finally {
                if (activePipeline === pipeline) {
                    activePipeline = null
                }
            }
        }
    }

    private fun cancelGraceTimer() {
        graceTimerJob?.cancel()
        graceTimerJob = null
    }

    private fun prunePendingDraft(incomingPackage: String?) {
        if (pendingDraftParts.isEmpty()) return
        if (!isPendingDraftValidFor(incomingPackage)) {
            clearPendingDraft()
        }
    }

    private fun isPendingDraftValidFor(packageName: String?): Boolean {
        if (pendingDraftParts.isEmpty()) return false
        val ageMs = SystemClock.elapsedRealtime() - pendingDraftTimestampMs
        if (ageMs < 0L || ageMs > DRAFT_TTL_MS) return false
        return pendingDraftPackageName == null ||
            packageName == null ||
            pendingDraftPackageName == packageName
    }

    private fun clearPendingDraft() {
        pendingDraftParts.clear()
        pendingDraftPackageName = null
        pendingDraftTimestampMs = 0L
    }

    private fun isPendingCommitValidFor(packageName: String?): Boolean {
        if (pendingCommitText.isNullOrEmpty()) return false
        val ageMs = SystemClock.elapsedRealtime() - pendingCommitTimestampMs
        if (ageMs < 0L || ageMs > DRAFT_TTL_MS) return false
        return pendingCommitPackageName == null ||
            packageName == null ||
            pendingCommitPackageName == packageName
    }

    private fun clearPendingCommit() {
        pendingCommitText = null
        pendingCommitPackageName = null
        pendingCommitTimestampMs = 0L
    }

    private fun createChunkPipeline(seededParts: List<String> = emptyList()): ChunkPipeline {
        val pipeline = ChunkPipeline(seededParts)
        pipeline.consumerJob = serviceScope.launch {
            for (chunk in pipeline.channel) {
                val result = CohereRecognizerManager.transcribe(applicationContext, chunk)
                result.fold(
                    onSuccess = { output ->
                        val text = output.text.trim()
                        if (text.isNotEmpty()) {
                            pipeline.transcriptParts.add(text)
                        }
                        pipeline.completedChunks.incrementAndGet()
                    },
                    onFailure = { throwable ->
                        pipeline.lastError = throwable
                    },
                )
                pipeline.inFlightChunks.decrementAndGet()
                if (activePipeline === pipeline && !finishingSession.get()) {
                    updatePartStatusPill(pipeline)
                }
            }
        }
        return pipeline
    }

    private fun startFlowObservers() {
        elapsedObserverJob?.cancel()
        amplitudeObserverJob?.cancel()

        elapsedObserverJob = serviceScope.launch {
            audioRecorder.elapsedSeconds.collectLatest { seconds ->
                if (::timerText.isInitialized) {
                    timerText.text = formatElapsed(seconds)
                }
                if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
                    floatingOverlay.updateElapsed(seconds)
                }
            }
        }

        amplitudeObserverJob = serviceScope.launch {
            audioRecorder.amplitude.collectLatest { level ->
                if (level >= SPEECH_ACTIVITY_THRESHOLD) {
                    lastSpeechTimestampMs = SystemClock.elapsedRealtime()
                }
                updateAmplitudeVisuals(level)
                if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
                    floatingOverlay.updateAmplitude(level)
                }
            }
        }
    }

    private fun showFloatingOverlay(pipeline: ChunkPipeline): Boolean {
        if (!::floatingOverlay.isInitialized) return false
        return floatingOverlay.show(
            elapsedSeconds = audioRecorder.elapsedSeconds.value,
            inFlightChunks = pipeline.inFlightChunks.get(),
            completedChunks = pipeline.completedChunks.get(),
        )
    }

    private fun hideFloatingOverlay() {
        if (::floatingOverlay.isInitialized) {
            floatingOverlay.hide()
        }
    }

    private fun onFinishRequested() {
        if (isInputViewShown && currentInputConnection != null) {
            onFinishCanvasClicked()
            return
        }

        // Scrolled away on the floating orb: stop recording immediately, finish transcribing
        // and stitching in the background, then auto-insert as soon as the text box is focused.
        if (!finishingSession.compareAndSet(false, true)) return

        cancelGraceTimer()
        clearPendingDraft()
        clearPendingCommit()
        elapsedObserverJob?.cancel()
        elapsedObserverJob = null
        amplitudeObserverJob?.cancel()
        amplitudeObserverJob = null

        val pipeline = activePipeline
        val savedPackage = activePackageName
        val tailSamples = audioRecorder.stopRecording()
        MicForegroundService.stop(applicationContext)

        if (pipeline == null) {
            finishingSession.set(false)
            hideFloatingOverlay()
            return
        }

        val hasPriorChunks = pipeline.enqueuedChunks.get() > 0 || pipeline.transcriptParts.isNotEmpty()
        val tailDurationSeconds = tailSamples.size.toFloat() / AudioRecorder.SAMPLE_RATE.toFloat()
        val shouldTranscribeTail = tailSamples.isNotEmpty() && (
            !hasPriorChunks ||
                (tailDurationSeconds >= MIN_TAIL_SECONDS && AudioRecorder.hasSpeech(tailSamples))
            )

        if (shouldTranscribeTail) {
            pipeline.enqueue(tailSamples)
        }
        pipeline.close()

        if (pipeline.enqueuedChunks.get() == 0 && pipeline.transcriptParts.isEmpty()) {
            activePipeline = null
            finishingSession.set(false)
            hideFloatingOverlay()
            return
        }

        if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
            floatingOverlay.showFinishingState()
        }

        finalizeJob = serviceScope.launch {
            var readyStitched: String? = null
            try {
                pipeline.consumerJob?.join()
                val stitched = SeamPunctuator.stitch(applicationContext, pipeline.transcriptParts)
                val processed = DictationCommandProcessor.process(applicationContext, stitched)
                if (processed.isNotEmpty()) {
                    readyStitched = processed
                }
            } finally {
                if (activePipeline === pipeline) {
                    activePipeline = null
                }
                finishingSession.set(false)
            }

            val text = readyStitched
            if (!text.isNullOrEmpty()) {
                if (isInputViewShown && currentInputConnection != null && commitWithSmartLeadingSpace(text)) {
                    hideFloatingOverlay()
                    returnToPreviousIme()
                } else {
                    pendingCommitText = text
                    pendingCommitPackageName = savedPackage
                    pendingCommitTimestampMs = SystemClock.elapsedRealtime()
                    if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
                        floatingOverlay.showReadyToInsertState()
                    }
                }
            } else {
                hideFloatingOverlay()
            }
        }
    }

    private fun onDismissRequested() {
        cancelGraceTimer()
        clearPendingCommit()
        stopActiveJobsAndRecording(clearDraft = true)
    }

    private fun onClearClicked() {
        cancelGraceTimer()
        stopActiveJobsAndRecording(clearDraft = true)
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED &&
            CohereRecognizerManager.checkModelAvailability(applicationContext).isReady
        ) {
            startFreshListeningSession()
        } else {
            returnToPreviousIme()
        }
    }

    private fun onKeyboardClicked() {
        cancelGraceTimer()
        stopActiveJobsAndRecording(clearDraft = true)
        returnToPreviousIme()
    }

    private fun onFinishCanvasClicked() {
        if (!finishingSession.compareAndSet(false, true)) return

        cancelGraceTimer()
        hideFloatingOverlay()
        clearPendingDraft()
        elapsedObserverJob?.cancel()
        elapsedObserverJob = null
        amplitudeObserverJob?.cancel()
        amplitudeObserverJob = null

        val pipeline = activePipeline
        val savedPackage = activePackageName
        val tailSamples = audioRecorder.stopRecording()
        MicForegroundService.stop(applicationContext)

        if (pipeline == null) {
            finishingSession.set(false)
            returnToPreviousIme()
            return
        }

        val hasPriorChunks = pipeline.enqueuedChunks.get() > 0 || pipeline.transcriptParts.isNotEmpty()
        val tailDurationSeconds = tailSamples.size.toFloat() / AudioRecorder.SAMPLE_RATE.toFloat()
        val shouldTranscribeTail = tailSamples.isNotEmpty() && (
            !hasPriorChunks ||
                (tailDurationSeconds >= MIN_TAIL_SECONDS && AudioRecorder.hasSpeech(tailSamples))
            )

        if (shouldTranscribeTail) {
            pipeline.enqueue(tailSamples)
        }
        pipeline.close()

        if (pipeline.enqueuedChunks.get() == 0 && pipeline.transcriptParts.isEmpty()) {
            activePipeline = null
            finishingSession.set(false)
            returnToPreviousIme()
            return
        }

        showFinishingState()

        finalizeJob = serviceScope.launch {
            try {
                pipeline.consumerJob?.join()
                val stitched = SeamPunctuator.stitch(applicationContext, pipeline.transcriptParts)
                val processed = DictationCommandProcessor.process(applicationContext, stitched)
                if (processed.isNotEmpty()) {
                    val committed = commitWithSmartLeadingSpace(processed)
                    if (committed) {
                        returnToPreviousIme()
                    } else if (pipeline.transcriptParts.isNotEmpty()) {
                        pendingDraftParts.clear()
                        pendingDraftParts.addAll(pipeline.transcriptParts)
                        pendingDraftPackageName = savedPackage
                        pendingDraftTimestampMs = SystemClock.elapsedRealtime()
                    }
                } else if (pipeline.lastError != null) {
                    showErrorState(
                        pipeline.lastError?.message ?: "Transcription failed.",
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

    private fun commitWithSmartLeadingSpace(transcript: String): Boolean {
        val ic = currentInputConnection ?: return false
        if (transcript.startsWith('\n')) {
            return ic.commitText(transcript, 1)
        }
        val before = ic.getTextBeforeCursor(1, 0)
        val needsLeadingSpace = !before.isNullOrEmpty() && run {
            val prevChar = before[before.length - 1]
            !prevChar.isWhitespace() &&
                prevChar !in NO_SPACE_AFTER_CHARS
        }
        val textToCommit = if (needsLeadingSpace) " $transcript" else transcript
        return ic.commitText(textToCommit, 1)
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

    private fun stopActiveJobsAndRecording(clearDraft: Boolean) {
        hideFloatingOverlay()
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
        MicForegroundService.stop(applicationContext)
        if (clearDraft) {
            clearPendingDraft()
            clearPendingCommit()
        }
    }

    private fun showListeningState(resetTimer: Boolean) {
        if (!::listeningLabel.isInitialized) return
        indicatorDot.visibility = View.VISIBLE
        val dotDrawable = indicatorDotDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }.also {
            indicatorDotDrawable = it
            indicatorDot.background = it
        }
        dotDrawable.setColor(COLOR_LIVE_DOT_IDLE)
        indicatorDot.scaleX = 0.90f
        indicatorDot.scaleY = 0.90f
        indicatorDot.alpha = 0.72f
        listeningLabel.text = "Listening"
        listeningLabel.setTextColor(COLOR_TEXT_PRIMARY)
        timerText.visibility = View.VISIBLE
        if (resetTimer) {
            timerText.text = formatElapsed(0f)
        }

        finishCanvas.isEnabled = true
        finishCanvas.isClickable = true
        finishCanvas.alpha = 1f
        waveformView.visibility = View.VISIBLE
        waveformView.reset()
        finishSpinner.visibility = View.GONE
        errorText.visibility = View.GONE
        canvasHintText.visibility = View.VISIBLE
        canvasHintText.text = "Tap anywhere to finish & insert"
        canvasHintText.setTextColor(COLOR_TEXT_MUTED)

        backspaceButton.isEnabled = true
        backspaceButton.alpha = 1f
        clearButton.isEnabled = true
        clearButton.alpha = 1f
    }

    private fun showFinishingState() {
        if (!::listeningLabel.isInitialized) return
        finishCanvas.isEnabled = false
        finishCanvas.isClickable = false
        finishCanvas.alpha = 0.85f
        waveformView.visibility = View.INVISIBLE
        finishSpinner.visibility = View.VISIBLE
        errorText.visibility = View.GONE
        canvasHintText.visibility = View.VISIBLE
        canvasHintText.text = "Finishing…"
        canvasHintText.setTextColor(COLOR_ACCENT_BLUE_TEXT)

        backspaceButton.isEnabled = false
        backspaceButton.alpha = 0.4f
        clearButton.isEnabled = false
        clearButton.alpha = 0.4f
    }

    private fun showErrorState(message: String) {
        if (!::listeningLabel.isInitialized) return
        indicatorDot.visibility = View.VISIBLE
        val dotDrawable = indicatorDotDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }.also {
            indicatorDotDrawable = it
            indicatorDot.background = it
        }
        dotDrawable.setColor(COLOR_WARNING)
        indicatorDot.scaleX = 1f
        indicatorDot.scaleY = 1f
        indicatorDot.alpha = 1f
        listeningLabel.text = "Attention"
        listeningLabel.setTextColor(COLOR_WARNING)
        timerText.visibility = View.GONE
        partStatusPill.visibility = View.GONE

        finishCanvas.isEnabled = false
        finishCanvas.isClickable = false
        finishCanvas.alpha = 1f
        waveformView.visibility = View.GONE
        finishSpinner.visibility = View.GONE
        errorText.visibility = View.VISIBLE
        errorText.text = message
        canvasHintText.visibility = View.GONE

        backspaceButton.isEnabled = false
        backspaceButton.alpha = 0.4f
        clearButton.isEnabled = true
        clearButton.alpha = 1f
    }

    private fun updatePartStatusPill(pipeline: ChunkPipeline) {
        val inFlight = pipeline.inFlightChunks.get()
        val savedCount = pipeline.completedChunks.get()

        if (::floatingOverlay.isInitialized && floatingOverlay.isShowing) {
            floatingOverlay.updatePartStatus(inFlight, savedCount)
        }

        if (!::partStatusPill.isInitialized) return

        when {
            inFlight > 0 -> {
                val partNumber = savedCount + 1
                partStatusPill.visibility = View.VISIBLE
                partStatusPill.text = "Transcribing part $partNumber…"
                partStatusPill.setTextColor(COLOR_ACCENT_BLUE_TEXT)
                partStatusPill.background = roundedRect(
                    fillColor = COLOR_PILL_ACTIVE_BG,
                    radiusPx = dp(10).toFloat(),
                    strokeColor = COLOR_PILL_ACTIVE_BORDER,
                )
            }
            savedCount > 0 -> {
                partStatusPill.visibility = View.VISIBLE
                partStatusPill.text = if (savedCount == 1) "1 part saved" else "$savedCount parts saved"
                partStatusPill.setTextColor(COLOR_TEXT_SECONDARY)
                partStatusPill.background = roundedRect(
                    fillColor = COLOR_PILL_MUTED_BG,
                    radiusPx = dp(10).toFloat(),
                    strokeColor = COLOR_BORDER,
                )
            }
            else -> {
                partStatusPill.visibility = View.GONE
            }
        }
    }

    private fun updateAmplitudeVisuals(rawLevel: Float) {
        if (!::waveformView.isInitialized) return
        val clamped = rawLevel.coerceIn(0f, 1f)
        waveformView.pushAmplitude(clamped)

        val boosted = sqrt((clamped * 3.5f).coerceIn(0f, 1f))
        val dotColor = ColorUtils.blendARGB(COLOR_LIVE_DOT_IDLE, COLOR_LIVE_DOT_ACTIVE, boosted)
        indicatorDotDrawable?.setColor(dotColor)
        indicatorDot.alpha = 0.72f + (boosted * 0.28f)
        val dotScale = 0.90f + (boosted * 0.40f)
        indicatorDot.scaleX = dotScale
        indicatorDot.scaleY = dotScale
    }

    private fun createUtilityButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isClickable = true
            isFocusable = true
            background = rippleRoundedRect(
                fillColor = Color.TRANSPARENT,
                rippleColor = COLOR_UTILITY_RIPPLE,
                radiusPx = dp(8).toFloat(),
            )
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1f,
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setOnClickListener { onClick() }
        }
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
        val totalSeconds = seconds.coerceAtLeast(0f).toInt()
        val minutes = totalSeconds / 60
        val remainderSeconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, remainderSeconds)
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

    private fun rippleRoundedRect(
        fillColor: Int,
        rippleColor: Int,
        radiusPx: Float,
        strokeColor: Int? = null,
    ): RippleDrawable {
        val content = roundedRect(fillColor, radiusPx, strokeColor)
        val mask = roundedRect(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private class ChunkPipeline(seededParts: List<String> = emptyList()) {
        val channel = Channel<FloatArray>(Channel.UNLIMITED)
        val enqueuedChunks = AtomicInteger(0)
        val inFlightChunks = AtomicInteger(0)
        val completedChunks = AtomicInteger(seededParts.size)
        val transcriptParts = seededParts.toMutableList()
        var lastError: Throwable? = null
        var consumerJob: Job? = null

        fun enqueue(samples: FloatArray) {
            if (samples.isEmpty()) return
            enqueuedChunks.incrementAndGet()
            inFlightChunks.incrementAndGet()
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
        private const val GRACE_TIMEOUT_MS = 45_000L
        private const val GRACE_POLL_INTERVAL_MS = 1_000L
        private const val SPEECH_ACTIVITY_THRESHOLD = 0.015f
        private const val DRAFT_TTL_MS = 120_000L

        private val NO_SPACE_AFTER_CHARS = charArrayOf(
            '(', '[', '{', '"', '\'', '\u201C', '\u2018', '/', '-',
        )

        private const val COLOR_BG = 0xFF0E1219.toInt()
        private const val COLOR_BORDER = 0xFF252D3D.toInt()
        private const val COLOR_CANVAS_BG = 0xFF161C28.toInt()
        private const val COLOR_CANVAS_BORDER = 0xFF2B3548.toInt()
        private const val COLOR_CANVAS_RIPPLE = 0x3338BDF8
        private const val COLOR_UTILITY_RIPPLE = 0x2694A3B8

        private const val COLOR_LIVE_DOT_IDLE = 0xFF2D6A56.toInt()
        private const val COLOR_LIVE_DOT_ACTIVE = 0xFF34D399.toInt()

        private const val COLOR_PILL_ACTIVE_BG = 0xFF172B4D.toInt()
        private const val COLOR_PILL_ACTIVE_BORDER = 0xFF2563EB.toInt()
        private const val COLOR_PILL_MUTED_BG = 0xFF1B2230.toInt()
        private const val COLOR_ACCENT_BLUE_TEXT = 0xFF60A5FA.toInt()

        private const val COLOR_WARNING = 0xFFFBBF24.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF64748B.toInt()
    }
}

/**
 * Custom glowing reactive waveform view responding to live microphone amplitude.
 * Used in both VoiceImeService (19 bars) and FloatingListeningOverlay (compact 13 bars).
 */
internal class WaveformView(
    context: Context,
    private val barCount: Int = 19,
) : View(context) {
    private val barLevels = FloatArray(barCount) { MIN_LEVEL }
    private val rect = RectF()
    private val glowRect = RectF()
    private var phase = 0f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun reset() {
        for (i in 0 until barCount) {
            barLevels[i] = MIN_LEVEL
        }
        phase = 0f
        invalidate()
    }

    fun pushAmplitude(amplitude: Float) {
        val boosted = sqrt((amplitude * 3.5f).coerceIn(0f, 1f))
        phase += 0.55f
        val center = (barCount - 1) / 2f

        for (i in 0 until barCount) {
            val distNorm = if (center > 0f) abs(i - center) / center else 0f
            // Smooth bell-curve envelope so center bars rise taller than edges
            val envelope = 1f - (distNorm * distNorm * 0.65f)
            val wave = 0.72f + 0.28f * sin(phase + i * 0.75f)
            val target = max(MIN_LEVEL, boosted * envelope * wave)
            // Fast attack, smooth decay
            val current = barLevels[i]
            barLevels[i] = if (target > current) {
                current + (target - current) * 0.65f
            } else {
                current + (target - current) * 0.28f
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barSpacing = w / (barCount * 2f)
        val barWidth = (barSpacing * 0.92f).coerceAtLeast(3f)
        val totalSpan = barCount * barWidth + (barCount - 1) * barSpacing
        val startX = (w - totalSpan) / 2f
        val centerY = h / 2f
        val cornerRadius = barWidth / 2f
        val glowExpand = barWidth * 0.45f

        for (i in 0 until barCount) {
            val level = barLevels[i].coerceIn(MIN_LEVEL, 1f)
            val t = ((level - MIN_LEVEL) / (1f - MIN_LEVEL)).coerceIn(0f, 1f)
            val barColor = if (t <= 0.5f) {
                ColorUtils.blendARGB(COLOR_WAVEFORM_IDLE, COLOR_WAVEFORM_MID, t * 2f)
            } else {
                ColorUtils.blendARGB(COLOR_WAVEFORM_MID, COLOR_WAVEFORM_PEAK, (t - 0.5f) * 2f)
            }

            val barHeight = (h * (0.14f + 0.82f * level)).coerceAtLeast(barWidth)
            val left = startX + i * (barWidth + barSpacing)
            val top = centerY - barHeight / 2f
            rect.set(left, top, left + barWidth, top + barHeight)

            if (t > 0.08f) {
                val glowAlpha = (t * 78f).toInt().coerceIn(0, 78)
                glowPaint.color = ColorUtils.setAlphaComponent(barColor, glowAlpha)
                glowRect.set(
                    rect.left - glowExpand,
                    (rect.top - glowExpand).coerceAtLeast(0f),
                    rect.right + glowExpand,
                    (rect.bottom + glowExpand).coerceAtMost(h),
                )
                val glowRadius = (glowRect.width() / 2f).coerceAtLeast(cornerRadius)
                canvas.drawRoundRect(glowRect, glowRadius, glowRadius, glowPaint)
            }

            val barAlpha = (195 + (t * 60f).toInt()).coerceIn(195, 255)
            barPaint.color = ColorUtils.setAlphaComponent(barColor, barAlpha)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, barPaint)
        }
    }

    companion object {
        private const val MIN_LEVEL = 0.06f
        private const val COLOR_WAVEFORM_IDLE = 0xFF3D4A5C.toInt()
        private const val COLOR_WAVEFORM_MID = 0xFF38BDF8.toInt()
        private const val COLOR_WAVEFORM_PEAK = 0xFF34D399.toInt()
    }
}
