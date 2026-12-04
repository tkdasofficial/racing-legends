package com.example.hud

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.controls.BrakeControls
import com.example.controls.PedalControls
import com.example.controls.SteeringWheelControl
import com.example.environment.AssetCreditEntry
import com.example.environment.AssetCredits
import com.example.minimap.RoadMinimap
import com.example.performance.GraphicsQuality
import com.example.performance.PerformanceTelemetry
import com.example.physics.AtomicDrivingInputState
import com.example.physics.DrivingInput
import com.example.rendering.RacingEngineHost
import com.example.ui.theme.AeroCyan
import com.example.ui.theme.AeroCyanBright
import com.example.ui.theme.CockpitAbyss
import com.example.ui.theme.TelemetryMuted
import com.example.ui.theme.TelemetrySilver
import com.example.ui.theme.TungstenWhite
import com.example.vehicle.VehicleState

@Composable
fun RacingViewportScreen(
    modifier: Modifier = Modifier,
    onRegisterTrimMemory: (((Int) -> Unit) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val engineHost = remember(context) {
        RacingEngineHost(context)
    }

    LaunchedEffect(engineHost) {
        engineHost.initializeScene()
    }

    DisposableEffect(lifecycleOwner, engineHost, onRegisterTrimMemory) {
        onRegisterTrimMemory?.invoke { level -> engineHost.onTrimMemory(level) }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> engineHost.start()
                Lifecycle.Event.ON_PAUSE -> engineHost.stop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            engineHost.start()
        }
        onDispose {
            onRegisterTrimMemory?.invoke {}
            lifecycleOwner.lifecycle.removeObserver(observer)
            engineHost.destroy()
        }
    }

    val vehicleState by engineHost.vehicleState.collectAsStateWithLifecycle()
    val performance by engineHost.performance.collectAsStateWithLifecycle()
    val isReady by engineHost.isReady.collectAsStateWithLifecycle()
    val loadingProgress by engineHost.loadingProgress.collectAsStateWithLifecycle()
    val loadingStatus by engineHost.loadingStatus.collectAsStateWithLifecycle()
    val isPaused by engineHost.isPaused.collectAsStateWithLifecycle()
    val audioVolume by engineHost.audioVolume.collectAsStateWithLifecycle()
    val isMuted by engineHost.isMuted.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { engineHost.surfaceView },
            modifier = Modifier
                .fillMaxSize()
                .testTag("filament_surface_view")
        )

        RacingHudOverlay(
            vehicleState = vehicleState,
            performance = performance,
            isSceneReady = isReady,
            onDrivingInputChanged = { engineHost.updateInput(it) },
            onQualitySelected = { engineHost.setQuality(it) },
            onResetGrid = { engineHost.resetVehicleToGrid() },
            loadingProgress = loadingProgress,
            loadingStatus = loadingStatus,
            onCycleFpsMode = { engineHost.cycleFpsMode() },
            isPaused = isPaused,
            audioVolume = audioVolume,
            isMuted = isMuted,
            onTogglePause = { engineHost.setPaused(it) },
            onAudioVolumeChanged = { engineHost.setAudioVolume(it) },
            onToggleMute = { engineHost.setMuted(!isMuted) }
        )
    }
}

/**
 * Minimal frosted-glass Jetpack Compose HUD & Multi-Touch Controls overlay.
 * Uses [AtomicDrivingInputState] so simultaneous wheel, throttle, reverse, and brake
 * multi-touch events merge atomically without stale-closure overwrite or root HUD recomposition.
 */
