package com.example.minimap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.map.CircuitMap
import com.example.track.TrackSpline
import com.example.track.Vec3
import com.example.ui.theme.AeroCyan
import com.example.ui.theme.AeroCyanBright
import com.example.ui.theme.TungstenWhite
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure road-following transparent minimap sampled directly from the TrackSpline.
 * Displays upcoming road curvature, a short trail behind the vehicle, start/finish tick,
 * and a clear oriented player marker, with zero per-frame object allocations.
 */
@Composable
fun RoadMinimap(
    playerPosition: Vec3,
    playerYawRadians: Float,
    trackDistance: Float,
    minimapSize: Dp,
    modifier: Modifier = Modifier,
    spline: TrackSpline = CircuitMap.spline
) {
    val cdText = stringResource(R.string.cd_minimap)
    val shape = RoundedCornerShape(18.dp)
    val density = LocalDensity.current

    val trailPath = remember { Path() }
    val aheadPath = remember { Path() }
    val markerPath = remember { Path() }
    val xzScratch = remember { FloatArray(2) }

    val strokes = remember(density) {
        with(density) {
            object {
                val trailCase = Stroke(width = 11.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val aheadCase = Stroke(width = 12.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val trail = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val aheadOuter = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val aheadCore = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val markerOutline = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round)
                val startLineWidth = 3.dp.toPx()
                val markerSize = 9.dp.toPx()
            }
        }
    }

    Box(
        modifier = modifier
            .size(minimapSize)
            .clip(shape)
            .border(1.dp, Color(0x387DD3FC), shape)
            .testTag("road_minimap")
            .semantics { contentDescription = cdText }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            // Focal point slightly below center so upcoming road ahead gets 70% of display
            val anchorX = w * 0.5f
            val anchorY = h * 0.68f
            val metersVisible = 260f
            val scale = minOf(w, h) / metersVisible

            val cosY = cos(playerYawRadians)
            val sinY = sin(playerYawRadians)

            fun toScreenX(wx: Float, wz: Float): Float {
                val dx = wx - playerPosition.x
                val dz = wz - playerPosition.z
                val localRight = dx * cosY - dz * sinY
                return anchorX - localRight * scale
            }

            fun toScreenY(wx: Float, wz: Float): Float {
                val dx = wx - playerPosition.x
                val dz = wz - playerPosition.z
                val localForward = dx * sinY + dz * cosY
                return anchorY - localForward * scale
            }

            // Sample short trail behind (-95m) and upcoming road ahead (+260m)
            val behindMeters = 95f
            val aheadMeters = 260f
            val stepMeters = 8f

            trailPath.rewind()
            aheadPath.rewind()
            markerPath.rewind()

            var sBehind = -behindMeters
            var startedBehind = false
            while (sBehind <= 0f) {
                spline.samplePositionXZ(trackDistance + sBehind, xzScratch)
                val sx = toScreenX(xzScratch[0], xzScratch[1])
                val sy = toScreenY(xzScratch[0], xzScratch[1])
                if (!startedBehind) {
                    trailPath.moveTo(sx, sy)
                    startedBehind = true
                } else {
                    trailPath.lineTo(sx, sy)
                }
                sBehind += stepMeters
            }
            spline.samplePositionXZ(trackDistance, xzScratch)
            trailPath.lineTo(toScreenX(xzScratch[0], xzScratch[1]), toScreenY(xzScratch[0], xzScratch[1]))

            var sAhead = 0f
            var startedAhead = false
            while (sAhead <= aheadMeters) {
                spline.samplePositionXZ(trackDistance + sAhead, xzScratch)
                val sx = toScreenX(xzScratch[0], xzScratch[1])
                val sy = toScreenY(xzScratch[0], xzScratch[1])
                if (!startedAhead) {
                    aheadPath.moveTo(sx, sy)
                    startedAhead = true
                } else {
                    aheadPath.lineTo(sx, sy)
                }
                sAhead += stepMeters
            }

            // Outer translucent casing for crisp contrast over sunlit asphalt or grass
            drawPath(path = trailPath, color = Color(0x55060D1A), style = strokes.trailCase)
            drawPath(path = aheadPath, color = Color(0x77060D1A), style = strokes.aheadCase)

            // Trail behind player
            drawPath(path = trailPath, color = Color(0x8894A3B8), style = strokes.trail)

            // Upcoming road ribbon
            drawPath(path = aheadPath, color = TungstenWhite.copy(alpha = 0.82f), style = strokes.aheadOuter)
            drawPath(path = aheadPath, color = AeroCyan.copy(alpha = 0.85f), style = strokes.aheadCore)

            // Start/finish line tick mark if within visible window
            val deltaStart = signedTrackDelta(
                CircuitMap.START_LINE_DISTANCE,
                trackDistance,
                spline.totalLength
            )
            if (deltaStart in -behindMeters..aheadMeters) {
                val sf = spline.sampleAtDistance(CircuitMap.START_LINE_DISTANCE)
                val lx = sf.position.x - sf.right.x * CircuitMap.ASPHALT_HALF_WIDTH
                val lz = sf.position.z - sf.right.z * CircuitMap.ASPHALT_HALF_WIDTH
                val rx = sf.position.x + sf.right.x * CircuitMap.ASPHALT_HALF_WIDTH
                val rz = sf.position.z + sf.right.z * CircuitMap.ASPHALT_HALF_WIDTH
                drawLine(
                    color = Color(0xFFEF4444),
                    start = Offset(toScreenX(lx, lz), toScreenY(lx, lz)),
                    end = Offset(toScreenX(rx, rz), toScreenY(rx, rz)),
                    strokeWidth = strokes.startLineWidth,
                    cap = StrokeCap.Round
                )
            }

            // Player directional chevron marker at anchor (always facing UP)
            val markerSize = strokes.markerSize
            markerPath.moveTo(anchorX, anchorY - markerSize * 1.15f)
            markerPath.lineTo(anchorX + markerSize * 0.82f, anchorY + markerSize * 0.75f)
            markerPath.lineTo(anchorX, anchorY + markerSize * 0.35f)
            markerPath.lineTo(anchorX - markerSize * 0.82f, anchorY + markerSize * 0.75f)
            markerPath.close()

            drawCircle(
                color = AeroCyan.copy(alpha = 0.30f),
                radius = markerSize * 1.45f,
                center = Offset(anchorX, anchorY)
            )
            drawPath(path = markerPath, color = AeroCyanBright)
            drawPath(path = markerPath, color = TungstenWhite, style = strokes.markerOutline)
        }
    }
}

private fun signedTrackDelta(targetS: Float, currentS: Float, totalLen: Float): Float {
    var d = targetS - currentS
    if (d > totalLen * 0.5f) d -= totalLen
    if (d < -totalLen * 0.5f) d += totalLen
    return d
}
