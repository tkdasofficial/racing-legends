package com.example.map

import com.example.track.ClosestTrackResult
import com.example.track.TrackSample
import com.example.track.TrackSpline
import com.example.track.Vec3
import kotlin.math.abs

data class BrakingSignSpec(
    val trackDistance: Float,
    val label: String,
    val sideSign: Float // +1f right, -1f left
)

data class SurfaceQueryResult(
    val groundY: Float,
    val normal: Vec3,
    val isOnAsphalt: Boolean,
    val isOnCurb: Boolean,
    val isInRunoff: Boolean,
    val closestTrack: ClosestTrackResult
)

/**
 * Defines the ~2.2 km asymmetric Alpine International Racing Circuit:
 * - Two long straight sections (Main Start/Finish straight & Back downhill straight)
 * - Sweeping high-speed curves
 * - Two flowing S-bend combinations
 * - One tight hairpin corner
 * - Smooth Alpine elevation changes (+2m to +16m)
 * - 11.0m asphalt width + curbs + safe roadside recovery areas + barrier boundaries
 */
object CircuitMap {
    const val ASPHALT_WIDTH_METERS = 11.0f
    const val ASPHALT_HALF_WIDTH = ASPHALT_WIDTH_METERS * 0.5f // 5.5m
    const val CURB_WIDTH = 0.85f
    const val CURB_OUTER_HALF_WIDTH = ASPHALT_HALF_WIDTH + CURB_WIDTH // 6.35m
    const val RUNOFF_HALF_WIDTH = 9.2f
    const val BARRIER_HALF_WIDTH = 9.6f
    const val START_LINE_DISTANCE = 150.0f

    private const val SCALE_XZ = 1.08f

    private val rawControlPoints = listOf(
        // Main Start/Finish Straight (~410m heading +Z)
        Vec3(-140f, 2.0f, -210f),
        Vec3(-140f, 2.2f, -40f),
        Vec3(-140f, 3.0f, 140f),
        // Turn 1: Sweeping high-speed right-hander uphill
        Vec3(-110f, 4.8f, 245f),
        Vec3(-10f, 7.5f, 285f),
        // S-Bend Combination #1 (Alpine Ridge Chicanes)
        Vec3(75f, 10.5f, 235f),
        Vec3(125f, 13.0f, 160f),
        Vec3(215f, 14.5f, 185f),
        // High-speed Turn 4 onto Back Straight
        Vec3(285f, 13.5f, 120f),
        // Back Straight (~330m gentle downhill)
        Vec3(285f, 10.0f, -35f),
        Vec3(280f, 6.5f, -185f),
        // Challenging Hairpin (Turn 6)
        Vec3(255f, 5.5f, -285f),
        Vec3(190f, 5.8f, -320f),
        Vec3(140f, 7.0f, -250f),
        // S-Bend Combination #2 (Valley Descent)
        Vec3(105f, 8.8f, -145f),
        Vec3(40f, 9.2f, -110f),
        Vec3(-25f, 6.8f, -175f),
        // Medium-speed Carousel & Final Sweeper back onto Main Straight
        Vec3(-65f, 4.2f, -275f),
        Vec3(-125f, 2.5f, -290f)
    ).map { p -> Vec3(p.x * SCALE_XZ, p.y, p.z * SCALE_XZ) }

    val spline: TrackSpline = TrackSpline(rawControlPoints, samplesPerSegment = 140)

    val brakingSigns: List<BrakingSignSpec> by lazy {
        // Place realistic 150m / 100m / 50m brake markers before Turn 1 and before Hairpin
        val turn1Entry = findNearestDistanceToControl(3) - 25f
        val hairpinEntry = findNearestDistanceToControl(11) - 15f
        listOf(
            BrakingSignSpec(spline.wrapDistance(turn1Entry - 150f), "150", -1f),
            BrakingSignSpec(spline.wrapDistance(turn1Entry - 100f), "100", -1f),
            BrakingSignSpec(spline.wrapDistance(turn1Entry - 50f), "50", -1f),
            BrakingSignSpec(spline.wrapDistance(hairpinEntry - 150f), "150", 1f),
            BrakingSignSpec(spline.wrapDistance(hairpinEntry - 100f), "100", 1f),
            BrakingSignSpec(spline.wrapDistance(hairpinEntry - 50f), "50", 1f)
        )
    }

    private fun findNearestDistanceToControl(ctrlIdx: Int): Float {
        val cp = rawControlPoints[ctrlIdx]
        return spline.closestPoint(cp.x, cp.z).sample.distance
    }

    fun startGridPose(): TrackSample = spline.sampleAtDistance(START_LINE_DISTANCE)

    fun geometrySignature(): String = buildString {
        append("w=").append(ASPHALT_WIDTH_METERS)
        append("|cw=").append(CURB_WIDTH)
        append("|bw=").append(BARRIER_HALF_WIDTH)
        append("|s=").append(spline.samples.size)
        for (p in rawControlPoints) {
            append('|').append(p.x).append(',').append(p.y).append(',').append(p.z)
        }
    }