@Composable
fun RacingHudOverlay(
    vehicleState: VehicleState,
    performance: PerformanceTelemetry,
    isSceneReady: Boolean,
    onDrivingInputChanged: (DrivingInput) -> Unit,
    onQualitySelected: (GraphicsQuality) -> Unit,
    onResetGrid: () -> Unit,
    modifier: Modifier = Modifier,
    loadingProgress: Float = if (isSceneReady) 1f else 0f,
    loadingStatus: String = "",
    onCycleFpsMode: (() -> Unit)? = null,
    isPaused: Boolean = false,
    audioVolume: Float = 0.85f,
    isMuted: Boolean = false,
    onTogglePause: (Boolean) -> Unit = {},
    onAudioVolumeChanged: (Float) -> Unit = {},
    onToggleMute: () -> Unit = {}
) {
    val inputAggregator = remember { AtomicDrivingInputState() }
    var showCreditsDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = showCreditsDialog || isPaused) {
        if (showCreditsDialog) {
            showCreditsDialog = false
        } else if (isPaused) {
            onTogglePause(false)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        val isExpanded = maxWidth >= 840.dp
        val isCompact = maxWidth < 740.dp

        val wheelSize = when {
            isExpanded -> 170.dp
            isCompact -> 132.dp
            else -> 148.dp
        }
        val minimapSize = when {
            isExpanded -> 134.dp
            isCompact -> 102.dp
            else -> 114.dp
        }
        val accelW = if (isExpanded) 94.dp else 80.dp
        val accelH = if (isExpanded) 116.dp else 100.dp
        val revW = if (isExpanded) 72.dp else 62.dp
        val revH = if (isExpanded) 84.dp else 72.dp
        val centerGap = if (isExpanded) 44.dp else 16.dp

        // Top-Left: Independent Front Brake & Rear Brake glass pills
        BrakeControls(
            onFrontBrakeChanged = { active ->
                onDrivingInputChanged(inputAggregator.setFrontBrake(active))
            },
            onRearBrakeChanged = { active ->
                onDrivingInputChanged(inputAggregator.setRearBrake(active))
            },
            modifier = Modifier.align(Alignment.TopStart)
        )

        // Top-Right: Live FPS pill, 4-tier Graphics Quality, Quick Grid Reset, and Pause button
        TopRightTelemetryBar(
            performance = performance,
            compact = isCompact,
            onQualitySelected = onQualitySelected,
            onCycleFpsMode = onCycleFpsMode,
            onResetGrid = {
                onDrivingInputChanged(inputAggregator.resetAll())
                onResetGrid()
            },
            onPauseClicked = {
                onDrivingInputChanged(inputAggregator.resetAll())
                onTogglePause(true)
            },
            modifier = Modifier.align(Alignment.TopEnd)
        )

        // Bottom-Left: Semi-Transparent Glass Virtual Steering Wheel
        SteeringWheelControl(
            wheelSize = wheelSize,
            onSteeringChanged = { steer ->
                onDrivingInputChanged(inputAggregator.setSteering(steer))
            },
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 4.dp)
        )

        // Center-Left (Minimap) & Center-Right (Speedometer & Gear)
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(centerGap),
            verticalAlignment = Alignment.Bottom
        ) {
            RoadMinimap(
                playerPosition = vehicleState.position,
                playerYawRadians = vehicleState.yawRadians,
                trackDistance = vehicleState.trackDistance,
                minimapSize = minimapSize
            )

            SpeedometerHud(
                vehicleState = vehicleState
            )
        }

        // Bottom-Right: Separate Accelerate and Reverse Touch Pedals
        PedalControls(
            accelWidth = accelW,
            accelHeight = accelH,
            reverseWidth = revW,
            reverseHeight = revH,
            onAccelerateChanged = { active ->
                onDrivingInputChanged(inputAggregator.setAccelerate(active))
            },
            onReverseChanged = { active ->
                onDrivingInputChanged(inputAggregator.setReverse(active))
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 4.dp)
        )

        // Non-blocking staged loading overlay (consumes premature touches cleanly)
        AnimatedVisibility(
            visible = !isSceneReady,
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(CockpitAbyss.copy(alpha = 0.92f))
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        color = AeroCyan,
                        modifier = Modifier.size(36.dp),
                        strokeWidth = 3.dp
                    )
                    Text(
                        text = if (loadingStatus.isNotBlank()) loadingStatus else stringResource(R.string.loading_circuit),
                        style = MaterialTheme.typography.titleMedium,
                        color = TungstenWhite
                    )
                    LinearProgressIndicator(
                        progress = { loadingProgress.coerceIn(0f, 1f) },
                        color = AeroCyanBright,
                        trackColor = Color(0x3394A3B8),
                        modifier = Modifier
                            .width(220.dp)
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                }
            }
        }

        // Pause Menu Dialog (accessible via Pause button; contains Graphics, Audio & Credits)
        if (isPaused && !showCreditsDialog) {
            PauseMenuDialog(
                currentQuality = performance.quality,
                audioVolume = audioVolume,
                isMuted = isMuted,
                onResume = { onTogglePause(false) },
                onRestartGrid = {
                    onTogglePause(false)
                    onDrivingInputChanged(inputAggregator.resetAll())
                    onResetGrid()
                },
                onQualitySelected = onQualitySelected,
                onAudioVolumeChanged = onAudioVolumeChanged,
                onToggleMute = onToggleMute,
                onOpenCredits = { showCreditsDialog = true }
            )
        }

        if (showCreditsDialog) {
            CreditsLicensesDialog(onDismiss = { showCreditsDialog = false })
        }
    }
}

