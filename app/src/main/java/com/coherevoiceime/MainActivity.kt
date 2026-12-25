package com.coherevoiceime

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.coherevoiceime.asr.CohereRecognizerManager
import com.coherevoiceime.asr.DictationCommandProcessor
import com.coherevoiceime.asr.ModelAvailability
import com.coherevoiceime.asr.SeamPunctuator
import com.coherevoiceime.audio.AudioRecorder
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val DarkPalette = darkColorScheme(
    primary = Color(0xFF4F8CFF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF1A2A4A),
    onPrimaryContainer = Color(0xFFD8E6FF),
    secondary = Color(0xFF34D399),
    onSecondary = Color(0xFF04261B),
    background = Color(0xFF0D1017),
    onBackground = Color(0xFFE9EDF5),
    surface = Color(0xFF151923),
    onSurface = Color(0xFFE9EDF5),
    surfaceVariant = Color(0xFF1E2433),
    onSurfaceVariant = Color(0xFF9AA4B8),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0B0B),
    outline = Color(0xFF2B3245),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = DarkPalette) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    CohereVoiceSetupScreen()
                }
            }
        }
    }
}

@Composable
private fun CohereVoiceSetupScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val audioRecorder = remember { AudioRecorder() }
    val isRecording by audioRecorder.isRecording.collectAsState()
    val elapsedSeconds by audioRecorder.elapsedSeconds.collectAsState()
    val amplitude by audioRecorder.amplitude.collectAsState()

    var hasMicPermission by remember { mutableStateOf(hasRecordAudioPermission(context)) }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var permissionRequestedOnce by remember { mutableStateOf(false) }

    var transcriptMode by remember { mutableStateOf(AppPreferences.getTranscriptMode(context)) }
    var voiceNewlineEnabled by remember { mutableStateOf(AppPreferences.isVoiceNewlineEnabled(context)) }
    var newlineStyle by remember { mutableStateOf(AppPreferences.getNewlineStyle(context)) }

    var modelAvailability by remember {
        mutableStateOf(CohereRecognizerManager.checkModelAvailability(context))
    }
    var isModelLoaded by remember { mutableStateOf(CohereRecognizerManager.isLoaded()) }
    var isModelLoading by remember { mutableStateOf(false) }
    var modelLoadError by remember { mutableStateOf<String?>(null) }

    var isTranscribing by remember { mutableStateOf(false) }
    var inFlightParts by remember { mutableIntStateOf(0) }
    var completedParts by remember { mutableIntStateOf(0) }
    var transcript by remember { mutableStateOf("") }
    var latencyMs by remember { mutableStateOf<Long?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val finishingSession = remember { AtomicBoolean(false) }
    var activePipeline by remember { mutableStateOf<MainChunkPipeline?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission = granted
        if (!granted) {
            errorMessage = "Microphone permission is required for offline voice input."
        } else {
            errorMessage = null
        }
    }

    fun triggerModelPreload() {
        if (!modelAvailability.isReady || isModelLoading || CohereRecognizerManager.isLoaded()) {
            isModelLoaded = CohereRecognizerManager.isLoaded()
            return
        }
        isModelLoading = true
        modelLoadError = null
        scope.launch {
            val result = CohereRecognizerManager.ensureLoaded(context.applicationContext)
            SeamPunctuator.ensureLoaded(context.applicationContext)
            isModelLoading = false
            result.fold(
                onSuccess = {
                    isModelLoaded = CohereRecognizerManager.isLoaded()
                    modelLoadError = null
                },
                onFailure = { throwable ->
                    isModelLoaded = false
                    modelLoadError = throwable.message ?: "Failed to load offline ASR model."
                },
            )
        }
    }

    fun refreshModelStatus() {
        modelAvailability = CohereRecognizerManager.checkModelAvailability(context)
        isModelLoaded = CohereRecognizerManager.isLoaded()
        modelLoadError = null
        if (modelAvailability.isReady && !isModelLoaded) {
            triggerModelPreload()
        }
    }

    fun cancelActiveSession() {
        activePipeline?.cancel()
        activePipeline = null
        audioRecorder.cancelRecording()
        finishingSession.set(false)
        isTranscribing = false
        inFlightParts = 0
        completedParts = 0
    }

    fun startDictationSession() {
        cancelActiveSession()
        errorMessage = null
        transcript = ""
        latencyMs = null
        inFlightParts = 0
        completedParts = 0

        val pipeline = MainChunkPipeline()
        pipeline.consumerJob = scope.launch {
            for (chunk in pipeline.channel) {
                val result = CohereRecognizerManager.transcribe(context.applicationContext, chunk)
                isModelLoaded = CohereRecognizerManager.isLoaded()
                result.fold(
                    onSuccess = { output ->
                        pipeline.totalLatencyMs += output.latencyMs
                        val partText = output.text.trim()
                        if (partText.isNotEmpty()) {
                            pipeline.transcriptParts.add(partText)
                            val stitched = SeamPunctuator.stitch(
                                context.applicationContext,
                                pipeline.transcriptParts.toList(),
                            )
                            transcript = DictationCommandProcessor.process(
                                context.applicationContext,
                                stitched,
                            )
                        }
                        completedParts = pipeline.completedChunks.incrementAndGet()
                    },
                    onFailure = { throwable ->
                        pipeline.lastError = throwable
                    },
                )
                inFlightParts = pipeline.inFlightChunks.decrementAndGet().coerceAtLeast(0)
            }
        }
        activePipeline = pipeline

        val started = audioRecorder.startRecording(
            onMicReady = {
                view.post { performCrispHaptic(view) }
            },
            onChunkReady = { chunk ->
                pipeline.enqueue(chunk)
                view.post {
                    if (activePipeline === pipeline && !finishingSession.get()) {
                        inFlightParts = pipeline.inFlightChunks.get()
                    }
                }
            },
        )
        if (!started) {
            pipeline.cancel()
            activePipeline = null
            errorMessage = "Could not start microphone recording."
        }
    }

    fun stopDictationSession() {
        if (!finishingSession.compareAndSet(false, true)) return

        val pipeline = activePipeline
        val tailSamples = audioRecorder.stopRecording()

        if (pipeline == null) {
            finishingSession.set(false)
            errorMessage = "No audio captured. Speak for a moment before stopping."
            return
        }

        val hasPriorChunks = pipeline.enqueuedChunks.get() > 0
        val tailDurationSeconds = tailSamples.size.toFloat() / AudioRecorder.SAMPLE_RATE.toFloat()
        val shouldTranscribeTail = tailSamples.isNotEmpty() && (
            !hasPriorChunks ||
                (tailDurationSeconds >= 0.25f && AudioRecorder.hasSpeech(tailSamples))
            )

        if (shouldTranscribeTail) {
            pipeline.enqueue(tailSamples)
            inFlightParts = pipeline.inFlightChunks.get()
        }
        pipeline.close()

        if (pipeline.enqueuedChunks.get() == 0) {
            activePipeline = null
            finishingSession.set(false)
            errorMessage = "No audio captured. Hold or speak for a moment before stopping."
            return
        }

        isTranscribing = true
        errorMessage = null

        scope.launch {
            try {
                pipeline.consumerJob?.join()
                val stitched = SeamPunctuator.stitch(
                    context.applicationContext,
                    pipeline.transcriptParts.toList(),
                )
                val processed = DictationCommandProcessor.process(
                    context.applicationContext,
                    stitched,
                )
                transcript = processed
                latencyMs = pipeline.totalLatencyMs
                errorMessage = when {
                    processed.isNotBlank() -> null
                    pipeline.lastError != null -> pipeline.lastError?.message ?: "Transcription failed."
                    else -> "No speech detected."
                }
            } finally {
                if (activePipeline === pipeline) {
                    activePipeline = null
                }
                isTranscribing = false
                inFlightParts = 0
                completedParts = 0
                finishingSession.set(false)
            }
        }
    }

    // Request RECORD_AUDIO once on initial launch if not yet granted.
    LaunchedEffect(Unit) {
        if (!hasMicPermission && !permissionRequestedOnce) {
            permissionRequestedOnce = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Pre-warm the model on a background thread whenever model files are available.
    LaunchedEffect(modelAvailability.isReady) {
        if (modelAvailability.isReady && !isModelLoaded && !isModelLoading) {
            triggerModelPreload()
        }
    }

    // Sync permission & preference state on resume and ensure mic is released if the screen stops.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    hasMicPermission = hasRecordAudioPermission(context)
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    transcriptMode = AppPreferences.getTranscriptMode(context)
                    voiceNewlineEnabled = AppPreferences.isVoiceNewlineEnabled(context)
                    newlineStyle = AppPreferences.getNewlineStyle(context)
                }
                Lifecycle.Event.ON_STOP -> {
                    if (audioRecorder.isRecording.value) {
                        cancelActiveSession()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cancelActiveSession()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "CohereVoiceIME",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "Strictly offline on-device speech recognition for FUTO Keyboard",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Status & Setup Card
            SetupStatusCard(
                hasMicPermission = hasMicPermission,
                onRequestMicPermission = {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                modelAvailability = modelAvailability,
                isModelLoaded = isModelLoaded,
                isModelLoading = isModelLoading,
                modelLoadError = modelLoadError,
                onRefreshModel = { refreshModelStatus() },
                hasOverlayPermission = hasOverlayPermission,
                onEnableOverlayPermission = {
                    val packageIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(packageIntent)
                    } catch (_: Exception) {
                        val fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(fallbackIntent)
                    }
                },
            )

            // Dictation Settings Card
            DictationSettingsCard(
                transcriptMode = transcriptMode,
                onSelectTranscriptMode = { mode ->
                    transcriptMode = mode
                    AppPreferences.setTranscriptMode(context, mode)
                },
                voiceNewlineEnabled = voiceNewlineEnabled,
                onToggleVoiceNewline = { enabled ->
                    voiceNewlineEnabled = enabled
                    AppPreferences.setVoiceNewlineEnabled(context, enabled)
                },
                newlineStyle = newlineStyle,
                onSelectNewlineStyle = { style ->
                    newlineStyle = style
                    AppPreferences.setNewlineStyle(context, style)
                },
            )

            // Tap-to-Talk Test Card
            TapToTalkCard(
                enabled = hasMicPermission && modelAvailability.isReady && !isTranscribing,
                isRecording = isRecording,
                isTranscribing = isTranscribing,
                elapsedSeconds = elapsedSeconds,
                amplitude = amplitude,
                inFlightParts = inFlightParts,
                completedParts = completedParts,
                onToggleTalk = {
                    if (isRecording) {
                        stopDictationSession()
                    } else if (
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        hasMicPermission = false
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        startDictationSession()
                    }
                },
                onCancelRecording = {
                    cancelActiveSession()
                    errorMessage = null
                },
            )

            // Transcript & Latency Card
            TranscriptCard(
                transcript = transcript,
                transcriptMode = transcriptMode,
                latencyMs = latencyMs,
                errorMessage = errorMessage,
                isTranscribing = isTranscribing,
            )

            // Android Input Method Settings shortcut
            FilledTonalButton(
                onClick = {
                    val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Open Input Method Settings",
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SetupStatusCard(
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    modelAvailability: ModelAvailability,
    isModelLoaded: Boolean,
    isModelLoading: Boolean,
    modelLoadError: String?,
    onRefreshModel: () -> Unit,
    hasOverlayPermission: Boolean,
    onEnableOverlayPermission: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "System Readiness",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onRefreshModel) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Refresh model status",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Microphone permission row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (hasMicPermission) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = if (hasMicPermission) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            Color(0xFFFBBF24)
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = "Microphone Permission",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (hasMicPermission) "Granted" else "Required for voice recording",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!hasMicPermission) {
                    Button(
                        onClick = onRequestMicPermission,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text("Grant")
                    }
                }
            }

            // Model files & cache row
            val modelSource = when {
                modelAvailability.presentInFilesDir -> "Loaded from app storage"
                modelAvailability.presentInAssets -> "Bundled in APK assets"
                else -> "Missing model files"
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isModelLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            imageVector = if (modelAvailability.isReady && modelLoadError == null) {
                                Icons.Rounded.CheckCircle
                            } else {
                                Icons.Rounded.Warning
                            },
                            contentDescription = null,
                            tint = when {
                                modelLoadError != null -> MaterialTheme.colorScheme.error
                                modelAvailability.isReady -> MaterialTheme.colorScheme.secondary
                                else -> Color(0xFFFBBF24)
                            },
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column {
                        Text(
                            text = "Cohere Transcribe 2.0 Nano (int8)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                isModelLoading -> "Pre-warming model in background..."
                                modelLoadError != null -> modelLoadError
                                isModelLoaded -> "Ready & cached in memory ($modelSource)"
                                modelAvailability.isReady -> "Model files ready ($modelSource)"
                                else -> "Model files missing"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (modelLoadError != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }

            if (!modelAvailability.isReady) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Missing files:",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFFBBF24),
                        fontWeight = FontWeight.SemiBold,
                    )
                    modelAvailability.missingFiles.forEach { fileName ->
                        Text(
                            text = "• $fileName",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Run scripts/download_model.sh on your host machine to download the quantized model files, then rebuild or push them to the device and tap Refresh.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Scroll-Safe Floating Bar (SYSTEM_ALERT_WINDOW) row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (hasOverlayPermission) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.Info
                        },
                        contentDescription = null,
                        tint = if (hasOverlayPermission) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = "Scroll-Safe Floating Bar",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (hasOverlayPermission) {
                                "Enabled (keeps mic live while scrolling)"
                            } else {
                                "Allow display over other apps to keep mic live while scrolling"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!hasOverlayPermission) {
                    Spacer(modifier = Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = onEnableOverlayPermission,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text("Enable")
                    }
                }
            }
        }
    }
}

@Composable
private fun TapToTalkCard(
    enabled: Boolean,
    isRecording: Boolean,
    isTranscribing: Boolean,
    elapsedSeconds: Float,
    amplitude: Float,
    inFlightParts: Int,
    completedParts: Int,
    onToggleTalk: () -> Unit,
    onCancelRecording: () -> Unit,
) {
    val buttonColor by animateColorAsState(
        targetValue = when {
            isRecording -> Color(0xFFEF4444)
            enabled -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        animationSpec = tween(durationMillis = 200),
        label = "micButtonColor",
    )
    val animatedLevel by animateFloatAsState(
        targetValue = if (isRecording) amplitude.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 80),
        label = "audioLevel",
    )
    val pulseScale by animateFloatAsState(
        targetValue = if (isRecording) 1f + (amplitude.coerceIn(0f, 1f) * 0.14f) else 1f,
        animationSpec = tween(durationMillis = 80),
        label = "pulseScale",
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = when {
                    isTranscribing -> "Finishing…"
                    isRecording -> "Listening — Tap to Stop & Insert"
                    else -> "Tap to Talk"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (isRecording && (inFlightParts > 0 || completedParts > 0)) {
                val isChunkActive = inFlightParts > 0
                val pillText = if (isChunkActive) {
                    "Transcribing part ${completedParts + 1}…"
                } else if (completedParts == 1) {
                    "1 part saved"
                } else {
                    "$completedParts parts saved"
                }
                Text(
                    text = pillText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isChunkActive) Color(0xFF60A5FA) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isChunkActive) Color(0xFF172B4D) else MaterialTheme.colorScheme.surfaceVariant)
                        .border(
                            1.dp,
                            if (isChunkActive) Color(0xFF2563EB) else MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(116.dp),
            ) {
                if (isRecording) {
                    Box(
                        modifier = Modifier
                            .size(112.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(Color(0x33EF4444)),
                    )
                }

                Button(
                    onClick = onToggleTalk,
                    enabled = enabled || isRecording,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = buttonColor,
                        contentColor = Color.White,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier.size(88.dp),
                ) {
                    if (isTranscribing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(30.dp),
                            strokeWidth = 3.dp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    } else {
                        Icon(
                            imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = if (isRecording) "Stop recording" else "Start recording",
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }
            }

            // Timer & audio level indicator (unlimited duration)
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = formatElapsed(elapsedSeconds),
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (isRecording) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                LinearProgressIndicator(
                    progress = { animatedLevel },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = if (isRecording) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }

            if (isRecording) {
                OutlinedButton(
                    onClick = onCancelRecording,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Cancel")
                }
            }
        }
    }
}

@Composable
private fun DictationSettingsCard(
    transcriptMode: TranscriptMode,
    onSelectTranscriptMode: (TranscriptMode) -> Unit,
    voiceNewlineEnabled: Boolean,
    onToggleVoiceNewline: (Boolean) -> Unit,
    newlineStyle: NewlineStyle,
    onSelectNewlineStyle: (NewlineStyle) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Dictation Settings",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            // Transcript Mode selector (Clean vs Verbatim)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Transcript Mode",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                SegmentedOptionRow(
                    leftLabel = "Clean",
                    rightLabel = "Verbatim",
                    isLeftSelected = transcriptMode == TranscriptMode.CLEAN,
                    onSelectLeft = { onSelectTranscriptMode(TranscriptMode.CLEAN) },
                    onSelectRight = { onSelectTranscriptMode(TranscriptMode.VERBATIM) },
                )
                Text(
                    text = if (transcriptMode == TranscriptMode.CLEAN) {
                        "Removes filler words and smooths phrasing."
                    } else {
                        "Transcribes every spoken word literally."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f))

            // Voice Newline toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                ) {
                    Text(
                        text = "Voice Newline",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Say \"new line\" or \"new paragraph\" to insert breaks",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = voiceNewlineEnabled,
                    onCheckedChange = onToggleVoiceNewline,
                )
            }

            // Newline Style selector (visible when Voice Newline is enabled)
            if (voiceNewlineEnabled) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Newline Style",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    SegmentedOptionRow(
                        leftLabel = "Double (¶)",
                        rightLabel = "Single (↵)",
                        isLeftSelected = newlineStyle == NewlineStyle.DOUBLE,
                        onSelectLeft = { onSelectNewlineStyle(NewlineStyle.DOUBLE) },
                        onSelectRight = { onSelectNewlineStyle(NewlineStyle.SINGLE) },
                    )
                    Text(
                        text = "\"New paragraph\" always inserts a double break.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SegmentedOptionRow(
    leftLabel: String,
    rightLabel: String,
    isLeftSelected: Boolean,
    onSelectLeft: () -> Unit,
    onSelectRight: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SegmentedOptionPill(
            label = leftLabel,
            selected = isLeftSelected,
            onClick = onSelectLeft,
            modifier = Modifier.weight(1f),
        )
        SegmentedOptionPill(
            label = rightLabel,
            selected = !isLeftSelected,
            onClick = onSelectRight,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SegmentedOptionPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        animationSpec = tween(durationMillis = 150),
        label = "segmentBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(durationMillis = 150),
        label = "segmentBorder",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(durationMillis = 150),
        label = "segmentText",
    )

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp, horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = textColor,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun TranscriptCard(
    transcript: String,
    transcriptMode: TranscriptMode,
    latencyMs: Long?,
    errorMessage: String?,
    isTranscribing: Boolean,
) {
    val modeLabel = if (transcriptMode == TranscriptMode.CLEAN) "clean" else "verbatim"

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Transcript",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (latencyMs != null) {
                    Text(
                        text = "$latencyMs ms",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF0E2A22))
                            .border(1.dp, Color(0xFF1F5C48), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(14.dp),
            ) {
                Text(
                    text = when {
                        isTranscribing -> "Running on-device inference..."
                        transcript.isNotBlank() -> transcript
                        else -> "Your $modeLabel transcript will appear here after tapping Stop."
                    },
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp),
                    color = if (transcript.isNotBlank() && !isTranscribing) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

private class MainChunkPipeline {
    val channel = Channel<FloatArray>(Channel.UNLIMITED)
    val enqueuedChunks = AtomicInteger(0)
    val inFlightChunks = AtomicInteger(0)
    val completedChunks = AtomicInteger(0)
    val transcriptParts = mutableListOf<String>()
    var totalLatencyMs: Long = 0L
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

private fun performCrispHaptic(view: View) {
    val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.KEYBOARD_TAP
    }
    view.performHapticFeedback(constant)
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

private fun hasRecordAudioPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
}
