package com.example.hud

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AeroCyan
import com.example.ui.theme.AeroCyanBright
import com.example.ui.theme.ApexRed
import com.example.ui.theme.BrakeAmber
import com.example.ui.theme.OrbitronFontFamily
import com.example.ui.theme.ReverseIndigo
import com.example.ui.theme.TelemetryMuted
import com.example.ui.theme.TelemetrySilver
import com.example.ui.theme.ThrottleEmerald
import com.example.ui.theme.TungstenWhite
import com.example.vehicle.GearState
import com.example.vehicle.VehicleState
import kotlin.math.roundToInt

/**
 * Motorsport-inspired digital speedometer and automatic gear indicator
 * driven directly by real vehicle movement data.
 */
@Composable
fun SpeedometerHud(
    vehicleState: VehicleState,
    modifier: Modifier = Modifier
) {
    val speedInt = vehicleState.speedKmh.roundToInt().coerceIn(0, 999)
    val gearLabel = vehicleState.gear.displayLabel
    val isReverse = vehicleState.gear == GearState.Reverse
    val gearColor = when {
        isReverse -> ReverseIndigo
        vehicleState.gear == GearState.Neutral -> TelemetrySilver
        else -> AeroCyanBright
    }

    val shape = RoundedCornerShape(18.dp)

    Column(
        modifier = modifier
            .width(190.dp)
            .clip(shape)
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0x990D1624), Color(0xB8070C14))
                )
            )
            .border(1.2.dp, Color(0x5538BDF8), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag("speedometer_hud"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Segmented RPM / Engine Load Telemetry Bar
        RpmLedStrip(
            rpmNormalized = vehicleState.engineRpmNormalized,
            isReverse = isReverse
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            // Large Digital KM/H Speed Readout
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = speedInt.toString().padStart(2, '0'),
                    fontFamily = OrbitronFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 32.sp,
                    lineHeight = 36.sp,
                    maxLines = 1,
                    softWrap = false,
                    color = TungstenWhite,
                    modifier = Modifier.testTag("speedometer_value")
                )
                Text(
                    text = stringResource(R.string.unit_kmh),
                    style = MaterialTheme.typography.labelSmall,
                    color = TelemetryMuted
                )
            }

            // Automatic Gear Indicator Badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isReverse) ReverseIndigo.copy(alpha = 0.22f)
                        else AeroCyan.copy(alpha = 0.14f)
                    )
                    .border(
                        width = 1.2.dp,
                        color = gearColor.copy(alpha = 0.8f),
                        shape = RoundedCornerShape(10.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = gearLabel,
                    fontFamily = OrbitronFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 22.sp,
                    maxLines = 1,
                    softWrap = false,
                    color = gearColor,
                    modifier = Modifier.testTag("gear_indicator")
                )
            }
        }

        // Live Brake Bias Indicator Micro-Bar (Front vs Rear)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val fActive = vehicleState.frontBrakeInput > 0.1f
            val rActive = vehicleState.rearBrakeInput > 0.1f
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (fActive) ApexRed else Color(0x28FFFFFF))
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (rActive) BrakeAmber else Color(0x28FFFFFF))
            )
        }
    }
}

@Composable
private fun RpmLedStrip(
    rpmNormalized: Float,
    isReverse: Boolean
) {
    val segments = 12
    val litCount = (rpmNormalized.coerceIn(0f, 1f) * segments).roundToInt()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        for (i in 0 until segments) {
            val active = i < litCount
            val segColor = when {
                !active -> Color(0x24FFFFFF)
                isReverse -> ReverseIndigo
                i >= 9 -> ApexRed
                i >= 6 -> BrakeAmber
                else -> ThrottleEmerald
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(segColor)
            )
        }
    }
}
