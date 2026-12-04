package com.example.vehicle

import android.opengl.Matrix
import com.example.environment.ExternalModelManager
import com.example.track.Vec3
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Scene
import com.google.android.filament.gltfio.FilamentAsset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Integrates the CC BY 4.0 "2020 Lamborghini Sián FKP 37 [Texture Reupload]" GLB hero car
 * into the Filament racing pipeline via ExternalModelManager / gltfio.
 *
 * Drives full vehicle pose (including suspension pitch/roll around the contact patch),
 * 4 spinning wheels & carbon-ceramic brake discs, front wheel/disc/caliper steering lock,
 * active hydraulic Rear Autospoiler, interior Steering Wheel rotation, and dynamic
 * brake/reverse tail light emission directly from VehicleState telemetry.
 */
class GlbVehicleAttachment(
    private val externalModels: ExternalModelManager,
    private val assetPath: String = HERO_ASSET_PATH,
    private val preparedBuffer: ExternalModelManager.PreparedHeroGlbBuffer? = null
) : VehicleAttachment {

    companion object {
        const val HERO_ASSET_PATH = "vehicles/lamborghini_sian_fkp37.glb"
        private const val MAX_FRONT_STEER_RAD = 0.42f // ~24 deg physical front lock
        private const val STEERING_WHEEL_MAX_RAD = 1.92f // ~110 deg matching HUD wheel
    }

    private data class MeshPivot(val x: Float, val y: Float, val z: Float)

    private data class AnimatedPart(
        val entity: Int,
        val baseMatrix: FloatArray,
        val pivot: MeshPivot
    )

    private var heroAsset: FilamentAsset? = null
    private var attachedToScene = false

    private val wheelParts = mutableListOf<WheelNode>()
    private val frontCaliperParts = mutableListOf<CaliperNode>()
    private var autospoilerPart: AnimatedPart? = null
    private var steeringWheelPart: AnimatedPart? = null

    private val brakeLightMaterials = mutableListOf<MaterialInstance>()
    private val reverseLightMaterials = mutableListOf<MaterialInstance>()

    private val rootMatrix = FloatArray(16)
    private val scratchAnim = FloatArray(16)
    private val scratchFinal = FloatArray(16)

    private var spoilerLift = 0f
    private var spoilerTilt = 0f
    private var lastBrakingState: Boolean? = null
    private var lastReversingState: Boolean? = null
    private var lastSubNodesApplied = false
    private var lastSteerDeg = Float.NaN
    private var lastSpinDeg = Float.NaN
    private var lastSpoilerLift = Float.NaN
    private var lastSpoilerTilt = Float.NaN

    private data class WheelNode(
        val part: AnimatedPart,
        val isSteerableFront: Boolean
    )

    private data class CaliperNode(
        val part: AnimatedPart,
        val pairedHubPivot: MeshPivot
    )

    override fun attachToScene(engine: Engine, scene: Scene) {
        if (heroAsset != null) return
        val asset = (preparedBuffer?.let {
            externalModels.uploadPreparedHeroAsset(it, scene, addToSceneInitially = true)
        } ?: externalModels.loadHeroAsset(
            assetPath = assetPath,
            scene = scene,
            addToSceneInitially = true
        )) ?: return

        heroAsset = asset
        attachedToScene = true

        val rm = engine.renderableManager
        val tm = engine.transformManager

        // Configure shadows and collect dynamic brake/reverse light MaterialInstances
        val brakeSet = LinkedHashSet<MaterialInstance>()
        val reverseSet = LinkedHashSet<MaterialInstance>()
        for (entity in asset.entities) {
            val rInst = rm.getInstance(entity)
            if (rInst != 0) {
                var isGlass = false
                val primCount = rm.getPrimitiveCount(rInst)
                for (p in 0 until primCount) {
                    val mi = rm.getMaterialInstanceAt(rInst, p)
                    val matName = mi.name
                    if (matName.contains("Glass", ignoreCase = true)) {
                        isGlass = true
                    }
                    when (matName) {
                        "Brake_Lights" -> brakeSet.add(mi)
                        "Reverse_Lights" -> reverseSet.add(mi)
                    }
                }
                rm.setCastShadows(rInst, !isGlass)
                rm.setReceiveShadows(rInst, true)
            }
        }
        brakeLightMaterials.addAll(brakeSet)
        reverseLightMaterials.addAll(reverseSet)

        fun resolvePart(nodeName: String, fallbackPivot: MeshPivot): AnimatedPart? {
            val entity = asset.getFirstEntityByName(nodeName)
            if (entity == 0) return null
            val tInst = tm.getInstance(entity)
            if (tInst == 0) return null

            val base = FloatArray(16)
            tm.getTransform(tInst, base)

            val computedPivot = computeChildrenVertexCenter(engine, entity) ?: fallbackPivot
            return AnimatedPart(entity = entity, baseMatrix = base, pivot = computedPivot)
        }

        // Front Left & Right wheels + discs
        val flWheel = resolvePart("Front Left Wheel", MeshPivot(0.7945f, -1.2332f, 0.3028f))
        val frWheel = resolvePart("Front Right Wheel", MeshPivot(-0.7945f, -1.2332f, 0.3028f))
        flWheel?.let { wheelParts.add(WheelNode(it, isSteerableFront = true)) }
        frWheel?.let { wheelParts.add(WheelNode(it, isSteerableFront = true)) }

        resolvePart("Front Left Inner Brake Disc", MeshPivot(0.7267f, -1.2332f, 0.3021f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = true)) }
        resolvePart("Front Right Inner Brake Disc", MeshPivot(-0.7267f, -1.2332f, 0.3021f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = true)) }

        // Front brake calipers steer around their paired wheel's kingpin hub
        resolvePart("Front Left Brake Caliper", MeshPivot(0.7460f, -1.0790f, 0.3000f))
            ?.let { cal ->
                frontCaliperParts.add(CaliperNode(cal, flWheel?.pivot ?: MeshPivot(0.7945f, -1.2332f, 0.3028f)))
            }
        resolvePart("Front Right Brake Caliper", MeshPivot(-0.7460f, -1.0790f, 0.3000f))
            ?.let { cal ->
                frontCaliperParts.add(CaliperNode(cal, frWheel?.pivot ?: MeshPivot(-0.7945f, -1.2332f, 0.3028f)))
            }

        // Rear Left & Right wheels + discs (Note GLB naming swaps .001)
        resolvePart("Rear Left Wheel", MeshPivot(0.7696f, 1.1691f, 0.3190f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = false)) }
        resolvePart("Rear Right Wheel", MeshPivot(-0.7696f, 1.1691f, 0.3190f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = false)) }
        resolvePart("Rear Left Inner Brake Disc.001", MeshPivot(0.7578f, 1.1681f, 0.3187f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = false)) }
        resolvePart("Rear Left Inner Brake Disc", MeshPivot(-0.7329f, 1.1681f, 0.3187f))
            ?.let { wheelParts.add(WheelNode(it, isSteerableFront = false)) }

        // Active aerodynamic Rear Autospoiler hinge near leading edge (x=0, y=1.56, z=0.71)
        val spoilerEntity = asset.getFirstEntityByName("Rear Autospoiler")
        if (spoilerEntity != 0) {
            val tInst = tm.getInstance(spoilerEntity)
            if (tInst != 0) {
                val base = FloatArray(16)
                tm.getTransform(tInst, base)
                autospoilerPart = AnimatedPart(
                    entity = spoilerEntity,
                    baseMatrix = base,
                    pivot = MeshPivot(0f, 1.56f, 0.71f)
                )
            }
        }

        // Interior Steering Wheel
        steeringWheelPart = resolvePart("Steering Wheel", MeshPivot(0.3291f, -0.4624f, 0.6525f))
    }

    override fun updateFromTelemetry(engine: Engine, state: VehicleState) {
        updateFromTelemetry(engine, state, 1f / 60f)
    }

    override fun updateFromTelemetry(engine: Engine, state: VehicleState, dtSeconds: Float) {
        val asset = heroAsset ?: return
        val tm = engine.transformManager
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)

        // 1. Build RIGHT-HANDED chassis world matrix (det = +1).
        // Because the GLB's internal root transform (Sketchfab_model * fbx * child base matrices)
        // maps local vertex coords into +X = left, +Y = up, +Z = forward at 1.0x scale:
        // Left axis at yaw=0 is (+1, 0, 0) = up.cross(forward).
        val baseUp = state.up.normalized()
        val baseFwd = state.forward.normalized()
        val baseLeft = baseUp.cross(baseFwd).normalized()

        // Apply suspension longitudinal pitch (dive/squat) & lateral roll
        val cosP = cos(state.pitchRadians)
        val sinP = sin(state.pitchRadians)
        val pitchedFwd = (baseFwd * cosP + baseUp * sinP).normalized()
        val pitchedUp = pitchedFwd.cross(baseLeft).normalized()

        val cosR = cos(state.rollRadians)
        val sinR = sin(state.rollRadians)
        val rolledLeft = (baseLeft * cosR - pitchedUp * sinR).normalized()
        val finalUp = pitchedFwd.cross(rolledLeft).normalized()

        VehicleTransformMath.buildBasisMatrix(
            position = state.position,
            right = rolledLeft, // Column 0 (+X = car LEFT, keeping det = +1!)
            up = finalUp,
            forward = pitchedFwd,
            outMatrix = rootMatrix
        )
        // 2..5: Update wheels, calipers, active spoiler & steering wheel in a single batched transaction
        val steerAngleDeg = (-state.steeringNormalized * MAX_FRONT_STEER_RAD) * RAD_TO_DEG
        val spinAngleDeg = state.wheelSpinRadians * RAD_TO_DEG
        val wheelDirty = !lastSubNodesApplied ||
            abs(steerAngleDeg - lastSteerDeg) > 0.02f ||
            abs(spinAngleDeg - lastSpinDeg) > 0.05f
        val steerDirty = !lastSubNodesApplied || abs(steerAngleDeg - lastSteerDeg) > 0.02f

        val isBrakingFast = (state.frontBrakeInput > 0.1f || state.rearBrakeInput > 0.1f) && state.speedKmh > 40f
        val isHighSpeed = state.speedKmh >= 95f
        val targetLift = when {
            isBrakingFast -> 0.082f
            isHighSpeed -> 0.064f
            else -> 0.0f
        }
        val targetTiltDeg = when {
            isBrakingFast -> 15.5f
            isHighSpeed -> 5.5f
            else -> 0.0f
        }
        val spAlpha = 1f - exp(-7.5f * dt)
        spoilerLift += (targetLift - spoilerLift) * spAlpha
        spoilerTilt += (targetTiltDeg - spoilerTilt) * spAlpha
        val spoilerDirty = !lastSubNodesApplied ||
            abs(spoilerLift - lastSpoilerLift) > 0.0005f ||
            abs(spoilerTilt - lastSpoilerTilt) > 0.02f

        tm.openLocalTransformTransaction()
        try {
            val rootInst = tm.getInstance(asset.root)
            if (rootInst != 0) {
                tm.setTransform(rootInst, rootMatrix)
            }

            if (wheelDirty) {
                for (wheel in wheelParts) {
                    val tInst = tm.getInstance(wheel.part.entity)
                    if (tInst == 0) continue

                    val p = wheel.part.pivot
                    Matrix.setIdentityM(scratchAnim, 0)
                    Matrix.translateM(scratchAnim, 0, p.x, p.y, p.z)
                    if (wheel.isSteerableFront) {
                        Matrix.rotateM(scratchAnim, 0, steerAngleDeg, 0f, 0f, 1f)
                    }
                    Matrix.rotateM(scratchAnim, 0, spinAngleDeg, 1f, 0f, 0f)
                    Matrix.translateM(scratchAnim, 0, -p.x, -p.y, -p.z)

                    Matrix.multiplyMM(scratchFinal, 0, wheel.part.baseMatrix, 0, scratchAnim, 0)
                    tm.setTransform(tInst, scratchFinal)
                }
                lastSpinDeg = spinAngleDeg
            }

            if (steerDirty) {
                for (cal in frontCaliperParts) {
                    val tInst = tm.getInstance(cal.part.entity)
                    if (tInst == 0) continue

                    val p = cal.pairedHubPivot
                    Matrix.setIdentityM(scratchAnim, 0)
                    Matrix.translateM(scratchAnim, 0, p.x, p.y, p.z)
                    Matrix.rotateM(scratchAnim, 0, steerAngleDeg, 0f, 0f, 1f)
                    Matrix.translateM(scratchAnim, 0, -p.x, -p.y, -p.z)

                    Matrix.multiplyMM(scratchFinal, 0, cal.part.baseMatrix, 0, scratchAnim, 0)
                    tm.setTransform(tInst, scratchFinal)
                }

                steeringWheelPart?.let { sw ->
                    val tInst = tm.getInstance(sw.entity)
                    if (tInst != 0) {
                        val p = sw.pivot
                        val wheelDeg = (-state.steeringNormalized * STEERING_WHEEL_MAX_RAD) * RAD_TO_DEG
                        Matrix.setIdentityM(scratchAnim, 0)
                        Matrix.translateM(scratchAnim, 0, p.x, p.y, p.z)
                        Matrix.rotateM(scratchAnim, 0, wheelDeg, 0f, 0.894427f, 0.447214f)
                        Matrix.translateM(scratchAnim, 0, -p.x, -p.y, -p.z)

                        Matrix.multiplyMM(scratchFinal, 0, sw.baseMatrix, 0, scratchAnim, 0)
                        tm.setTransform(tInst, scratchFinal)
                    }
                }
                lastSteerDeg = steerAngleDeg
            }

            if (spoilerDirty) {
                autospoilerPart?.let { sp ->
                    val tInst = tm.getInstance(sp.entity)
                    if (tInst != 0) {
                        val p = sp.pivot
                        Matrix.setIdentityM(scratchAnim, 0)
                        Matrix.translateM(scratchAnim, 0, p.x, p.y, p.z + spoilerLift)
                        Matrix.rotateM(scratchAnim, 0, spoilerTilt, 1f, 0f, 0f)
                        Matrix.translateM(scratchAnim, 0, -p.x, -p.y, -p.z)

                        Matrix.multiplyMM(scratchFinal, 0, sp.baseMatrix, 0, scratchAnim, 0)
                        tm.setTransform(tInst, scratchFinal)
                    }
                }
                lastSpoilerLift = spoilerLift
                lastSpoilerTilt = spoilerTilt
            }
            lastSubNodesApplied = true
        } finally {
            tm.commitLocalTransformTransaction()
        }

        // 6. Dynamic Brake & Reverse Light Emissive Response (only upload on state change)
        val braking = state.frontBrakeInput > 0.1f || state.rearBrakeInput > 0.1f
        if (braking != lastBrakingState) {
            lastBrakingState = braking
            val brakeFactor = if (braking) 1.0f else 0.18f
            for (mi in brakeLightMaterials) {
                if (mi.material.hasParameter("emissiveFactor")) {
                    mi.setParameter("emissiveFactor", brakeFactor, brakeFactor * 0.08f, brakeFactor * 0.08f)
                }
            }
        }

        val reversing = state.isReversing || state.reverseInput > 0.1f
        if (reversing != lastReversingState) {
            lastReversingState = reversing
            val revFactor = if (reversing) 1.0f else 0.04f
            for (mi in reverseLightMaterials) {
                if (mi.material.hasParameter("emissiveFactor")) {
                    mi.setParameter("emissiveFactor", revFactor, revFactor, revFactor)
                }
            }
        }
    }

    override fun getCameraTargetPosition(state: VehicleState): Vec3 =
        state.position + state.up * 1.02f

    override fun detachFromScene(engine: Engine, scene: Scene) {
        val asset = heroAsset ?: return
        if (attachedToScene) {
            scene.removeEntities(asset.entities)
            attachedToScene = false
        }
        wheelParts.clear()
        frontCaliperParts.clear()
        autospoilerPart = null
        steeringWheelPart = null
        brakeLightMaterials.clear()
        reverseLightMaterials.clear()
        lastBrakingState = null
        lastReversingState = null
        lastSubNodesApplied = false
        heroAsset = null
    }

    private fun computeChildrenVertexCenter(engine: Engine, parentEntity: Int): MeshPivot? {
        val tm = engine.transformManager
        val rm = engine.renderableManager
        val parentInst = tm.getInstance(parentEntity)
        if (parentInst == 0) return null

        val childCount = tm.getChildCount(parentInst)
        if (childCount <= 0) return null

        val children = IntArray(childCount)
        tm.getChildren(parentInst, children)

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var foundAny = false
        val box = Box()

        for (childEntity in children) {
            val rInst = rm.getInstance(childEntity)
            if (rInst == 0) continue
            rm.getAxisAlignedBoundingBox(rInst, box)
            val c = box.center
            val h = box.halfExtent
            if (abs(h[0]) > 1e-6f || abs(h[1]) > 1e-6f || abs(h[2]) > 1e-6f) {
                minX = minOf(minX, c[0] - h[0])
                minY = minOf(minY, c[1] - h[1])
                minZ = minOf(minZ, c[2] - h[2])
                maxX = maxOf(maxX, c[0] + h[0])
                maxY = maxOf(maxY, c[1] + h[1])
                maxZ = maxOf(maxZ, c[2] + h[2])
                foundAny = true
            }
        }

        if (!foundAny) return null
        return MeshPivot(
            x = (minX + maxX) * 0.5f,
            y = (minY + maxY) * 0.5f,
            z = (minZ + maxZ) * 0.5f
        )
    }
}

private const val RAD_TO_DEG = (180.0 / Math.PI).toFloat()
