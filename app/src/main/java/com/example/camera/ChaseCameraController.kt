package com.example.camera

import com.example.map.CircuitMap
import com.example.track.TrackSpline
import com.example.track.Vec3
import com.example.vehicle.VehicleState
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

data class CameraPose(
    val eye: Vec3,
    val target: Vec3,
    val up: Vec3 = Vec3.UP,
    val fovDegrees: Double = 55.0
)

/**
 * Independent third-person chase camera with:
 * - Zero intermediate Vec3/TrackSample allocations per frame
 * - Smooth spring-damped yaw & position following (zero snapping)
 * - Stable world-up horizon
 * - Speed-sensitive pullback & subtle FOV sensation
 * - Terrain & road clearance protection
 */
class ChaseCameraController {

    private var initialized = false
    private var smoothedYaw = 0f
    private var eyeX = 0f; private var eyeY = 0f; private var eyeZ = 0f
    private var tgtX = 0f; private var tgtY = 0f; private var tgtZ = 0f
    private var smoothedFov = 55.0
    private var smoothedAccelPull = 0f
    private val closestScratch = TrackSpline.MutableClosestTrackResult()

    fun reset(targetPos: Vec3, vehicleYaw: Float) {
        smoothedYaw = vehicleYaw
        val fwdX = sin(vehicleYaw)
        val fwdZ = cos(vehicleYaw)
        tgtX = targetPos.x + fwdX * 1.6f
        tgtY = targetPos.y + 0.28f
        tgtZ = targetPos.z + fwdZ * 1.6f
        eyeX = targetPos.x - fwdX * 5.40f
        eyeY = targetPos.y + 1.68f
        eyeZ = targetPos.z - fwdZ * 5.40f
        smoothedFov = 55.0
        smoothedAccelPull = 0f
        initialized = true
    }

    fun update(
        dtSeconds: Float,
        vehicleState: VehicleState,
        targetPosition: Vec3
    ): CameraPose {
        if (!initialized) {
            reset(targetPosition, vehicleState.yawRadians)
        }

        val dt = dtSeconds.coerceIn(0.001f, 0.05f)
        val absSpeed = abs(vehicleState.speedMetersPerSecond)
        val speedNorm = (absSpeed / 79f).coerceIn(0f, 1f)

        // Subtle slip lag in corners lets the player feel rear rotation cleanly
        val cornerSwing = vehicleState.steeringNormalized * (0.075f + 0.065f * vehicleState.lateralSlipNormalized) * speedNorm
        val desiredYaw = if (vehicleState.speedMetersPerSecond < -2.0f) {
            vehicleState.yawRadians
        } else {
            vehicleState.yawRadians - cornerSwing
        }

        val yawDiff = wrapAngle(desiredYaw - smoothedYaw)
        val yawFollowRate = 5.4f + speedNorm * 3.0f
        val yawAlpha = 1f - exp(-yawFollowRate * dt)
        smoothedYaw += yawDiff * yawAlpha

        val fwdX = sin(smoothedYaw)
        val fwdZ = cos(smoothedYaw)

        val targetAccelPull = when {
            vehicleState.throttleInput > 0.5f && vehicleState.speedMetersPerSecond > 1f -> 0.42f * (1f - speedNorm * 0.4f)
            (vehicleState.frontBrakeInput > 0.5f || vehicleState.rearBrakeInput > 0.5f) && absSpeed > 3f -> -0.35f
            else -> 0f
        }
        smoothedAccelPull += (targetAccelPull - smoothedAccelPull) * (1f - exp(-6.5f * dt))

        val chaseDist = (5.40f + speedNorm * 1.35f + smoothedAccelPull).coerceIn(4.85f, 7.25f)
        val slopeYComp = (-vehicleState.forward.y * 1.35f).coerceIn(-0.35f, 0.55f)
        val chaseHeight = 1.66f + speedNorm * 0.26f + slopeYComp

        val desiredEyeX = targetPosition.x - fwdX * chaseDist
        val desiredEyeRawY = targetPosition.y + chaseHeight
        val desiredEyeZ = targetPosition.z - fwdZ * chaseDist

        val groundY = CircuitMap.queryGroundYInto(
            x = desiredEyeX,
            z = desiredEyeZ,
            hintIndex = vehicleState.trackHintIndex,
            scratchClosest = closestScratch
        )
        val desiredEyeY = max(desiredEyeRawY, groundY + 1.15f)

        val desiredTgtX = targetPosition.x + fwdX * 1.9f
        val desiredTgtY = targetPosition.y + 0.34f + vehicleState.forward.y * 0.55f
        val desiredTgtZ = targetPosition.z + fwdZ * 1.9f

        val posAlpha = 1f - exp(-12.0f * dt)
        val tgtAlpha = 1f - exp(-15.5f * dt)
        eyeX += (desiredEyeX - eyeX) * posAlpha
        eyeY += (desiredEyeY - eyeY) * posAlpha
        eyeZ += (desiredEyeZ - eyeZ) * posAlpha

        tgtX += (desiredTgtX - tgtX) * tgtAlpha
        tgtY += (desiredTgtY - tgtY) * tgtAlpha
        tgtZ += (desiredTgtZ - tgtZ) * tgtAlpha

        val desiredFov = 54.0 + speedNorm * 12.0 + (smoothedAccelPull * 2.2).coerceAtLeast(0.0)
        val fovAlpha = 1f - exp(-4.8f * dt)
        smoothedFov += (desiredFov - smoothedFov) * fovAlpha

        return CameraPose(
            eye = Vec3(eyeX, eyeY, eyeZ),
            target = Vec3(tgtX, tgtY, tgtZ),
            up = Vec3.UP,
            fovDegrees = smoothedFov
        )
    }

    private fun wrapAngle(a: Float): Float {
        var r = a
        while (r > Math.PI.toFloat()) r -= (2.0 * Math.PI).toFloat()
        while (r < -Math.PI.toFloat()) r += (2.0 * Math.PI).toFloat()
        return r
    }
}