@Composable
private fun TopRightTelemetryBar(
    performance: PerformanceTelemetry,
    compact: Boolean,
    onQualitySelected: (GraphicsQuality) -> Unit,
    onCycleFpsMode: (() -> Unit)?,
    onResetGrid: () -> Unit,
    onPauseClicked: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Live FPS & Target Frame Rate Mode Pill (tappable to cycle AUTO / 60 / 30 FPS)
        val fpsPillText = if (compact) {
            "${performance.fps}"
        } else {
            "${performance.fps} FPS · ${performance.fpsMode.label}"
        }
        Box(
            modifier = Modifier
                .heightIn(min = 42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.verticalGradient(listOf(Color(0x880D1624), Color(0x99070C14)))
                )
                .border(1.dp, Color(0x4438BDF8), RoundedCornerShape(12.dp))
                .then(
                    if (onCycleFpsMode != null) {
                        Modifier.clickable(onClick = onCycleFpsMode)
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = 8.dp)
                .testTag("fps_pill"),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = fpsPillText,
                style = MaterialTheme.typography.labelSmall,
                color = AeroCyanBright,
                maxLines = 1,
                softWrap = false
            )
        }

        // Scalable Graphics Presets (ULTRA / HIGH / MED / LOW)
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.verticalGradient(listOf(Color(0x880D1624), Color(0x99070C14)))
                )
                .border(1.dp, Color(0x4494A3B8), RoundedCornerShape(12.dp))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            GraphicsQuality.entries.forEach { q ->
                val selected = q == performance.quality
                Box(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) AeroCyan.copy(alpha = 0.28f) else Color.Transparent)
                        .clickable { onQualitySelected(q) }
                        .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = 7.dp)
                        .testTag("quality_${q.name.lowercase()}"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = q.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) TungstenWhite else TelemetryMuted,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Reset Vehicle to Starting Grid Button (>= 48dp touch target)
        IconButton(
            onClick = onResetGrid,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x880D1624))
                .border(1.dp, Color(0x4494A3B8), RoundedCornerShape(12.dp))
                .testTag("reset_grid_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.cd_reset_grid),
                tint = TelemetrySilver
            )
        }

        // Pause Menu Button (>= 48dp touch target)
        IconButton(
            onClick = onPauseClicked,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x880D1624))
                .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(12.dp))
                .testTag("pause_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Pause,
                contentDescription = stringResource(R.string.cd_pause),
                tint = TungstenWhite
            )
        }
    }
}

