package com.example.rendering

import com.example.track.Vec3
import com.example.vehicle.VehicleState
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.VertexBuffer
import com.google.android.filament.filamat.MaterialBuilder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Zero-allocation dynamic VFX renderer for:
 * 1. Persistent tire skid marks on asphalt (braking lockups & cornering drifts) and dark ruts on gravel.
 * 2. Pooled 3D volumetric tire smoke & off-track dust puffs billowing behind rear wheels.
 *
 * Pre-allocates fixed GPU vertex/index buffers once at init and updates slices in place.
 */
class TireEffectsManager(
    private val engine: Engine,
    private val scene: Scene,
    private val tracker: FilamentResourceTracker
) {
    companion object {
        private const val MAX_SKID_QUADS = 220
        private const val SKID_VERTS = MAX_SKID_QUADS * 4
        private const val SKID_INDICES = MAX_SKID_QUADS * 6
        private const val SKID_STRIDE_BYTES = 16 // FLOAT3 position + UBYTE4 color

        private const val MAX_SMOKE_PUFFS = 28
        private const val SMOKE_VERTS = MAX_SMOKE_PUFFS * 8 // 2 crossed quads per puff
        private const val SMOKE_INDICES = MAX_SMOKE_PUFFS * 12
        private const val SMOKE_STRIDE_BYTES = 16
    }

    private val skidMaterial: Material
    private val skidMatInstance: MaterialInstance
    private val skidVb: VertexBuffer
    private val skidIb: IndexBuffer
    private val skidCpuBuf: ByteBuffer = ByteBuffer.allocateDirect(SKID_VERTS * SKID_STRIDE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val skidEntity: Int

    private val smokeMaterial: Material
    private val smokeMatInstance: MaterialInstance
    private val smokeVb: VertexBuffer
    private val smokeIb: IndexBuffer
    private val smokeCpuBuf: ByteBuffer = ByteBuffer.allocateDirect(SMOKE_VERTS * SMOKE_STRIDE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val smokeEntity: Int

    private var skidHead = 0
    private var skidCount = 0
    private var lastLeftMarkValid = false
    private var lastRightMarkValid = false
    private var prevLx = 0f; private var prevLy = 0f; private var prevLz = 0f
    private var prevRx = 0f; private var prevRy = 0f; private var prevRz = 0f

    // Fixed ring pool for smoke/dust particles
    private val puffActive = BooleanArray(MAX_SMOKE_PUFFS)
    private val puffAge = FloatArray(MAX_SMOKE_PUFFS)
    private val puffLife = FloatArray(MAX_SMOKE_PUFFS)
    private val puffX = FloatArray(MAX_SMOKE_PUFFS)
    private val puffY = FloatArray(MAX_SMOKE_PUFFS)
    private val puffZ = FloatArray(MAX_SMOKE_PUFFS)
    private val puffVx = FloatArray(MAX_SMOKE_PUFFS)
    private val puffVy = FloatArray(MAX_SMOKE_PUFFS)
    private val puffVz = FloatArray(MAX_SMOKE_PUFFS)
    private val puffStartRadius = FloatArray(MAX_SMOKE_PUFFS)
    private val puffColorR = FloatArray(MAX_SMOKE_PUFFS)
    private val puffColorG = FloatArray(MAX_SMOKE_PUFFS)
    private val puffColorB = FloatArray(MAX_SMOKE_PUFFS)
    private var puffSpawnCursor = 0
    private var puffSpawnCooldown = 0f
    private var effectsEnabled = true

    init {
        MaterialBuilder.init()
        try {
            val vfxShader = """
                void material(inout MaterialInputs material) {
                    prepareMaterial(material);
                    vec4 col = getColor();
                    material.baseColor = col;
                }
            """.trimIndent()
            val skidPkg = MaterialBuilder()
                .platform(MaterialBuilder.Platform.MOBILE)
                .name("TireSkidVfx")
                .shading(MaterialBuilder.Shading.UNLIT)
                .blending(MaterialBuilder.BlendingMode.TRANSPARENT)
                .depthWrite(false)
                .doubleSided(true)
                .require(MaterialBuilder.VertexAttribute.COLOR)
                .material(vfxShader)
                .build()
            check(skidPkg.isValid) { "Failed to compile TireSkidVfx material" }
            val skidBuf = skidPkg.buffer
            skidMaterial = Material.Builder().payload(skidBuf, skidBuf.remaining()).build(engine)
            tracker.track(skidMaterial)
            skidMatInstance = tracker.track(skidMaterial.createInstance())

            val smokePkg = MaterialBuilder()
                .platform(MaterialBuilder.Platform.MOBILE)
                .name("TireSmokeVfx")
                .shading(MaterialBuilder.Shading.UNLIT)
                .blending(MaterialBuilder.BlendingMode.TRANSPARENT)
                .depthWrite(false)
                .doubleSided(true)
                .require(MaterialBuilder.VertexAttribute.COLOR)
                .material(vfxShader)
                .build()
            check(smokePkg.isValid) { "Failed to compile TireSmokeVfx material" }
            val smokeBuf = smokePkg.buffer
            smokeMaterial = Material.Builder().payload(smokeBuf, smokeBuf.remaining()).build(engine)
            tracker.track(smokeMaterial)
            smokeMatInstance = tracker.track(smokeMaterial.createInstance())
        } finally {
            MaterialBuilder.shutdown()
        }

        // Initialize empty skid mark VB/IB
        skidVb = VertexBuffer.Builder()
            .vertexCount(SKID_VERTS)
            .bufferCount(1)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, SKID_STRIDE_BYTES)
            .attribute(VertexBuffer.VertexAttribute.COLOR, 0, VertexBuffer.AttributeType.UBYTE4, 12, SKID_STRIDE_BYTES)
            .normalized(VertexBuffer.VertexAttribute.COLOR)
            .build(engine)
        tracker.track(skidVb)

        skidIb = IndexBuffer.Builder()
            .indexCount(SKID_INDICES)
            .bufferType(IndexBuffer.Builder.IndexType.USHORT)
            .build(engine)
        tracker.track(skidIb)
        val skidIndices = ByteBuffer.allocateDirect(SKID_INDICES * 2).order(ByteOrder.nativeOrder())
        for (q in 0 until MAX_SKID_QUADS) {
            val b = q * 4
            skidIndices.putShort(b.toShort())
            skidIndices.putShort((b + 1).toShort())
            skidIndices.putShort((b + 2).toShort())
            skidIndices.putShort(b.toShort())
            skidIndices.putShort((b + 2).toShort())
            skidIndices.putShort((b + 3).toShort())
        }
        skidIndices.flip()
        skidIb.setBuffer(engine, skidIndices)
        clearSkids()

        skidEntity = EntityManager.get().create()
        tracker.trackEntity(skidEntity)
        RenderableManager.Builder(1)
            .boundingBox(Box(0f, 10f, 0f, 900f, 200f, 900f))
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, skidVb, skidIb, 0, SKID_INDICES)
            .material(0, skidMatInstance)
            .castShadows(false)
            .receiveShadows(false)
            .culling(false)
            .priority(5)
            .build(engine, skidEntity)
        scene.addEntity(skidEntity)

        // Initialize empty smoke puff VB/IB
        smokeVb = VertexBuffer.Builder()
            .vertexCount(SMOKE_VERTS)
            .bufferCount(1)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, SMOKE_STRIDE_BYTES)
            .attribute(VertexBuffer.VertexAttribute.COLOR, 0, VertexBuffer.AttributeType.UBYTE4, 12, SMOKE_STRIDE_BYTES)
            .normalized(VertexBuffer.VertexAttribute.COLOR)
            .build(engine)
        tracker.track(smokeVb)

        smokeIb = IndexBuffer.Builder()
            .indexCount(SMOKE_INDICES)
            .bufferType(IndexBuffer.Builder.IndexType.USHORT)
            .build(engine)
        tracker.track(smokeIb)
        val smokeIndices = ByteBuffer.allocateDirect(SMOKE_INDICES * 2).order(ByteOrder.nativeOrder())
        for (q in 0 until MAX_SMOKE_PUFFS * 2) {
            val b = q * 4
            smokeIndices.putShort(b.toShort())
            smokeIndices.putShort((b + 1).toShort())
            smokeIndices.putShort((b + 2).toShort())
            smokeIndices.putShort(b.toShort())
            smokeIndices.putShort((b + 2).toShort())
            smokeIndices.putShort((b + 3).toShort())
        }
        smokeIndices.flip()
        smokeIb.setBuffer(engine, smokeIndices)
        clearSmoke()

        smokeEntity = EntityManager.get().create()
        tracker.trackEntity(smokeEntity)
        RenderableManager.Builder(1)
            .boundingBox(Box(0f, 10f, 0f, 900f, 200f, 900f))
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, smokeVb, smokeIb, 0, SMOKE_INDICES)
            .material(0, smokeMatInstance)
            .castShadows(false)
            .receiveShadows(false)
            .culling(false)
            .priority(6)
            .build(engine, smokeEntity)
        scene.addEntity(smokeEntity)
    }

    fun setEffectsEnabled(enabled: Boolean) {
        if (effectsEnabled == enabled) return
        effectsEnabled = enabled
        if (!enabled) {
            clearSkids()
            clearSmoke()
        }
    }

    fun reset() {
        lastLeftMarkValid = false
        lastRightMarkValid = false
        clearSkids()
        clearSmoke()
    }

    fun update(dtSeconds: Float, state: VehicleState, cameraEye: Vec3) {
        if (!effectsEnabled) return
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)
        val totalSlip = max(state.lateralSlipNormalized, state.brakeSlipNormalized)
        val offRoad = !state.isOnAsphalt && abs(state.speedMetersPerSecond) > 2.5f
        val emittingMarks = abs(state.speedMetersPerSecond) > 3.5f && (totalSlip > 0.28f || offRoad)

        // Compute left & right rear tire contact patches
        val rearX = state.position.x - state.forward.x * 1.24f + state.up.x * 0.048f
        val rearY = state.position.y - state.forward.y * 1.24f + state.up.y * 0.048f
        val rearZ = state.position.z - state.forward.z * 1.24f + state.up.z * 0.048f

        val halfTrack = 0.80f
        val curLx = rearX - state.right.x * halfTrack
        val curLy = rearY - state.right.y * halfTrack
        val curLz = rearZ - state.right.z * halfTrack
        val curRx = rearX + state.right.x * halfTrack
        val curRy = rearY + state.right.y * halfTrack
        val curRz = rearZ + state.right.z * halfTrack

        var skidDirty = false
        if (emittingMarks) {
            val alphaFrac = if (offRoad) 0.44f else ((totalSlip - 0.22f) * 0.85f).coerceIn(0.18f, 0.65f)
            val markR = if (offRoad) 64 else 22
            val markG = if (offRoad) 52 else 23
            val markB = if (offRoad) 38 else 26
            val markA = (alphaFrac * 255f).roundToInt().coerceIn(20, 180)

            if (lastLeftMarkValid) {
                val distSq = (curLx - prevLx) * (curLx - prevLx) + (curLz - prevLz) * (curLz - prevLz)
                if (distSq in 0.12f..12.0f) {
                    writeSkidQuad(prevLx, prevLy, prevLz, curLx, curLy, curLz, state.right, 0.14f, markR, markG, markB, markA)
                    prevLx = curLx; prevLy = curLy; prevLz = curLz
                    skidDirty = true
                } else if (distSq > 12.0f) {
                    prevLx = curLx; prevLy = curLy; prevLz = curLz
                }
            } else {
                prevLx = curLx; prevLy = curLy; prevLz = curLz
                lastLeftMarkValid = true
            }

            if (lastRightMarkValid) {
                val distSq = (curRx - prevRx) * (curRx - prevRx) + (curRz - prevRz) * (curRz - prevRz)
                if (distSq in 0.12f..12.0f) {
                    writeSkidQuad(prevRx, prevRy, prevRz, curRx, curRy, curRz, state.right, 0.14f, markR, markG, markB, markA)
                    prevRx = curRx; prevRy = curRy; prevRz = curRz
                    skidDirty = true
                } else if (distSq > 12.0f) {
                    prevRx = curRx; prevRy = curRy; prevRz = curRz
                }
            } else {
                prevRx = curRx; prevRy = curRy; prevRz = curRz
                lastRightMarkValid = true
            }
        } else {
            lastLeftMarkValid = false
            lastRightMarkValid = false
        }

        if (skidDirty) {
            skidCpuBuf.position(0)
            skidCpuBuf.limit(SKID_VERTS * SKID_STRIDE_BYTES)
            skidVb.setBufferAt(engine, 0, skidCpuBuf)
        }

        // Update & spawn tire smoke / gravel dust puffs
        puffSpawnCooldown -= dt
        val shouldSpawnPuff = abs(state.speedMetersPerSecond) > 4.5f && (totalSlip > 0.34f || offRoad)
        if (shouldSpawnPuff && puffSpawnCooldown <= 0f) {
            puffSpawnCooldown = if (offRoad) 0.055f else 0.065f
            val smokeCol = if (offRoad) Triple(0.56f, 0.48f, 0.36f) else Triple(0.84f, 0.86f, 0.88f)
            spawnPuff(curLx, curLy + 0.14f, curLz, state, smokeCol.first, smokeCol.second, smokeCol.third)
            spawnPuff(curRx, curRy + 0.14f, curRz, state, smokeCol.first, smokeCol.second, smokeCol.third)
        }

        var anySmokeActive = false
        val camDirX = state.position.x - cameraEye.x
        val camDirZ = state.position.z - cameraEye.z
        val camLen = sqrt(camDirX * camDirX + camDirZ * camDirZ).coerceAtLeast(1e-4f)
        val billboardRx = -camDirZ / camLen
        val billboardRz = camDirX / camLen

        for (i in 0 until MAX_SMOKE_PUFFS) {
            if (!puffActive[i]) continue
            puffAge[i] += dt
            if (puffAge[i] >= puffLife[i]) {
                puffActive[i] = false
                zeroSmokePuffInBuffer(i)
                continue
            }
            anySmokeActive = true
            puffX[i] += puffVx[i] * dt
            puffY[i] += puffVy[i] * dt
            puffZ[i] += puffVz[i] * dt
            puffVx[i] *= (1f - 1.8f * dt).coerceAtLeast(0.1f)
            puffVz[i] *= (1f - 1.8f * dt).coerceAtLeast(0.1f)

            val t = (puffAge[i] / puffLife[i]).coerceIn(0f, 1f)
            val rad = puffStartRadius[i] * (1f + t * 2.4f)
            val alpha = ((1f - t) * (1f - t) * 0.42f * 255f).roundToInt().coerceIn(0, 140)
            writeSmokePuffToBuffer(i, rad, billboardRx, billboardRz, alpha)
        }

        if (anySmokeActive || shouldSpawnPuff) {
            smokeCpuBuf.position(0)
            smokeCpuBuf.limit(SMOKE_VERTS * SMOKE_STRIDE_BYTES)
            smokeVb.setBufferAt(engine, 0, smokeCpuBuf)
        }
    }

    private fun writeSkidQuad(
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        right: Vec3,
        halfW: Float,
        r: Int, g: Int, b: Int, a: Int
    ) {
        val baseByte = skidHead * 4 * SKID_STRIDE_BYTES
        val dx = right.x * halfW
        val dy = right.y * halfW
        val dz = right.z * halfW

        putVert(skidCpuBuf, baseByte + 0 * SKID_STRIDE_BYTES, x0 - dx, y0 - dy, z0 - dz, r, g, b, a)
        putVert(skidCpuBuf, baseByte + 1 * SKID_STRIDE_BYTES, x0 + dx, y0 + dy, z0 + dz, r, g, b, a)
        putVert(skidCpuBuf, baseByte + 2 * SKID_STRIDE_BYTES, x1 + dx, y1 + dy, z1 + dz, r, g, b, a)
        putVert(skidCpuBuf, baseByte + 3 * SKID_STRIDE_BYTES, x1 - dx, y1 - dy, z1 - dz, r, g, b, a)

        skidHead = (skidHead + 1) % MAX_SKID_QUADS
        if (skidCount < MAX_SKID_QUADS) skidCount++
    }

    private fun spawnPuff(x: Float, y: Float, z: Float, state: VehicleState, cr: Float, cg: Float, cb: Float) {
        val i = puffSpawnCursor
        puffSpawnCursor = (puffSpawnCursor + 1) % MAX_SMOKE_PUFFS
        puffActive[i] = true
        puffAge[i] = 0f
        puffLife[i] = 0.65f + (i % 3) * 0.12f
        puffX[i] = x
        puffY[i] = y
        puffZ[i] = z
        puffVx[i] = -state.forward.x * 1.4f + ((i % 5) - 2) * 0.35f
        puffVy[i] = 0.85f + (i % 3) * 0.25f
        puffVz[i] = -state.forward.z * 1.4f + (((i + 2) % 5) - 2) * 0.35f
        puffStartRadius[i] = 0.26f
        puffColorR[i] = cr
        puffColorG[i] = cg
        puffColorB[i] = cb
    }

    private fun writeSmokePuffToBuffer(i: Int, rad: Float, brx: Float, brz: Float, alpha: Int) {
        val cx = puffX[i]; val cy = puffY[i]; val cz = puffZ[i]
        val r = (puffColorR[i] * 255f).roundToInt().coerceIn(0, 255)
        val g = (puffColorG[i] * 255f).roundToInt().coerceIn(0, 255)
        val b = (puffColorB[i] * 255f).roundToInt().coerceIn(0, 255)
        val baseByte = i * 8 * SMOKE_STRIDE_BYTES

        // Quad 1: Facing camera
        val rx = brx * rad
        val rz = brz * rad
        putVert(smokeCpuBuf, baseByte + 0 * SMOKE_STRIDE_BYTES, cx - rx, cy - rad * 0.5f, cz - rz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 1 * SMOKE_STRIDE_BYTES, cx + rx, cy - rad * 0.5f, cz + rz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 2 * SMOKE_STRIDE_BYTES, cx + rx, cy + rad, cz + rz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 3 * SMOKE_STRIDE_BYTES, cx - rx, cy + rad, cz - rz, r, g, b, alpha)

        // Quad 2: Orthogonal volumetric plane
        val px = -brz * rad
        val pz = brx * rad
        putVert(smokeCpuBuf, baseByte + 4 * SMOKE_STRIDE_BYTES, cx - px, cy - rad * 0.5f, cz - pz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 5 * SMOKE_STRIDE_BYTES, cx + px, cy - rad * 0.5f, cz + pz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 6 * SMOKE_STRIDE_BYTES, cx + px, cy + rad, cz + pz, r, g, b, alpha)
        putVert(smokeCpuBuf, baseByte + 7 * SMOKE_STRIDE_BYTES, cx - px, cy + rad, cz - pz, r, g, b, alpha)
    }

    private fun zeroSmokePuffInBuffer(i: Int) {
        val baseByte = i * 8 * SMOKE_STRIDE_BYTES
        for (v in 0 until 8) {
            putVert(smokeCpuBuf, baseByte + v * SMOKE_STRIDE_BYTES, 0f, -1000f, 0f, 0, 0, 0, 0)
        }
    }

    private fun clearSkids() {
        for (q in 0 until SKID_VERTS) {
            putVert(skidCpuBuf, q * SKID_STRIDE_BYTES, 0f, -1000f, 0f, 0, 0, 0, 0)
        }
        skidCpuBuf.position(0)
        skidCpuBuf.limit(SKID_VERTS * SKID_STRIDE_BYTES)
        skidVb.setBufferAt(engine, 0, skidCpuBuf)
        skidHead = 0
        skidCount = 0
    }

    private fun clearSmoke() {
        for (i in 0 until MAX_SMOKE_PUFFS) {
            puffActive[i] = false
            zeroSmokePuffInBuffer(i)
        }
        smokeCpuBuf.position(0)
        smokeCpuBuf.limit(SMOKE_VERTS * SMOKE_STRIDE_BYTES)
        smokeVb.setBufferAt(engine, 0, smokeCpuBuf)
    }

    private fun putVert(buf: ByteBuffer, offset: Int, x: Float, y: Float, z: Float, r: Int, g: Int, b: Int, a: Int) {
        buf.putFloat(offset, x)
        buf.putFloat(offset + 4, y)
        buf.putFloat(offset + 8, z)
        buf.put(offset + 12, r.toByte())
        buf.put(offset + 13, g.toByte())
        buf.put(offset + 14, b.toByte())
        buf.put(offset + 15, a.toByte())
    }
}
