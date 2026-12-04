package com.example.track

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

data class TrackSample(
    val distance: Float,
    val position: Vec3,
    val tangent: Vec3,
    val right: Vec3,
    val normal: Vec3,
    val curvature: Float,
    val bankRadians: Float
)

data class ClosestTrackResult(
    val sample: TrackSample,
    val signedLateralOffset: Float,
    val distanceToCenterline: Float,
    val index: Int
)

/**
 * Closed centripetal Catmull-Rom racing circuit spline with uniform arc-length parameterization.
 * Guarantees C1 continuity, zero artificial polygonal corners, and seamless loop closure.
 */
class TrackSpline(
    controlPoints: List<Vec3>,
    samplesPerSegment: Int = 160
) {
    val samples: List<TrackSample>
    val totalLength: Float
    private val sampleStep: Float

    init {
        require(controlPoints.size >= 4) { "TrackSpline requires at least 4 control points" }

        // 1. Over-sample the closed Catmull-Rom spline densely
        val n = controlPoints.size
        val rawCount = n * samplesPerSegment
        val rawPositions = ArrayList<Vec3>(rawCount)
        for (seg in 0 until n) {
            val p0 = controlPoints[(seg - 1 + n) % n]
            val p1 = controlPoints[seg]
            val p2 = controlPoints[(seg + 1) % n]
            val p3 = controlPoints[(seg + 2) % n]
            for (step in 0 until samplesPerSegment) {
                val u = step.toFloat() / samplesPerSegment.toFloat()
                rawPositions.add(evalCentripetalCatmullRom(p0, p1, p2, p3, u))
            }
        }

        // 2. Compute cumulative arc lengths around the closed loop
        val cumDist = FloatArray(rawCount + 1)
        cumDist[0] = 0f
        for (i in 0 until rawCount) {
            val a = rawPositions[i]
            val b = rawPositions[(i + 1) % rawCount]
            cumDist[i + 1] = cumDist[i] + a.distanceTo(b)
        }
        totalLength = cumDist[rawCount]

        // 3. Re-sample at uniform ~0.75m intervals for O(1) lookup and smooth road generation
        val uniformCount = (totalLength / 0.75f).toInt().coerceAtLeast(1000)
        sampleStep = totalLength / uniformCount.toFloat()

        val uniformPos = ArrayList<Vec3>(uniformCount)
        var rawIdx = 0
        for (i in 0 until uniformCount) {
            val targetS = i * sampleStep
            while (rawIdx < rawCount - 1 && cumDist[rawIdx + 1] < targetS) {
                rawIdx++
            }
            val s0 = cumDist[rawIdx]
            val s1 = cumDist[rawIdx + 1]
            val frac = if (s1 > s0 + 1e-6f) ((targetS - s0) / (s1 - s0)).coerceIn(0f, 1f) else 0f
            val pA = rawPositions[rawIdx]
            val pB = rawPositions[(rawIdx + 1) % rawCount]
            uniformPos.add(pA.lerp(pB, frac))
        }

        // 4. Compute smoothed tangents & signed horizontal curvature for gentle corner banking
        val rawCurvature = FloatArray(uniformCount)
        val tangents = Array(uniformCount) { Vec3(0f, 0f, 1f) }
        for (i in 0 until uniformCount) {
            val prev = uniformPos[(i - 2 + uniformCount) % uniformCount]
            val next = uniformPos[(i + 2) % uniformCount]
            tangents[i] = (next - prev).normalized()
        }
        for (i in 0 until uniformCount) {
            val tPrev = tangents[(i - 3 + uniformCount) % uniformCount]
            val tNext = tangents[(i + 3) % uniformCount]
            val dYaw = wrapAngle(atan2(tNext.x, tNext.z) - atan2(tPrev.x, tPrev.z))
            val ds = 6f * sampleStep
            rawCurvature[i] = dYaw / ds
        }

        // Smooth curvature with a box filter so road banking transitions silkily
        val smoothCurvature = FloatArray(uniformCount)
        val kernelRadius = 14
        for (i in 0 until uniformCount) {
            var sum = 0f
            for (k in -kernelRadius..kernelRadius) {
                sum += rawCurvature[(i + k + uniformCount) % uniformCount]
            }
            smoothCurvature[i] = sum / (kernelRadius * 2 + 1)
        }

        // 5. Build orthonormal road frames (tangent, right, normal) with subtle corner camber
        val builtSamples = ArrayList<TrackSample>(uniformCount)
        for (i in 0 until uniformCount) {
            val t = tangents[i]
            val flatRight = t.cross(Vec3.UP).normalized()
            val flatNormal = flatRight.cross(t).normalized()

            // Subtle realistic corner banking (up to ~3.5 deg on fast curves)
            val curv = smoothCurvature[i]
            val targetBank = (curv * 3.8f).coerceIn(-0.062f, 0.062f)
            val cosB = cos(targetBank)
            val sinB = sin(targetBank)

            // Positive curvature turns +right (clockwise), bank tilts inner side slightly down
            val bankedRight = (flatRight * cosB + flatNormal * sinB).normalized()
            val bankedNormal = bankedRight.cross(t).normalized()

            builtSamples.add(
                TrackSample(
                    distance = i * sampleStep,
                    position = uniformPos[i],
                    tangent = t,
                    right = bankedRight,
                    normal = bankedNormal,
                    curvature = curv,
                    bankRadians = targetBank
                )
            )
        }
        samples = builtSamples
    }

    fun wrapDistance(s: Float): Float {
        val m = s % totalLength
        return if (m < 0f) m + totalLength else m
    }

    fun sampleAtDistance(s: Float): TrackSample {
        val wrapped = wrapDistance(s)
        val fIdx = wrapped / sampleStep
        val i0 = floor(fIdx).toInt() % samples.size
        val i1 = (i0 + 1) % samples.size
        val frac = fIdx - floor(fIdx)
        val a = samples[i0]
        val b = samples[i1]
        val tangent = a.tangent.lerp(b.tangent, frac).normalized()
        val right = a.right.lerp(b.right, frac).normalized()
        val normal = right.cross(tangent).normalized()
        return TrackSample(
            distance = wrapped,
            position = a.position.lerp(b.position, frac),
            tangent = tangent,
            right = right,
            normal = normal,
            curvature = a.curvature + (b.curvature - a.curvature) * frac,
            bankRadians = a.bankRadians + (b.bankRadians - a.bankRadians) * frac
        )
    }

    /**
     * Zero-allocation (x, z) lookup used at 60 FPS by the transparent minimap overlay.
     */
    fun samplePositionXZ(s: Float, outXZ: FloatArray) {
        val wrapped = wrapDistance(s)
        val fIdx = wrapped / sampleStep
        val i0 = floor(fIdx).toInt() % samples.size
        val i1 = (i0 + 1) % samples.size
        val frac = fIdx - floor(fIdx)
        val pa = samples[i0].position
        val pb = samples[i1].position
        outXZ[0] = pa.x + (pb.x - pa.x) * frac
        outXZ[1] = pa.z + (pb.z - pa.z) * frac
    }

    /**
     * Mutable zero-allocation holder for 60 FPS vehicle physics & chase camera queries.
     */
    class MutableClosestTrackResult {
        var distance: Float = 0f
        var posX: Float = 0f; var posY: Float = 0f; var posZ: Float = 0f
        var tangX: Float = 0f; var tangY: Float = 0f; var tangZ: Float = 1f
        var rightX: Float = 1f; var rightY: Float = 0f; var rightZ: Float = 0f
        var normX: Float = 0f; var normY: Float = 1f; var normZ: Float = 0f
        var curvature: Float = 0f
        var bankRadians: Float = 0f
        var signedLateralOffset: Float = 0f
        var distanceToCenterline: Float = 0f
        var index: Int = 0
    }

    fun closestPointInto(
        x: Float,
        z: Float,
        hintIndex: Int?,
        out: MutableClosestTrackResult
    ) {
        val n = samples.size
        var bestIdx = 0
        var bestDistSq = Float.MAX_VALUE

        if (hintIndex != null && hintIndex in 0 until n) {
            val window = 80
            for (offset in -window..window) {
                val idx = (hintIndex + offset + n) % n
                val p = samples[idx].position
                val dx = x - p.x
                val dz = z - p.z
                val dSq = dx * dx + dz * dz
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestIdx = idx
                }
            }
            if (bestDistSq > 45f * 45f) {
                bestDistSq = Float.MAX_VALUE
                for (idx in 0 until n) {
                    val p = samples[idx].position
                    val dx = x - p.x
                    val dz = z - p.z
                    val dSq = dx * dx + dz * dz
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq
                        bestIdx = idx
                    }
                }
            }
        } else {
            for (idx in 0 until n) {
                val p = samples[idx].position
                val dx = x - p.x
                val dz = z - p.z
                val dSq = dx * dx + dz * dz
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestIdx = idx
                }
            }
        }

        val prevSample = samples[(bestIdx - 1 + n) % n]
        val currSample = samples[bestIdx]
        val nextSample = samples[(bestIdx + 1) % n]

        val dPrev = distSqXZ(x, z, prevSample.position)
        val dNext = distSqXZ(x, z, nextSample.position)
        val neighbor = if (dPrev < dNext) prevSample else nextSample

        val ax = currSample.position.x
        val az = currSample.position.z
        val bx = neighbor.position.x
        val bz = neighbor.position.z
        val abx = bx - ax
        val abz = bz - az
        val abLenSq = abx * abx + abz * abz
        val t = if (abLenSq > 1e-6f) {
            (((x - ax) * abx + (z - az) * abz) / abLenSq).coerceIn(0f, 1f)
        } else 0f

        val px = currSample.position.x + (neighbor.position.x - currSample.position.x) * t
        val py = currSample.position.y + (neighbor.position.y - currSample.position.y) * t
        val pz = currSample.position.z + (neighbor.position.z - currSample.position.z) * t

        var tx = currSample.tangent.x + (neighbor.tangent.x - currSample.tangent.x) * t
        var ty = currSample.tangent.y + (neighbor.tangent.y - currSample.tangent.y) * t
        var tz = currSample.tangent.z + (neighbor.tangent.z - currSample.tangent.z) * t
        val tLen = sqrt(tx * tx + ty * ty + tz * tz).let { if (it > 1e-6f) it else 1f }
        tx /= tLen; ty /= tLen; tz /= tLen

        var rx = currSample.right.x + (neighbor.right.x - currSample.right.x) * t
        var ry = currSample.right.y + (neighbor.right.y - currSample.right.y) * t
        var rz = currSample.right.z + (neighbor.right.z - currSample.right.z) * t
        val rLen = sqrt(rx * rx + ry * ry + rz * rz).let { if (it > 1e-6f) it else 1f }
        rx /= rLen; ry /= rLen; rz /= rLen

        // normal = right x tangent
        var nx = ry * tz - rz * ty
        var ny = rz * tx - rx * tz
        var nz = rx * ty - ry * tx
        val nLen = sqrt(nx * nx + ny * ny + nz * nz).let { if (it > 1e-6f) it else 1f }
        nx /= nLen; ny /= nLen; nz /= nLen

        val refinedDist = if (dPrev < dNext) {
            wrapDistance(currSample.distance - t * sampleStep)
        } else {
            wrapDistance(currSample.distance + t * sampleStep)
        }

        val dx = x - px
        val dz = z - pz
        val lateral = dx * rx + dz * rz
        val distCenter = sqrt(dx * dx + dz * dz)

        out.distance = refinedDist
        out.posX = px; out.posY = py; out.posZ = pz
        out.tangX = tx; out.tangY = ty; out.tangZ = tz
        out.rightX = rx; out.rightY = ry; out.rightZ = rz
        out.normX = nx; out.normY = ny; out.normZ = nz
        out.curvature = currSample.curvature + (neighbor.curvature - currSample.curvature) * t
        out.bankRadians = currSample.bankRadians + (neighbor.bankRadians - currSample.bankRadians) * t
        out.signedLateralOffset = lateral
        out.distanceToCenterline = distCenter
        out.index = bestIdx
    }

    fun closestPoint(x: Float, z: Float, hintIndex: Int? = null): ClosestTrackResult {
        val m = MutableClosestTrackResult()
        closestPointInto(x, z, hintIndex, m)
        return ClosestTrackResult(
            sample = TrackSample(
                distance = m.distance,
                position = Vec3(m.posX, m.posY, m.posZ),
                tangent = Vec3(m.tangX, m.tangY, m.tangZ),
                right = Vec3(m.rightX, m.rightY, m.rightZ),
                normal = Vec3(m.normX, m.normY, m.normZ),
                curvature = m.curvature,
                bankRadians = m.bankRadians
            ),
            signedLateralOffset = m.signedLateralOffset,
            distanceToCenterline = m.distanceToCenterline,
            index = m.index
        )
    }

    private fun distSqXZ(x: Float, z: Float, p: Vec3): Float {
        val dx = x - p.x
        val dz = z - p.z
        return dx * dx + dz * dz
    }

    private fun evalCentripetalCatmullRom(
        p0: Vec3,
        p1: Vec3,
        p2: Vec3,
        p3: Vec3,
        u: Float
    ): Vec3 {
        val alpha = 0.5f
        fun tj(ti: Float, a: Vec3, b: Vec3): Float {
            val d = a.distanceTo(b).coerceAtLeast(1e-3f)
            return ti + kotlin.math.sqrt(d)
        }

        val t0 = 0f
        val t1 = tj(t0, p0, p1)
        val t2 = tj(t1, p1, p2)
        val t3 = tj(t2, p2, p3)
        val t = t1 + u * (t2 - t1)

        val a1 = p0 * ((t1 - t) / (t1 - t0)) + p1 * ((t - t0) / (t1 - t0))
        val a2 = p1 * ((t2 - t) / (t2 - t1)) + p2 * ((t - t1) / (t2 - t1))
        val a3 = p2 * ((t3 - t) / (t3 - t2)) + p3 * ((t - t2) / (t3 - t2))

        val b1 = a1 * ((t2 - t) / (t2 - t0)) + a2 * ((t - t0) / (t2 - t0))
        val b2 = a2 * ((t3 - t) / (t3 - t1)) + a3 * ((t - t1) / (t3 - t1))

        return b1 * ((t2 - t) / (t2 - t1)) + b2 * ((t - t1) / (t2 - t1))
    }

    private fun wrapAngle(angle: Float): Float {
        var a = angle
        while (a > Math.PI.toFloat()) a -= (2.0 * Math.PI).toFloat()
        while (a < -Math.PI.toFloat()) a += (2.0 * Math.PI).toFloat()
        return a
    }

    /**
     * Quick self-check helper: verifies minimum separation between non-adjacent track segments.
     */
    fun minimumNonAdjacentSeparation(): Float {
        var minDist = Float.MAX_VALUE
        val n = samples.size
        val skip = (45f / sampleStep).toInt()
        for (i in 0 until n step 4) {
            val a = samples[i].position
            for (j in i + skip until n step 4) {
                val loopDist = kotlin.math.min(j - i, n - (j - i))
                if (loopDist <= skip) continue
                val d = a.distanceXZ(samples[j].position)
                if (d < minDist) minDist = d
            }
        }
        return minDist
    }
}
