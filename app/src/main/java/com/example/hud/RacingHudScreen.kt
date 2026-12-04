package com.example.hud

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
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
fun RacingViewportScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val engineHost = remember(context) {
        RacingEngineHost(context)
    }

    LaunchedEffect(engineHost) {
        engineHost.initializeScene()
    }

    DisposableEffect(lifecycleOwner, engineHost) {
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
            lifecycleOwner.lifecycle.removeObserver(observer)
            engineHost.destroy()
        }
    }

    val vehicleState by engineHost.vehicleState.collectAsStateWithLifecycle()
    val performance by engineHost.performance.collectAsStateWithLifecycle()
    val isReady by engineHost.isReady.collectAsStateWithLifecycle()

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
            onResetGrid = { engineHost.resetVehicleToGrid() }
        )
    }
}

/**
 * Pure Jetpack Compose HUD & Multi-Touch Controls overlay.
 * Decoupled from the native Filament SurfaceView for clean modularity and JVM UI testing.
 */
@Composable
fun RacingHudOverlay(
    vehicleState: VehicleState,
    performance: PerformanceTelemetry,
    isSceneReady: Boolean,
    onDrivingInputChanged: (DrivingInput) -> Unit,
    onQualitySelected: (GraphicsQuality) -> Unit,
    onResetGrid: () -> Unit,
    modifier: Modifier = Modifier
) {
    var inputState by remember { mutableStateOf(DrivingInput()) }

    fun updateInput(transform: (DrivingInput) -> DrivingInput) {
        val next = transform(inputState)
        inputState = next
        onDrivingInputChanged(next)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        val isExpanded = maxWidth >= 840.dp
        val isCompact = maxWidth < 680.dp

        val wheelSize = when {
            isExpanded -> 172.dp
            isCompact -> 132.dp
            else -> 148.dp
        }
        val minimapSize = when {
            isExpanded -> 136.dp
            isCompact -> 104.dp
            else -> 114.dp
        }
        val accelW = if (isExpanded) 96.dp else 82.dp
        val accelH = if (isExpanded) 118.dp else 102.dp
        val revW = if (isExpanded) 74.dp else 64.dp
        val revH = if (isExpanded) 86.dp else 74.dp
        val centerGap = if (isExpanded) 48.dp else 18.dp

        // Top-Left: Independent Front Brake & Rear Brake
        BrakeControls(
            onFrontBrakeChanged = { active -> updateInput { it.copy(frontBrake = active) } },
            onRearBrakeChanged = { active -> updateInput { it.copy(rearBrake = active) } },
            modifier = Modifier.align(Alignment.TopStart)
        )

        // Top-Right: Graphics Quality Preset (High/Med/Low), Frame Pacing & Grid Reset
        TopRightTelemetryBar(
            performance = performance,
            onQualitySelected = onQualitySelected,
            onResetGrid = onResetGrid,
            modifier = Modifier.align(Alignment.TopEnd)
        )

        // Bottom-Left: Semi-Transparent Glass Virtual Steering Wheel
        SteeringWheelControl(
            wheelSize = wheelSize,
            onSteeringChanged = { steer -> updateInput { it.copy(steering = steer) } },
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
            onAccelerateChanged = { active -> updateInput { it.copy(accelerate = active) } },
            onReverseChanged = { active -> updateInput { it.copy(reverse = active) } },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 4.dp)
        )

        // Minimal circuit readiness overlay until Filament world builds
        AnimatedVisibility(
            visible = !isSceneReady,
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(CockpitAbyss.copy(alpha = 0.92f)),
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
                        text = stringResource(R.string.loading_circuit),
                        style = MaterialTheme.typography.titleMedium,
                        color = TungstenWhite
                    )
                }
            }
        }
    }
}

@Composable
private fun TopRightTelemetryBar(
    performance: PerformanceTelemetry,
    onQualitySelected: (GraphicsQuality) -> Unit,
    onResetGrid: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Live FPS & Frame Time Pill
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x990D1624))
                .border(1.dp, Color(0x4438BDF8), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("fps_pill")
        ) {
            Text(
                text = "${performance.fps} FPS",
                style = MaterialTheme.typography.labelSmall,
                color = AeroCyanBright
            )
        }

        // Scalable Graphics Presets (HIGH / MED / LOW) for Snapdragon 680 tuning
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x990D1624))
                .border(1.dp, Color(0x4494A3B8), RoundedCornerShape(12.dp))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            GraphicsQuality.entries.forEach { q ->
                val selected = q == performance.quality
                Box(
                    modifier = Modifier
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) AeroCyan.copy(alpha = 0.28f) else Color.Transparent)
                        .clickable { onQualitySelected(q) }
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .testTag("quality_${q.name.lowercase()}"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = q.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) TungstenWhite else TelemetryMuted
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
                .background(Color(0x990D1624))
                .border(1.dp, Color(0x4494A3B8), RoundedCornerShape(12.dp))
                .testTag("reset_grid_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.cd_reset_grid),
                tint = TelemetrySilver
            )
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