    class MutableSurfaceQueryResult {
        var groundY: Float = 0f
        var normX: Float = 0f
        var normY: Float = 1f
        var normZ: Float = 0f
        var isOnAsphalt: Boolean = true
        var isOnCurb: Boolean = false
        var isInRunoff: Boolean = false
        val closest = TrackSpline.MutableClosestTrackResult()
    }

    /**
     * Zero-allocation surface query used by fixed-timestep vehicle physics.
     */
    fun querySurfaceInto(
        x: Float,
        z: Float,
        hintIndex: Int?,
        out: MutableSurfaceQueryResult
    ) {
        spline.closestPointInto(x, z, hintIndex, out.closest)
        val lat = out.closest.signedLateralOffset
        val absLat = abs(lat)

        val onAsphalt = absLat <= ASPHALT_HALF_WIDTH
        val onCurb = !onAsphalt && absLat <= CURB_OUTER_HALF_WIDTH
        val inRunoff = !onAsphalt && !onCurb && absLat <= BARRIER_HALF_WIDTH

        if (absLat <= CURB_OUTER_HALF_WIDTH) {
            val roadEdgeT = lat.coerceIn(-CURB_OUTER_HALF_WIDTH, CURB_OUTER_HALF_WIDTH)
            out.groundY = out.closest.posY + out.closest.rightY * roadEdgeT
            out.normX = out.closest.normX
            out.normY = out.closest.normY
            out.normZ = out.closest.normZ
        } else {
            out.groundY = com.example.terrain.AlpineTerrain.sampleValleyHeight(x, z, out.closest)
            out.normX = 0f
            out.normY = 1f
            out.normZ = 0f
        }

        out.isOnAsphalt = onAsphalt
        out.isOnCurb = onCurb
        out.isInRunoff = inRunoff
    }

    /**
     * Queries road height & surface type at world (x, z).
     * Inside the track corridor, height matches the banked road surface accurately.
     */
    fun querySurface(
        x: Float,
        z: Float,
        hintIndex: Int?,
        terrainHeightProvider: (Float, Float, ClosestTrackResult) -> Float
    ): SurfaceQueryResult {
        val closest = spline.closestPoint(x, z, hintIndex)
        val s = closest.sample
        val lat = closest.signedLateralOffset
        val absLat = abs(lat)

        val onAsphalt = absLat <= ASPHALT_HALF_WIDTH
        val onCurb = !onAsphalt && absLat <= CURB_OUTER_HALF_WIDTH
        val inRunoff = !onAsphalt && !onCurb && absLat <= BARRIER_HALF_WIDTH

        val groundY = if (absLat <= CURB_OUTER_HALF_WIDTH) {
            val roadEdgeT = lat.coerceIn(-CURB_OUTER_HALF_WIDTH, CURB_OUTER_HALF_WIDTH)
            val roadPos = s.position + s.right * roadEdgeT
            roadPos.y
        } else {
            terrainHeightProvider(x, z, closest)
        }

        val normal = if (absLat <= CURB_OUTER_HALF_WIDTH) s.normal else Vec3.UP

        return SurfaceQueryResult(
            groundY = groundY,
            normal = normal,
            isOnAsphalt = onAsphalt,
            isOnCurb = onCurb,
            isInRunoff = inRunoff,
            closestTrack = closest
        )
    }

    fun queryGroundYInto(
        x: Float,
        z: Float,
        hintIndex: Int?,
        scratchClosest: TrackSpline.MutableClosestTrackResult
    ): Float {
        spline.closestPointInto(x, z, hintIndex, scratchClosest)
        val absLat = abs(scratchClosest.signedLateralOffset)
        return if (absLat <= CURB_OUTER_HALF_WIDTH) {
            val roadEdgeT = scratchClosest.signedLateralOffset.coerceIn(-CURB_OUTER_HALF_WIDTH, CURB_OUTER_HALF_WIDTH)
            scratchClosest.posY + scratchClosest.rightY * roadEdgeT
        } else {
            com.example.terrain.AlpineTerrain.sampleValleyHeight(x, z, scratchClosest)
        }
    }

    fun queryGroundY(x: Float, z: Float, hintIndex: Int?): Float {
        val closest = spline.closestPoint(x, z, hintIndex)
        val absLat = abs(closest.signedLateralOffset)
        return if (absLat <= CURB_OUTER_HALF_WIDTH) {
            val s = closest.sample
            val roadEdgeT = closest.signedLateralOffset.coerceIn(-CURB_OUTER_HALF_WIDTH, CURB_OUTER_HALF_WIDTH)
            s.position.y + s.right.y * roadEdgeT
        } else {
            com.example.terrain.AlpineTerrain.sampleValleyHeight(x, z, closest)
        }
    }
}
