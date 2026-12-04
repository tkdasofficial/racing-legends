package com.example.vehicle

import com.example.track.Vec3
import com.google.android.filament.Engine
import com.google.android.filament.Scene
import kotlin.math.cos
import kotlin.math.sin

sealed class GearState(val displayLabel: String) {
    data object Neutral : GearState("N")
    data object Reverse : GearState("R")
    data class Forward(val gear: Int) : GearState(gear.toString())
}

/**
 * Shared telemetry & transform contract between vehicle physics, camera, HUD, and
 * Phase 1 placeholder / Phase 2 GLB vehicle attachment.
 */
data class VehicleState(
    val position: Vec3 = Vec3.ZERO,
    val yawRadians: Float = 0f,
    val pitchRadians: Float = 0f,
    val rollRadians: Float = 0f,
    val forward: Vec3 = Vec3(0f, 0f, 1f),
    val right: Vec3 = Vec3(1f, 0f, 0f),
    val up: Vec3 = Vec3.UP,
    val speedMetersPerSecond: Float = 0f,
    val speedKmh: Float = 0f,
    val gear: GearState = GearState.Neutral,
    val engineRpmNormalized: Float = 0.12f,
    val steeringNormalized: Float = 0f,
    val throttleInput: Float = 0f,
    val reverseInput: Float = 0f,
    val frontBrakeInput: Float = 0f,
    val rearBrakeInput: Float = 0f,
    val wheelSpinRadians: Float = 0f,
    val trackDistance: Float = 0f,
    val trackHintIndex: Int = 0,
    val isOnAsphalt: Boolean = true,
    val isReversing: Boolean = false,
    val lateralSlipNormalized: Float = 0f,
    val brakeSlipNormalized: Float = 0f,
    val collisionImpulse: Float = 0f,
    val gearShiftJustTriggered: Boolean = false
)

/**
 * Clean vehicle attachment contract designed so Phase 2's GLB model (loaded via Filament AssetLoader)
 * drops straight into the rendering pipeline without changing map, controls, camera, or physics.
 */
interface VehicleAttachment {
    fun attachToScene(engine: Engine, scene: Scene)
    fun updateFromTelemetry(engine: Engine, state: VehicleState)
    fun updateFromTelemetry(engine: Engine, state: VehicleState, dtSeconds: Float) {
        updateFromTelemetry(engine, state)
    }
    fun getCameraTargetPosition(state: VehicleState): Vec3
    fun detachFromScene(engine: Engine, scene: Scene)
}

object VehicleTransformMath {
    /**
     * Builds a column-major 4x4 transform matrix from world position and orthonormal (right, up, forward) basis.
     */
    fun buildBasisMatrix(
        position: Vec3,
        right: Vec3,
        up: Vec3,
        forward: Vec3,
        outMatrix: FloatArray
    ) {
        outMatrix[0] = right.x; outMatrix[1] = right.y; outMatrix[2] = right.z; outMatrix[3] = 0f
        outMatrix[4] = up.x; outMatrix[5] = up.y; outMatrix[6] = up.z; outMatrix[7] = 0f
        outMatrix[8] = forward.x; outMatrix[9] = forward.y; outMatrix[10] = forward.z; outMatrix[11] = 0f
        outMatrix[12] = position.x; outMatrix[13] = position.y; outMatrix[14] = position.z; outMatrix[15] = 1f
    }

    fun buildWheelMatrix(
        localOffset: Vec3,
        steerYaw: Float,
        spinAngle: Float,
        parentMatrix: FloatArray,
        outMatrix: FloatArray
    ) {
        val cy = cos(steerYaw); val sy = sin(steerYaw)
        val cx = cos(spinAngle); val sx = sin(spinAngle)

        // Local rotation R_y(steerYaw) * R_x(spinAngle)
        val r00 = cy;       val r01 = sy * sx;  val r02 = sy * cx
        val r10 = 0f;       val r11 = cx;       val r12 = -sx
        val r20 = -sy;      val r21 = cy * sx;  val r22 = cy * cx

        // Multiply parentMatrix * localMatrix
        for (col in 0..2) {
            val lx = when (col) { 0 -> r00; 1 -> r01; else -> r02 }
            val ly = when (col) { 0 -> r10; 1 -> r11; else -> r12 }
            val lz = when (col) { 0 -> r20; 1 -> r21; else -> r22 }
            for (row in 0..2) {
                outMatrix[col * 4 + row] =
                    parentMatrix[0 + row] * lx +
                    parentMatrix[4 + row] * ly +
                    parentMatrix[8 + row] * lz
            }
            outMatrix[col * 4 + 3] = 0f
        }
        for (row in 0..2) {
            outMatrix[12 + row] =
                parentMatrix[0 + row] * localOffset.x +
                parentMatrix[4 + row] * localOffset.y +
                parentMatrix[8 + row] * localOffset.z +
                parentMatrix[12 + row]
        }
        outMatrix[15] = 1f
    }
}
