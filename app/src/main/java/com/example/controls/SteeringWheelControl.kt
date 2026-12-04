package com.example.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.AeroCyan
import com.example.ui.theme.AeroCyanBright
import com.example.ui.theme.TungstenWhite
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Semi-transparent blue/white glass-style virtual steering wheel.
 * Supports smooth touch-and-drag steering (hybrid horizontal + angular feel)
 * and naturally centers itself with a damped spring when released.
 */
@Composable
fun SteeringWheelControl(
    wheelSize: Dp,
    onSteeringChanged: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var targetSteering by remember { mutableFloatStateOf(0f) }
    var isEngaged by remember { mutableStateOf(false) }

    val animatedSteering by animateFloatAsState(
        targetValue = targetSteering,
        animationSpec = if (isEngaged) {
            spring(dampingRatio = 1f, stiffness = 2400f)
        } else {
            spring(dampingRatio = 0.72f, stiffness = 360f)
        },
        label = "steeringReturn"
    )

    val latestOnSteeringChanged by androidx.compose.runtime.rememberUpdatedState(onSteeringChanged)
    val cdText = stringResource(R.string.cd_steering_wheel)

    Box(
        modifier = modifier
            .size(wheelSize)
            .testTag("steering_wheel_control")
            .semantics { contentDescription = cdText }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val radiusPx = size.width * 0.5f
                    val center = Offset(radiusPx, size.height * 0.5f)
                    val maxDragPx = (size.width * 0.44f).coerceAtLeast(48f)

                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    isEngaged = true
                    try {
                        val startPos = down.position
                        val initialOffset = ((startPos.x - center.x) / (maxDragPx * 1.35f)).coerceIn(-0.45f, 0.45f)
                        val baseAngle = atan2(startPos.y - center.y, startPos.x - center.x)
                        var accumSteer = initialOffset
                        targetSteering = accumSteer
                        latestOnSteeringChanged(accumSteer)

                        var prevPos = startPos
                        var prevAngle = baseAngle

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()

                            val curPos = change.position
                            val dx = (curPos.x - prevPos.x) / maxDragPx

                            val distFromCenter = (curPos - center).getDistance()
                            val curAngle = atan2(curPos.y - center.y, curPos.x - center.x)
                            var dAngle = curAngle - prevAngle
                            while (dAngle > Math.PI) dAngle -= (2.0 * Math.PI).toFloat()
                            while (dAngle < -Math.PI) dAngle += (2.0 * Math.PI).toFloat()

                            val angularDelta = if (distFromCenter > radiusPx * 0.28f) {
                                (dAngle / 1.45f)
                            } else 0f

                            accumSteer = (accumSteer + dx * 0.85f + angularDelta * 0.35f).coerceIn(-1f, 1f)
                            targetSteering = accumSteer
                            latestOnSteeringChanged(accumSteer)

                            prevPos = curPos
                            prevAngle = curAngle
                        }
                    } finally {
                        isEngaged = false
                        targetSteering = 0f
                        latestOnSteeringChanged(0f)
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.5f
            val outerR = (minOf(w, h) * 0.5f) - 6.dp.toPx()
            val rimStroke = 14.dp.toPx()
            val activeAlpha = if (isEngaged) 0.92f else 0.72f

            // Subtle outer frosted glass halo
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        AeroCyan.copy(alpha = if (isEngaged) 0.16f else 0.06f),
                        Color(0x10FFFFFF),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = outerR + 8.dp.toPx()
                ),
                radius = outerR + 8.dp.toPx(),
                center = Offset(cx, cy)
            )

            // Fixed calibration tick arc at top
            drawArc(
                color = TungstenWhite.copy(alpha = 0.25f),
                startAngle = -140f,
                sweepAngle = 100f,
                useCenter = false,
                topLeft = Offset(cx - outerR - 4.dp.toPx(), cy - outerR - 4.dp.toPx()),
                size = Size((outerR + 4.dp.toPx()) * 2f, (outerR + 4.dp.toPx()) * 2f),
                style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
            )

            // Center-top zero reference tick
            drawLine(
                color = AeroCyanBright.copy(alpha = 0.85f),
                start = Offset(cx, cy - outerR - 7.dp.toPx()),
                end = Offset(cx, cy - outerR - 2.dp.toPx()),
                strokeWidth = 2.5.dp.toPx(),
                cap = StrokeCap.Round
            )

            // Rotating glass steering wheel assembly (+/- 115 degrees max visual lock)
            val visualAngleDeg = animatedSteering * 115f
            rotate(degrees = visualAngleDeg, pivot = Offset(cx, cy)) {
                // Translucent blue/white glass rim body
                drawCircle(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            Color(0xB8E0F2FE),
                            Color(0x9938BDF8),
                            Color(0x88E2E8F0),
                            Color(0xAA0284C7),
                            Color(0xB8E0F2FE)
                        ),
                        center = Offset(cx, cy)
                    ),
                    radius = outerR - rimStroke * 0.5f,
                    center = Offset(cx, cy),
                    style = Stroke(width = rimStroke),
                    alpha = activeAlpha
                )

                // Inner white glass highlight ring
                drawCircle(
                    color = TungstenWhite.copy(alpha = if (isEngaged) 0.65f else 0.42f),
                    radius = outerR - rimStroke + 1.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5.dp.toPx())
                )
                drawCircle(
                    color = AeroCyanBright.copy(alpha = if (isEngaged) 0.72f else 0.40f),
                    radius = outerR,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5.dp.toPx())
                )

                // Motorsport 12-o'clock cyan-white center stripe on rim
                drawArc(
                    color = if (abs(animatedSteering) < 0.05f) TungstenWhite else AeroCyanBright,
                    startAngle = -97f,
                    sweepAngle = 14f,
                    useCenter = false,
                    topLeft = Offset(
                        cx - (outerR - rimStroke * 0.5f),
                        cy - (outerR - rimStroke * 0.5f)
                    ),
                    size = Size(
                        (outerR - rimStroke * 0.5f) * 2f,
                        (outerR - rimStroke * 0.5f) * 2f
                    ),
                    style = Stroke(width = rimStroke + 1.dp.toPx(), cap = StrokeCap.Butt)
                )

                // 3 ergonomic glass spokes (9 o'clock, 3 o'clock, 6 o'clock)
                val innerRimR = outerR - rimStroke * 0.9f
                val hubR = outerR * 0.28f
                val spokeColor = Color(0x88CBEAFE)
                val spokeWidth = 10.dp.toPx()

                // Left spoke
                drawLine(
                    color = spokeColor,
                    start = Offset(cx - hubR * 0.85f, cy),
                    end = Offset(cx - innerRimR, cy + 4.dp.toPx()),
                    strokeWidth = spokeWidth,
                    cap = StrokeCap.Round
                )
                // Right spoke
                drawLine(
                    color = spokeColor,
                    start = Offset(cx + hubR * 0.85f, cy),
                    end = Offset(cx + innerRimR, cy + 4.dp.toPx()),
                    strokeWidth = spokeWidth,
                    cap = StrokeCap.Round
                )
                // Bottom spoke
                drawLine(
                    color = spokeColor,
                    start = Offset(cx, cy + hubR * 0.85f),
                    end = Offset(cx, cy + innerRimR),
                    strokeWidth = spokeWidth * 1.1f,
                    cap = StrokeCap.Round
                )

                // Frosted glass center hub
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xCC1E3A5F),
                            Color(0xB30F172A)
                        ),
                        center = Offset(cx, cy),
                        radius = hubR
                    ),
                    radius = hubR,
                    center = Offset(cx, cy)
                )
                drawCircle(
                    color = AeroCyanBright.copy(alpha = 0.78f),
                    radius = hubR,
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.dp.toPx())
                )
                // Center crest dot
                drawCircle(
                    color = TungstenWhite.copy(alpha = 0.9f),
                    radius = 4.dp.toPx(),
                    center = Offset(cx, cy)
                )
            }
        }
    }
}
