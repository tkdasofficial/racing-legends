package com.example.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.MotionPhotosPause
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.ApexRed
import com.example.ui.theme.ApexRedDark
import com.example.ui.theme.BrakeAmber
import com.example.ui.theme.BrakeAmberDark
import com.example.ui.theme.TelemetrySilver
import com.example.ui.theme.TungstenWhite

/**
 * Top-left independent Front Brake and Rear Brake buttons placed side by side.
 * Each has its own multi-touch press-and-hold pointer gesture stream.
 */
@Composable
fun BrakeControls(
    onFrontBrakeChanged: (Boolean) -> Unit,
    onRearBrakeChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IndependentBrakeButton(
            label = stringResource(R.string.label_front_brake),
            contentDesc = stringResource(R.string.cd_front_brake),
            testTagName = "front_brake_button",
            icon = Icons.Rounded.MotionPhotosPause,
            activeAccent = ApexRed,
            activeDark = ApexRedDark,
            onPressedChanged = onFrontBrakeChanged
        )

        IndependentBrakeButton(
            label = stringResource(R.string.label_rear_brake),
            contentDesc = stringResource(R.string.cd_rear_brake),
            testTagName = "rear_brake_button",
            icon = Icons.Rounded.Album,
            activeAccent = BrakeAmber,
            activeDark = BrakeAmberDark,
            onPressedChanged = onRearBrakeChanged
        )
    }
}

@Composable
private fun IndependentBrakeButton(
    label: String,
    contentDesc: String,
    testTagName: String,
    icon: ImageVector,
    activeAccent: Color,
    activeDark: Color,
    onPressedChanged: (Boolean) -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Box(
        modifier = Modifier
            .widthIn(min = 104.dp)
            .heightIn(min = 50.dp)
            .clip(shape)
            .background(
                brush = Brush.verticalGradient(
                    colors = if (pressed) {
                        listOf(activeAccent.copy(alpha = 0.80f), activeDark.copy(alpha = 0.92f))
                    } else {
                        listOf(Color(0xAA0F172A), Color(0xBB090E1A))
                    }
                )
            )
            .border(
                width = if (pressed) 2.dp else 1.2.dp,
                color = if (pressed) activeAccent else activeAccent.copy(alpha = 0.55f),
                shape = shape
            )
            .testTag(testTagName)
            .semantics { contentDescription = contentDesc }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    onPressedChanged(true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) {
                            ch.consume()
                            break
                        }
                        ch.consume()
                    }
                    pressed = false
                    onPressedChanged(false)
                }
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (pressed) TungstenWhite else activeAccent,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (pressed) TungstenWhite else TelemetrySilver
            )
        }
    }
}
