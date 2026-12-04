package com.example.vehicle

import com.example.rendering.FilamentResourceTracker
import com.example.rendering.MeshBuilder
import com.example.rendering.PbrMaterials
import com.example.track.Vec3
import com.google.android.filament.Engine
import com.google.android.filament.Scene
import kotlin.math.cos
import kotlin.math.sin

/**
 * Minimal Phase 1 placeholder speedform pod & 4 wheel reference hubs.
 * Uses the exact VehicleAttachment interface so Phase 2's GLB car replaces it cleanly.
 */
class PlaceholderVehicleAttachment(
    private val tracker: FilamentResourceTracker,
    private val materials: PbrMaterials
) : VehicleAttachment {

    private var bodyEntity: Int = 0
    private val wheelEntities = IntArray(4)
    private val bodyMatrix = FloatArray(16)
    private val wheelMatrix = FloatArray(16)

    private val wheelOffsets = arrayOf(
        Vec3(-0.88f, 0.34f, 1.38f),  // Front Left
        Vec3(0.88f, 0.34f, 1.38f),   // Front Right
        Vec3(-0.90f, 0.35f, -1.32f), // Rear Left
        Vec3(0.90f, 0.35f, -1.32f)   // Rear Right
    )

    override fun attachToScene(engine: Engine, scene: Scene) {
        // Minimal sleek low-poly aerodynamic speedform chassis pod
        val bodyMesh = MeshBuilder(128)
        // Lower floor / splitter base
        bodyMesh.addBox(
            center = Vec3(0f, 0.42f, 0.05f),
            halfExtents = Vec3(0.92f, 0.22f, 2.05f),
            r = 0.16f, g = 0.22f, b = 0.30f
        )
        // Canopy spine indicator (clearly shows forward direction & yaw)
        bodyMesh.addBox(
            center = Vec3(0f, 0.76f, -0.15f),
            halfExtents = Vec3(0.56f, 0.20f, 0.92f),
            r = 0.22f, g = 0.68f, b = 0.95f
        )
        // Nose aero blade marker
        bodyMesh.addBox(
            center = Vec3(0f, 0.50f, 1.98f),
            halfExtents = Vec3(0.72f, 0.08f, 0.18f),
            r = 0.92f, g = 0.25f, b = 0.22f
        )
        bodyEntity = bodyMesh.buildRenderable(
            engine = engine,
            tracker = tracker,
            materialInstance = materials.vehicleBodyInstance,
            castShadows = true,
            receiveShadows = true
        )
        scene.addEntity(bodyEntity)

        // Minimal wheel reference markers so steering input is visible during Phase 1 testing
        for (i in 0 until 4) {
            val wMesh = MeshBuilder(48)
            wMesh.addBox(
                center = Vec3.ZERO,
                halfExtents = Vec3(0.16f, 0.34f, 0.34f),
                r = 0.12f, g = 0.13f, b = 0.15f
            )
            // Rim spoke cross to visualize wheel spin
            wMesh.addBox(
                center = Vec3.ZERO,
                halfExtents = Vec3(0.17f, 0.18f, 0.07f),
                r = 0.75f, g = 0.80f, b = 0.86f
            )
            wheelEntities[i] = wMesh.buildRenderable(
                engine = engine,
                tracker = tracker,
                materialInstance = materials.vehicleTrimInstance,
                castShadows = true,
                receiveShadows = true
            )
            scene.addEntity(wheelEntities[i])
        }
    }

    override fun updateFromTelemetry(engine: Engine, state: VehicleState) {
        if (bodyEntity == 0) return
        val tm = engine.transformManager

        // Apply subtle pitch & roll onto road-aligned basis
        val cp = cos(state.pitchRadians); val sp = sin(state.pitchRadians)
        val cr = cos(state.rollRadians); val sr = sin(state.rollRadians)

        val pitchedForward = (state.forward * cp + state.up * sp).normalized()
        val pitchedUp = (state.up * cp - state.forward * sp).normalized()
        val rolledRight = (state.right * cr + pitchedUp * sr).normalized()
        val finalUp = rolledRight.cross(pitchedForward).normalized()

        VehicleTransformMath.buildBasisMatrix(
            position = state.position,
            right = rolledRight,
            up = finalUp,
            forward = pitchedForward,
            outMatrix = bodyMatrix
        )
        val bodyInst = tm.getInstance(bodyEntity)
        if (bodyInst != 0) {
            tm.setTransform(bodyInst, bodyMatrix)
        }

        val maxSteerRad = 0.44f
        val steerRad = state.steeringNormalized * maxSteerRad
        for (i in 0 until 4) {
            val wEntity = wheelEntities[i]
            if (wEntity == 0) continue
            val isFront = i < 2
            VehicleTransformMath.buildWheelMatrix(
                localOffset = wheelOffsets[i],
                steerYaw = if (isFront) steerRad else 0f,
                spinAngle = state.wheelSpinRadians,
                parentMatrix = bodyMatrix,
                outMatrix = wheelMatrix
            )
            val wInst = tm.getInstance(wEntity)
            if (wInst != 0) {
                tm.setTransform(wInst, wheelMatrix)
            }
        }
    }

    override fun getCameraTargetPosition(state: VehicleState): Vec3 {
        return state.position + state.up * 1.15f
    }

    override fun detachFromScene(engine: Engine, scene: Scene) {
        if (bodyEntity != 0) scene.removeEntity(bodyEntity)
        wheelEntities.forEach { if (it != 0) scene.removeEntity(it) }
    }
}