@Composable
internal fun PauseMenuDialog(
    currentQuality: GraphicsQuality,
    audioVolume: Float,
    isMuted: Boolean,
    onResume: () -> Unit,
    onRestartGrid: () -> Unit,
    onQualitySelected: (GraphicsQuality) -> Unit,
    onAudioVolumeChanged: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onOpenCredits: () -> Unit
) {
    Dialog(
        onDismissRequest = onResume,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth(0.84f)
                .clip(RoundedCornerShape(20.dp))
                .background(
                    Brush.verticalGradient(listOf(Color(0xEB0E1726), Color(0xF5070C14)))
                )
                .border(1.2.dp, Color(0x6638BDF8), RoundedCornerShape(20.dp))
                .padding(20.dp)
                .testTag("pause_dialog"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.pause_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = TungstenWhite
                    )
                    Text(
                        text = stringResource(R.string.pause_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = AeroCyanBright
                    )
                }

                IconButton(
                    onClick = onResume,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x3394A3B8))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.resume_race),
                        tint = TungstenWhite
                    )
                }
            }

            HorizontalDivider(color = Color(0x2894A3B8))

            // Graphics Quality Selector inside Pause Menu
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.graphics_quality),
                    style = MaterialTheme.typography.labelSmall,
                    color = TelemetryMuted
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x66121D2E))
                        .border(1.dp, Color(0x3394A3B8), RoundedCornerShape(12.dp))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    GraphicsQuality.entries.forEach { q ->
                        val selected = q == currentQuality
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (selected) AeroCyan.copy(alpha = 0.30f) else Color.Transparent)
                                .clickable { onQualitySelected(q) }
                                .testTag("pause_quality_${q.name.lowercase()}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = q.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) TungstenWhite else TelemetryMuted
                            )
                        }
                    }
                }
            }

            // Engine Audio Controls (Mute Toggle + Master Volume Slider)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.audio_settings),
                    style = MaterialTheme.typography.labelSmall,
                    color = TelemetryMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IconButton(
                        onClick = onToggleMute,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x55121D2E))
                            .testTag("mute_audio_button")
                    ) {
                        Icon(
                            imageVector = if (isMuted || audioVolume <= 0.01f) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = stringResource(R.string.cd_mute_audio),
                            tint = if (isMuted) TelemetryMuted else AeroCyanBright
                        )
                    }

                    Slider(
                        value = if (isMuted) 0f else audioVolume,
                        onValueChange = { vol ->
                            if (isMuted && vol > 0.01f) {
                                onToggleMute()
                            }
                            onAudioVolumeChanged(vol)
                        },
                        valueRange = 0f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = AeroCyanBright,
                            activeTrackColor = AeroCyan,
                            inactiveTrackColor = Color(0x3394A3B8)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("audio_volume_slider")
                    )
                }
            }

            // Credits & Licenses trigger inside Pause Menu
            OutlinedButton(
                onClick = onOpenCredits,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("pause_credits_button"),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Color(0x44162235),
                    contentColor = TelemetrySilver
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = AeroCyanBright
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.open_credits),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            // Primary Pause Actions: Restart & Resume
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onRestartGrid,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("pause_restart_button"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = TungstenWhite
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.restart_grid),
                        style = MaterialTheme.typography.labelLarge
                    )
                }

                Button(
                    onClick = onResume,
                    modifier = Modifier
                        .weight(1.25f)
                        .heightIn(min = 48.dp)
                        .testTag("resume_button"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AeroCyan,
                        contentColor = CockpitAbyss
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.resume_race),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}

@Composable
internal fun CreditsLicensesDialog(
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(0.86f)
                .heightIn(max = 460.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xF50B121E))
                .border(1.dp, Color(0x6638BDF8), RoundedCornerShape(18.dp))
                .padding(18.dp)
                .testTag("credits_dialog")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.credits_licenses_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = TungstenWhite
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.credits_licenses_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = AeroCyanBright
                    )
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x3394A3B8))
                        .testTag("close_credits_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.close_credits),
                        tint = TungstenWhite
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = Color(0x3394A3B8))
            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x66162235))
                            .border(1.dp, Color(0x3338BDF8), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = AssetCredits.CCBY_4_0_SUMMARY,
                            style = MaterialTheme.typography.bodySmall,
                            color = TelemetrySilver
                        )
                        HorizontalDivider(color = Color(0x3394A3B8))
                        Text(
                            text = AssetCredits.CC0_SUMMARY,
                            style = MaterialTheme.typography.bodySmall,
                            color = TelemetrySilver
                        )
                    }
                }

                items(AssetCredits.entries, key = { it.id }) { entry ->
                    CreditEntryCard(entry)
                }
            }
        }
    }
}

@Composable
private fun CreditEntryCard(entry: AssetCreditEntry) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x55121D2E))
            .border(1.dp, Color(0x2894A3B8), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = entry.title,
                style = MaterialTheme.typography.labelLarge,
                color = TungstenWhite
            )
            Text(
                text = entry.licenseName,
                style = MaterialTheme.typography.labelSmall,
                color = AeroCyanBright
            )
        }
        Text(
            text = "${entry.category} • Creator: ${entry.creator}",
            style = MaterialTheme.typography.bodySmall,
            color = TelemetrySilver
        )
        Text(
            text = "Source: ${entry.sourceUrl}",
            style = MaterialTheme.typography.bodySmall,
            color = TelemetryMuted
        )
        Text(
            text = "Modifications: ${entry.modifications}",
            style = MaterialTheme.typography.bodySmall,
            color = TelemetryMuted
        )
    }
}
