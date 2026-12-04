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
 * Fallback sculpted low-poly aerodynamic hypercar & 4 animated spoked wheels.
 * Used when an optional external hero GLB is absent, implementing the exact [VehicleAttachment]
 * contract with zero heap allocations per frame.
 */
class PlaceholderVehicleAttachment(
    private val tracker: FilamentResourceTracker,
    private val materials: PbrMaterials
) : VehicleAttachment {

    private var bodyEntity: Int = 0
    private var trimEntity: Int = 0
    private var tailLightEntity: Int = 0
    private val wheelEntities = IntArray(4)

    private val bodyMatrix = FloatArray(16)
    private val wheelMatrix = FloatArray(16)
    private var lastBraking: Boolean? = null

    private val wheelOffsets = arrayOf(
        Vec3(-0.88f, 0.34f, 1.38f),  // Front Left
        Vec3(0.88f, 0.34f, 1.38f),   // Front Right
        Vec3(-0.90f, 0.35f, -1.32f), // Rear Left
        Vec3(0.90f, 0.35f, -1.32f)   // Rear Right
    )

    override fun attachToScene(engine: Engine, scene: Scene) {
        if (bodyEntity != 0) return

        // Sculpted metallic hypercar bodywork
        val bodyMesh = MeshBuilder(256)
        // Lower chassis tub
        bodyMesh.addBox(
            center = Vec3(0f, 0.38f, 0.04f),
            halfExtents = Vec3(0.94f, 0.19f, 2.08f),
            r = 0.14f, g = 0.24f, b = 0.36f
        )
        // Wedge front nose hood
        bodyMesh.addBox(
            center = Vec3(0f, 0.48f, 1.25f),
            halfExtents = Vec3(0.82f, 0.14f, 0.85f),
            r = 0.16f, g = 0.30f, b = 0.45f
        )
        // Side aero haunches (Left / Right)
        bodyMesh.addBox(
            center = Vec3(-0.82f, 0.56f, -0.38f),
            halfExtents = Vec3(0.20f, 0.17f, 1.10f),
            r = 0.15f, g = 0.27f, b = 0.41f
        )
        bodyMesh.addBox(
            center = Vec3(0.82f, 0.56f, -0.38f),
            halfExtents = Vec3(0.20f, 0.17f, 1.10f),
            r = 0.15f, g = 0.27f, b = 0.41f
        )
        // Rear engine deck & louvre spine
        bodyMesh.addBox(
            center = Vec3(0f, 0.64f, -1.05f),
            halfExtents = Vec3(0.62f, 0.16f, 0.85f),
            r = 0.12f, g = 0.20f, b = 0.30f
        )
        bodyEntity = bodyMesh.buildRenderable(
            engine = engine,
            tracker = tracker,
            materialInstance = materials.vehicleBodyInstance,
            castShadows = true,
            receiveShadows = true
        )
        scene.addEntity(bodyEntity)

        // Carbon trim: cockpit glass canopy, front splitter, rear wing & diffuser
        val trimMesh = MeshBuilder(256)
        // Teardrop canopy
        trimMesh.addBox(
            center = Vec3(0f, 0.82f, -0.05f),
            halfExtents = Vec3(0.56f, 0.19f, 0.88f),
            r = 0.08f, g = 0.12f, b = 0.18f
        )
        // Front carbon aero splitter
        trimMesh.addBox(
            center = Vec3(0f, 0.20f, 2.02f),
            halfExtents = Vec3(0.95f, 0.04f, 0.22f),
            r = 0.12f, g = 0.13f, b = 0.15f
        )
        // Rear wing uprights + main plane
        trimMesh.addBox(
            center = Vec3(-0.48f, 0.90f, -1.86f),
            halfExtents = Vec3(0.04f, 0.18f, 0.12f),
            r = 0.12f, g = 0.13f, b = 0.15f
        )
        trimMesh.addBox(
            center = Vec3(0.48f, 0.90f, -1.86f),
            halfExtents = Vec3(0.04f, 0.18f, 0.12f),
            r = 0.12f, g = 0.13f, b = 0.15f
        )
        trimMesh.addBox(
            center = Vec3(0f, 1.08f, -1.90f),
            halfExtents = Vec3(0.94f, 0.035f, 0.20f),
            r = 0.14f, g = 0.16f, b = 0.20f
        )
        // Racing accent pinstripe
        trimMesh.addBox(
            center = Vec3(0f, 0.64f, 1.80f),
            halfExtents = Vec3(0.14f, 0.02f, 0.35f),
            r = 0.22f, g = 0.75f, b = 0.98f
        )
        trimEntity = trimMesh.buildRenderable(
            engine = engine,
            tracker = tracker,
            materialInstance = materials.vehicleTrimInstance,
            castShadows = true,
            receiveShadows = true
        )
        scene.addEntity(trimEntity)

        // Emissive rear tail/brake light blades
        val tailMesh = MeshBuilder(64)
        tailMesh.addBox(
            center = Vec3(-0.62f, 0.62f, -2.06f),
            halfExtents = Vec3(0.26f, 0.045f, 0.03f),
            r = 1f, g = 0.15f, b = 0.12f
        )
        tailMesh.addBox(
            center = Vec3(0.62f, 0.62f, -2.06f),
            halfExtents = Vec3(0.26f, 0.045f, 0.03f),
            r = 1f, g = 0.15f, b = 0.12f
        )
        tailLightEntity = tailMesh.buildRenderable(
            engine = engine,
            tracker = tracker,
            materialInstance = materials.startLightRedInstance,
            castShadows = false,
            receiveShadows = false
        )
        scene.addEntity(tailLightEntity)

        // 4 Wheel assemblies with rim cross spokes for spin visibility
        for (i in 0 until 4) {
            val wMesh = MeshBuilder(64)
            wMesh.addBox(
                center = Vec3.ZERO,
                halfExtents = Vec3(0.16f, 0.34f, 0.34f),
                r = 0.10f, g = 0.11f, b = 0.13f
            )
            wMesh.addBox(
                center = Vec3.ZERO,
                halfExtents = Vec3(0.17f, 0.20f, 0.06f),
                r = 0.78f, g = 0.83f, b = 0.90f
            )
            wMesh.addBox(
                center = Vec3.ZERO,
                halfExtents = Vec3(0.17f, 0.06f, 0.20f),
                r = 0.78f, g = 0.83f, b = 0.90f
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

        val cp = cos(state.pitchRadians); val sp = sin(state.pitchRadians)
        val cr = cos(state.rollRadians); val sr = sin(state.rollRadians)

        // Zero-alloc basis math
        val fx = state.forward.x; val fy = state.forward.y; val fz = state.forward.z
        val ux = state.up.x; val uy = state.up.y; val uz = state.up.z
        val rx = state.right.x; val ry = state.right.y; val rz = state.right.z

        var pfx = fx * cp + ux * sp
        var pfy = fy * cp + uy * sp
        var pfz = fz * cp + uz * sp
        val pfLen = kotlin.math.sqrt(pfx * pfx + pfy * pfy + pfz * pfz).coerceAtLeast(1e-6f)
        pfx /= pfLen; pfy /= pfLen; pfz /= pfLen

        var pux = ux * cp - fx * sp
        var puy = uy * cp - fy * sp
        var puz = uz * cp - fz * sp
        val puLen = kotlin.math.sqrt(pux * pux + puy * puy + puz * puz).coerceAtLeast(1e-6f)
        pux /= puLen; puy /= puLen; puz /= puLen

        var rrx = rx * cr + pux * sr
        var rry = ry * cr + puy * sr
        var rrz = rz * cr + puz * sr
        val rrLen = kotlin.math.sqrt(rrx * rrx + rry * rry + rrz * rrz).coerceAtLeast(1e-6f)
        rrx /= rrLen; rry /= rrLen; rrz /= rrLen

        var fux = rry * pfz - rrz * pfy
        var fuy = rrz * pfx - rrx * pfz
        var fuz = rrx * pfy - rry * pfx
        val fuLen = kotlin.math.sqrt(fux * fux + fuy * fuy + fuz * fuz).coerceAtLeast(1e-6f)
        fux /= fuLen; fuy /= fuLen; fuz /= fuLen

        bodyMatrix[0] = rrx; bodyMatrix[1] = rry; bodyMatrix[2] = rrz; bodyMatrix[3] = 0f
        bodyMatrix[4] = fux; bodyMatrix[5] = fuy; bodyMatrix[6] = fuz; bodyMatrix[7] = 0f
        bodyMatrix[8] = pfx; bodyMatrix[9] = pfy; bodyMatrix[10] = pfz; bodyMatrix[11] = 0f
        bodyMatrix[12] = state.position.x; bodyMatrix[13] = state.position.y; bodyMatrix[14] = state.position.z; bodyMatrix[15] = 1f

        tm.openLocalTransformTransaction()
        try {
            tm.getInstance(bodyEntity).takeIf { it != 0 }?.let { tm.setTransform(it, bodyMatrix) }
            tm.getInstance(trimEntity).takeIf { it != 0 }?.let { tm.setTransform(it, bodyMatrix) }
            tm.getInstance(tailLightEntity).takeIf { it != 0 }?.let { tm.setTransform(it, bodyMatrix) }

            val steerRad = state.steeringNormalized * 0.44f
            for (i in 0 until 4) {
                val wEntity = wheelEntities[i]
                if (wEntity == 0) continue
                VehicleTransformMath.buildWheelMatrix(
                    localOffset = wheelOffsets[i],
                    steerYaw = if (i < 2) steerRad else 0f,
                    spinAngle = state.wheelSpinRadians,
                    parentMatrix = bodyMatrix,
                    outMatrix = wheelMatrix
                )
                tm.getInstance(wEntity).takeIf { it != 0 }?.let { tm.setTransform(it, wheelMatrix) }
            }
        } finally {
            tm.commitLocalTransformTransaction()
        }

        val braking = state.frontBrakeInput > 0.1f || state.rearBrakeInput > 0.1f
        if (braking != lastBraking) {
            lastBraking = braking
            val red = if (braking) 1.0f else 0.35f
            materials.startLightRedInstance.setParameter("emissiveColor", red, 0.06f, 0.05f)
        }
    }

    override fun getCameraTargetPosition(state: VehicleState): Vec3 =
        state.position + state.up * 1.15f

    override fun detachFromScene(engine: Engine, scene: Scene) {
        if (bodyEntity != 0) scene.removeEntity(bodyEntity)
        if (trimEntity != 0) scene.removeEntity(trimEntity)
        if (tailLightEntity != 0) scene.removeEntity(tailLightEntity)
        wheelEntities.forEach { if (it != 0) scene.removeEntity(it) }
        bodyEntity = 0
        trimEntity = 0
        tailLightEntity = 0
    }
}
