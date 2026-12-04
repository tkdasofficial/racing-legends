package com.example.camera

import com.example.map.CircuitMap
import com.example.track.Vec3
import com.example.vehicle.VehicleState
import kotlin.math.abs
import kotlin.math.atan2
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
 * - Smooth spring-damped yaw & position following (zero snapping)
 * - Stable world-up horizon
 * - Speed-sensitive pullback & subtle FOV sensation
 * - Terrain & road clearance protection
 */
class ChaseCameraController {

    private var initialized = false
    private var smoothedYaw = 0f
    private var smoothedEye = Vec3.ZERO
    private var smoothedTarget = Vec3.ZERO
    private var smoothedFov = 55.0

    fun reset(targetPos: Vec3, vehicleYaw: Float) {
        smoothedYaw = vehicleYaw
        val fwdX = sin(vehicleYaw)
        val fwdZ = cos(vehicleYaw)
        smoothedTarget = targetPos + Vec3(fwdX * 1.6f, 0.25f, fwdZ * 1.6f)
        smoothedEye = targetPos - Vec3(fwdX * 5.45f, -1.65f, fwdZ * 5.45f)
        smoothedFov = 55.0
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
        val speedNorm = (absSpeed / 78f).coerceIn(0f, 1f)

        // When reversing, keep camera calmly behind the vehicle nose or gently widen
        val desiredYaw = if (vehicleState.speedMetersPerSecond < -2.0f) {
            // Gently follow rear heading while keeping view natural
            vehicleState.yawRadians
        } else {
            vehicleState.yawRadians - vehicleState.steeringNormalized * 0.08f * speedNorm
        }

        val yawDiff = wrapAngle(desiredYaw - smoothedYaw)
        val yawFollowRate = 5.6f + speedNorm * 2.8f
        val yawAlpha = 1f - exp(-yawFollowRate * dt)
        smoothedYaw += yawDiff * yawAlpha

        val fwdX = sin(smoothedYaw)
        val fwdZ = cos(smoothedYaw)

        // Slight speed-sensitive pullback & lift tuned for dramatic hypercar framing
        val chaseDist = 5.45f + speedNorm * 1.35f
        val chaseHeight = 1.65f + speedNorm * 0.28f

        val desiredEyeRaw = Vec3(
            targetPosition.x - fwdX * chaseDist,
            targetPosition.y + chaseHeight,
            targetPosition.z - fwdZ * chaseDist
        )

        // Prevent camera from clipping below terrain or uphill slopes
        val groundY = CircuitMap.queryGroundY(
            x = desiredEyeRaw.x,
            z = desiredEyeRaw.z,
            hintIndex = vehicleState.trackHintIndex
        )
        val minEyeY = groundY + 1.15f
        val desiredEye = Vec3(
            desiredEyeRaw.x,
            max(desiredEyeRaw.y, minEyeY),
            desiredEyeRaw.z
        )

        val desiredTarget = targetPosition + Vec3(fwdX * 1.8f, 0.32f, fwdZ * 1.8f)

        val posAlpha = 1f - exp(-11.5f * dt)
        val tgtAlpha = 1f - exp(-15.0f * dt)
        smoothedEye = smoothedEye.lerp(desiredEye, posAlpha)
        smoothedTarget = smoothedTarget.lerp(desiredTarget, tgtAlpha)

        val desiredFov = 54.0 + speedNorm * 10.5
        val fovAlpha = 1f - exp(-4.5f * dt)
        smoothedFov += (desiredFov - smoothedFov) * fovAlpha

        return CameraPose(
            eye = smoothedEye,
            target = smoothedTarget,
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
