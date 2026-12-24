package com.coherevoiceime

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.coherevoiceime.asr.CohereRecognizerManager
import com.coherevoiceime.asr.ModelAvailability
import com.coherevoiceime.audio.AudioRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val audioRecorder = remember { AudioRecorder() }
    val isRecording by audioRecorder.isRecording.collectAsState()
    val elapsedSeconds by audioRecorder.elapsedSeconds.collectAsState()
    val amplitude by audioRecorder.amplitude.collectAsState()

    var hasMicPermission by remember { mutableStateOf(hasRecordAudioPermission(context)) }
    var permissionRequestedOnce by remember { mutableStateOf(false) }

    var modelAvailability by remember {
        mutableStateOf(CohereRecognizerManager.checkModelAvailability(context))
    }
    var isModelLoaded by remember { mutableStateOf(CohereRecognizerManager.isLoaded()) }
    var isModelLoading by remember { mutableStateOf(false) }
    var modelLoadError by remember { mutableStateOf<String?>(null) }

    var isTranscribing by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf("") }
    var latencyMs by remember { mutableStateOf<Long?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Guard against concurrent stop tap + 34s max-duration auto-stop firing together.
    val transcriptionInFlight = remember { AtomicBoolean(false) }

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

    fun runTranscription(samples: FloatArray) {
        if (!transcriptionInFlight.compareAndSet(false, true)) return
        if (samples.isEmpty()) {
            transcriptionInFlight.set(false)
            errorMessage = "No audio captured. Hold or speak for a moment before stopping."
            return
        }
        isTranscribing = true
        errorMessage = null
        scope.launch {
            try {
                val result = CohereRecognizerManager.transcribe(context.applicationContext, samples)
                isModelLoaded = CohereRecognizerManager.isLoaded()
                result.fold(
                    onSuccess = { output ->
                        transcript = output.text
                        latencyMs = output.latencyMs
                        errorMessage = if (output.text.isBlank()) {
                            "No speech detected."
                        } else {
                            null
                        }
                    },
                    onFailure = { throwable ->
                        errorMessage = throwable.message ?: "Transcription failed."
                    },
                )
            } finally {
                isTranscribing = false
                transcriptionInFlight.set(false)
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

    // Sync permission state on resume and ensure mic is released if the screen stops.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    hasMicPermission = hasRecordAudioPermission(context)
                }
                Lifecycle.Event.ON_STOP -> {
                    if (audioRecorder.isRecording.value) {
                        audioRecorder.cancelRecording()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            audioRecorder.cancelRecording()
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
            )

            // Tap-to-Talk Test Card
            TapToTalkCard(
                enabled = hasMicPermission && modelAvailability.isReady && !isTranscribing,
                isRecording = isRecording,
                isTranscribing = isTranscribing,
                elapsedSeconds = elapsedSeconds,
                amplitude = amplitude,
                onToggleTalk = {
                    if (isRecording) {
                        val samples = audioRecorder.stopRecording()
                        runTranscription(samples)
                    } else if (
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        hasMicPermission = false
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        errorMessage = null
                        val started = audioRecorder.startRecording { maxSamples ->
                            scope.launch(Dispatchers.Main) {
                                runTranscription(maxSamples)
                            }
                        }
                        if (!started) {
                            errorMessage = "Could not start microphone recording."
                        }
                    }
                },
                onCancelRecording = {
                    audioRecorder.cancelRecording()
                    errorMessage = null
                },
            )

            // Transcript & Latency Card
            TranscriptCard(
                transcript = transcript,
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
                    isTranscribing -> "Transcribing..."
                    isRecording -> "Listening — Tap to Stop & Transcribe"
                    else -> "Tap to Talk"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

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

            // Timer & audio level indicator
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val formattedElapsed = String.format(
                    Locale.US,
                    "%.1fs / %ds",
                    elapsedSeconds,
                    AudioRecorder.MAX_DURATION_SECONDS,
                )
                Text(
                    text = formattedElapsed,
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
private fun TranscriptCard(
    transcript: String,
    latencyMs: Long?,
    errorMessage: String?,
    isTranscribing: Boolean,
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
                        else -> "Your clean transcript will appear here after tapping Stop."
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

private fun hasRecordAudioPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
}
