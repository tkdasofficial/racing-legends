package com.example.terrain

import com.example.map.CircuitMap
import com.example.track.ClosestTrackResult
import com.example.track.TrackSpline
import com.example.track.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Generates high-resolution Alpine valley terrain seamlessly stitched beneath the roadbed
 * plus a ridged-multifractal Alpine mountain ring surrounding the circuit valley.
 */
object AlpineTerrain {

    const val VALLEY_HALF_EXTENT = 540f
    const val VALLEY_GRID_DIVISIONS = 180 // 6.0m cells, split into 5x5 frustum-culled chunks

    const val MOUNTAIN_INNER_RADIUS = 465f
    const val MOUNTAIN_OUTER_RADIUS = 1680f
    const val MOUNTAIN_RADIAL_RINGS = 26
    const val MOUNTAIN_ANGULAR_SEGMENTS = 128

    fun terrainSignature(): String =
        "v2|ext=$VALLEY_HALF_EXTENT|divs=$VALLEY_GRID_DIVISIONS|mir=$MOUNTAIN_INNER_RADIUS|mor=$MOUNTAIN_OUTER_RADIUS"

    /**
     * Multi-octave natural rolling Alpine hillside height with eroded ridged outcrops.
     */
    fun naturalHillHeight(x: Float, z: Float): Float {
        val nx = x * 0.0048f
        val nz = z * 0.0048f
        val hill1 = sin(nx * 1.35f + 0.45f) * cos(nz * 1.15f - 0.30f) * 16.5f
        val hill2 = sin(nx * 2.85f - nz * 2.05f) * 7.8f
        val ridge = (1f - abs(sin(nx * 3.9f + nz * 3.3f))) * 6.2f
        val micro = cos(nx * 7.4f + nz * 6.8f) * 1.8f + sin(nx * 13.2f - nz * 11.7f) * 0.65f
        val ridgeDist = sqrt(x * x + z * z)
        val bowlLift = ((ridgeDist - 295f).coerceAtLeast(0f) / 205f).let { it * it * 31f }
        return 2.6f + hill1 + hill2 + ridge + micro + bowlLift
    }

    /**
     * Exact terrain height at (x, z) guaranteed to sit cleanly below the roadbed inside
     * the track corridor and smoothly blend into rolling Alpine hills outside the shoulders.
     */
    fun sampleValleyHeight(x: Float, z: Float, closest: ClosestTrackResult): Float {
        return sampleValleyHeightRaw(
            x = x,
            z = z,
            distanceToCenterline = closest.distanceToCenterline,
            roadCenterY = closest.sample.position.y,
            signedLateralOffset = closest.signedLateralOffset,
            bankRadians = closest.sample.bankRadians
        )
    }

    fun sampleValleyHeight(x: Float, z: Float, closest: TrackSpline.MutableClosestTrackResult): Float {
        return sampleValleyHeightRaw(
            x = x,
            z = z,
            distanceToCenterline = closest.distanceToCenterline,
            roadCenterY = closest.posY,
            signedLateralOffset = closest.signedLateralOffset,
            bankRadians = closest.bankRadians
        )
    }

    private fun sampleValleyHeightRaw(
        x: Float,
        z: Float,
        distanceToCenterline: Float,
        roadCenterY: Float,
        signedLateralOffset: Float,
        bankRadians: Float
    ): Float {
        val roadY = roadCenterY +
            signedLateralOffset.coerceIn(-CircuitMap.CURB_OUTER_HALF_WIDTH, CircuitMap.CURB_OUTER_HALF_WIDTH) *
            sin(bankRadians)

        val flatCorridor = CircuitMap.CURB_OUTER_HALF_WIDTH + 1.4f
        val runoffOuter = CircuitMap.BARRIER_HALF_WIDTH + 2.8f
        val blendOuter = CircuitMap.BARRIER_HALF_WIDTH + 28.0f

        val hillY = naturalHillHeight(x, z)

        return when {
            distanceToCenterline <= flatCorridor -> roadY - 0.18f
            distanceToCenterline <= runoffOuter -> {
                val t = (distanceToCenterline - flatCorridor) / (runoffOuter - flatCorridor)
                val s = t * t * (3f - 2f * t)
                (roadY - 0.18f) * (1f - s) + (roadY - 0.04f) * s
            }
            distanceToCenterline <= blendOuter -> {
                val t = (distanceToCenterline - runoffOuter) / (blendOuter - runoffOuter)
                val s = t * t * (3f - 2f * t)
                (roadY - 0.04f) * (1f - s) + hillY * s
            }
            else -> hillY
        }
    }

    fun sampleValleyHeight(x: Float, z: Float, spline: TrackSpline = CircuitMap.spline): Float {
        val closest = spline.closestPoint(x, z)
        return sampleValleyHeight(x, z, closest)
    }

    /**
     * Ridged-multifractal Alpine mountain peak height for outer horizon ring (465m .. 1680m)
     * with asymmetric eroded Dolomite-like spires and talus slopes.
     */
    fun sampleMountainHeight(x: Float, z: Float): Float {
        val r = sqrt(x * x + z * z)
        if (r <= MOUNTAIN_INNER_RADIUS) {
            return naturalHillHeight(x, z) - 4f
        }
        val t = ((r - MOUNTAIN_INNER_RADIUS) / (MOUNTAIN_OUTER_RADIUS - MOUNTAIN_INNER_RADIUS)).coerceIn(0f, 1f)
        val angle = atan2(z, x)

        // Sharp eroded Alpine ridge crests
        val r1 = (1f - abs(sin(angle * 5.5f + 0.7f + r * 0.0014f))).let { it * it }
        val r2 = 1f - abs(cos(angle * 11f - 1.3f - r * 0.0023f))
        val r3 = 1f - abs(sin(angle * 19f + r * 0.0054f))
        val r4 = (1f - abs(cos(angle * 31f - r * 0.0091f))) * 0.5f
        val crag = sin(x * 0.017f) * cos(z * 0.017f) * 26f +
            (1f - abs(sin(x * 0.033f - z * 0.029f))) * 21f

        val envelope = sin(t * PI.toFloat() * 0.80f)
        val peakHeight = 44f + envelope * (125f + r1 * 185f + r2 * 105f + r3 * 52f + r4 * 24f) + crag
        val innerEdgeY = naturalHillHeight(x, z) - 3f
        val blendIn = (t * 4.5f).coerceIn(0f, 1f)
        val smoothBlend = blendIn * blendIn * (3f - 2f * blendIn)
        return innerEdgeY * (1f - smoothBlend) + peakHeight * smoothBlend
    }

    fun valleyHeightAndNormal(x: Float, z: Float, spline: TrackSpline = CircuitMap.spline): Pair<Float, Vec3> {
        val eps = 2.0f
        val hL = sampleValleyHeight(x - eps, z, spline)
        val hR = sampleValleyHeight(x + eps, z, spline)
        val hD = sampleValleyHeight(x, z - eps, spline)
        val hU = sampleValleyHeight(x, z + eps, spline)
        val hC = sampleValleyHeight(x, z, spline)
        val normal = Vec3(hL - hR, 2f * eps, hD - hU).normalized()
        return hC to normal
    }
}
