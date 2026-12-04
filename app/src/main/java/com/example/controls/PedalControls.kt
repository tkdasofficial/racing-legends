package com.example.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowDown
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowUp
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.AeroCyanBright
import com.example.ui.theme.ReverseIndigo
import com.example.ui.theme.TelemetrySilver
import com.example.ui.theme.ThrottleEmerald
import com.example.ui.theme.ThrottleEmeraldDark
import com.example.ui.theme.TungstenWhite

/**
 * Bottom-right drive pedals:
 * - Large frosted-glass throttle paddle
 * - Compact distinct reverse paddle beside it
 * Both use independent multi-touch press-and-hold pointer handling.
 */
@Composable
fun PedalControls(
    accelWidth: Dp,
    accelHeight: Dp,
    reverseWidth: Dp,
    reverseHeight: Dp,
    onAccelerateChanged: (Boolean) -> Unit,
    onReverseChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var accelPressed by remember { mutableStateOf(false) }
    var reversePressed by remember { mutableStateOf(false) }
    val latestOnAccelerate by androidx.compose.runtime.rememberUpdatedState(onAccelerateChanged)
    val latestOnReverse by androidx.compose.runtime.rememberUpdatedState(onReverseChanged)

    val cdAccel = stringResource(R.string.cd_accelerate)
    val cdReverse = stringResource(R.string.cd_reverse)

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        // REVERSE glass paddle
        val revShape = RoundedCornerShape(16.dp)
        Box(
            modifier = Modifier
                .width(reverseWidth)
                .height(reverseHeight)
                .clip(revShape)
                .background(
                    brush = Brush.verticalGradient(
                        colors = if (reversePressed) {
                            listOf(ReverseIndigo.copy(alpha = 0.72f), Color(0xBB312E81))
                        } else {
                            listOf(Color(0x880D1624), Color(0x99070C14))
                        }
                    )
                )
                .border(
                    width = if (reversePressed) 1.8.dp else 1.dp,
                    color = if (reversePressed) ReverseIndigo else Color(0x4494A3B8),
                    shape = revShape
                )
                .testTag("reverse_button")
                .semantics { contentDescription = cdReverse }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        reversePressed = true
                        latestOnReverse(true)
                        try {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) {
                                    ch.consume()
                                    break
                                }
                                ch.consume()
                            }
                        } finally {
                            reversePressed = false
                            latestOnReverse(false)
                        }
                    }
                }
                .padding(8.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardDoubleArrowDown,
                    contentDescription = null,
                    tint = if (reversePressed) TungstenWhite else ReverseIndigo,
                    modifier = Modifier.size(24.dp)
                )
                Text(
                    text = stringResource(R.string.label_reverse),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (reversePressed) TungstenWhite else TelemetrySilver
                )
            }
        }

        // ACCELERATE glass paddle
        val accelShape = RoundedCornerShape(20.dp)
        Box(
            modifier = Modifier
                .width(accelWidth)
                .height(accelHeight)
                .clip(accelShape)
                .background(
                    brush = Brush.verticalGradient(
                        colors = if (accelPressed) {
                            listOf(ThrottleEmerald.copy(alpha = 0.76f), ThrottleEmeraldDark.copy(alpha = 0.92f))
                        } else {
                            listOf(Color(0x940D2234), Color(0xA407101C))
                        }
                    )
                )
                .border(
                    width = if (accelPressed) 2.dp else 1.2.dp,
                    color = if (accelPressed) ThrottleEmerald else AeroCyanBright.copy(alpha = 0.55f),
                    shape = accelShape
                )
                .testTag("accelerate_button")
                .semantics { contentDescription = cdAccel }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        accelPressed = true
                        latestOnAccelerate(true)
                        try {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) {
                                    ch.consume()
                                    break
                                }
                                ch.consume()
                            }
                        } finally {
                            accelPressed = false
                            latestOnAccelerate(false)
                        }
                    }
                }
                .padding(10.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardDoubleArrowUp,
                    contentDescription = null,
                    tint = if (accelPressed) TungstenWhite else ThrottleEmerald,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = stringResource(R.string.label_accelerate),
                    style = MaterialTheme.typography.labelMedium,
                    color = TungstenWhite
                )
            }
        }
    }
}
