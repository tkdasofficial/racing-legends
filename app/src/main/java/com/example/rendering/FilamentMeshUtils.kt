package com.example.rendering

import com.example.track.Vec3
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.Entity
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.Texture
import com.google.android.filament.VertexBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tracks native Filament GPU allocations so every buffer, texture, material,
 * and entity is cleanly released on lifecycle teardown.
 */
class FilamentResourceTracker {
    private val vertexBuffers = mutableListOf<VertexBuffer>()
    private val indexBuffers = mutableListOf<IndexBuffer>()
    private val textures = mutableListOf<Texture>()
    private val materials = mutableListOf<Material>()
    private val materialInstances = mutableListOf<MaterialInstance>()
    private val entities = mutableListOf<Int>()

    fun track(vb: VertexBuffer) = vb.also { vertexBuffers.add(it) }
    fun track(ib: IndexBuffer) = ib.also { indexBuffers.add(it) }
    fun track(tex: Texture) = tex.also { textures.add(it) }
    fun track(mat: Material) = mat.also { materials.add(it) }
    fun track(mi: MaterialInstance) = mi.also { materialInstances.add(it) }
    fun trackEntity(@Entity entity: Int) = entity.also { entities.add(it) }

    fun destroyAll(engine: Engine, scene: Scene? = null) {
        entities.forEach { e ->
            scene?.removeEntity(e)
            engine.destroyEntity(e)
            EntityManager.get().destroy(e)
        }
        entities.clear()
        materialInstances.forEach { engine.destroyMaterialInstance(it) }
        materialInstances.clear()
        materials.forEach { engine.destroyMaterial(it) }
        materials.clear()
        textures.forEach { engine.destroyTexture(it) }
        textures.clear()
        vertexBuffers.forEach { engine.destroyVertexBuffer(it) }
        vertexBuffers.clear()
        indexBuffers.forEach { engine.destroyIndexBuffer(it) }
        indexBuffers.clear()
    }
}

/**
 * Lightweight CPU mesh accumulator with interleaved vertex attributes:
 * - POSITION (FLOAT3)
 * - TANGENTS (SHORT4 snorm16 quaternion)
 * - UV0 (FLOAT2)
 * - COLOR (UBYTE4 normalized RGBA)
 */
class MeshBuilder(initialVertexCapacity: Int = 256) {
    private var positions = FloatArray(initialVertexCapacity * 3)
    private var normals = FloatArray(initialVertexCapacity * 3)
    private var tangents = FloatArray(initialVertexCapacity * 3)
    private var uvs = FloatArray(initialVertexCapacity * 2)
    private var colors = ByteArray(initialVertexCapacity * 4)
    private var indices = IntArray(initialVertexCapacity * 3)

    var vertexCount = 0
        private set
    var indexCount = 0
        private set

    private var minX = Float.MAX_VALUE
    private var minY = Float.MAX_VALUE
    private var minZ = Float.MAX_VALUE
    private var maxX = -Float.MAX_VALUE
    private var maxY = -Float.MAX_VALUE
    private var maxZ = -Float.MAX_VALUE

    private fun ensureVertexCapacity(needed: Int) {
        if (needed <= positions.size / 3) return
        val newCap = max(needed, (positions.size / 3) * 2)
        positions = positions.copyOf(newCap * 3)
        normals = normals.copyOf(newCap * 3)
        tangents = tangents.copyOf(newCap * 3)
        uvs = uvs.copyOf(newCap * 2)
        colors = colors.copyOf(newCap * 4)
    }

    private fun ensureIndexCapacity(needed: Int) {
        if (needed <= indices.size) return
        val newCap = max(needed, indices.size * 2)
        indices = indices.copyOf(newCap)
    }

    fun addVertex(
        pos: Vec3,
        normal: Vec3,
        tangent: Vec3,
        u: Float,
        v: Float,
        r: Float = 1f,
        g: Float = 1f,
        b: Float = 1f,
        a: Float = 1f
    ): Int {
        val idx = vertexCount
        ensureVertexCapacity(idx + 1)

        val p3 = idx * 3
        positions[p3] = pos.x
        positions[p3 + 1] = pos.y
        positions[p3 + 2] = pos.z

        val n = normal.normalized()
        normals[p3] = n.x
        normals[p3 + 1] = n.y
        normals[p3 + 2] = n.z

        // Orthonormalize tangent against normal
        val tProj = (tangent - n * tangent.dot(n))
        val t = if (tProj.lengthSquared() > 1e-6f) tProj.normalized() else {
            val fallback = if (kotlin.math.abs(n.y) < 0.9f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)
            fallback.cross(n).normalized()
        }
        tangents[p3] = t.x
        tangents[p3 + 1] = t.y
        tangents[p3 + 2] = t.z

        val uv2 = idx * 2
        uvs[uv2] = u
        uvs[uv2 + 1] = v

        val c4 = idx * 4
        colors[c4] = (r.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        colors[c4 + 1] = (g.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        colors[c4 + 2] = (b.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        colors[c4 + 3] = (a.coerceIn(0f, 1f) * 255f).roundToInt().toByte()

        minX = min(minX, pos.x)
        minY = min(minY, pos.y)
        minZ = min(minZ, pos.z)
        maxX = max(maxX, pos.x)
        maxY = max(maxY, pos.y)
        maxZ = max(maxZ, pos.z)

        vertexCount++
        return idx
    }

    fun addTriangle(i0: Int, i1: Int, i2: Int) {
        ensureIndexCapacity(indexCount + 3)
        indices[indexCount++] = i0
        indices[indexCount++] = i1
        indices[indexCount++] = i2
    }

    fun addQuad(i0: Int, i1: Int, i2: Int, i3: Int) {
        addTriangle(i0, i1, i2)
        addTriangle(i0, i2, i3)
    }

    fun addBox(
        center: Vec3,
        halfExtents: Vec3,
        forward: Vec3 = Vec3(0f, 0f, 1f),
        up: Vec3 = Vec3(0f, 1f, 0f),
        r: Float = 1f,
        g: Float = 1f,
        b: Float = 1f
    ) {
        val f = forward.normalized()
        val rt = f.cross(up).normalized()
        val u = rt.cross(f).normalized()

        val corners = arrayOf(
            center - rt * halfExtents.x - u * halfExtents.y - f * halfExtents.z, // 0: L-B-Back
            center + rt * halfExtents.x - u * halfExtents.y - f * halfExtents.z, // 1: R-B-Back
            center + rt * halfExtents.x + u * halfExtents.y - f * halfExtents.z, // 2: R-T-Back
            center - rt * halfExtents.x + u * halfExtents.y - f * halfExtents.z, // 3: L-T-Back
            center - rt * halfExtents.x - u * halfExtents.y + f * halfExtents.z, // 4: L-B-Front
            center + rt * halfExtents.x - u * halfExtents.y + f * halfExtents.z, // 5: R-B-Front
            center + rt * halfExtents.x + u * halfExtents.y + f * halfExtents.z, // 6: R-T-Front
            center - rt * halfExtents.x + u * halfExtents.y + f * halfExtents.z  // 7: L-T-Front
        )

        fun face(a: Int, bIdx: Int, c: Int, d: Int, n: Vec3, t: Vec3, shade: Float) {
            val cr = r * shade
            val cg = g * shade
            val cb = b * shade
            val v0 = addVertex(corners[a], n, t, 0f, 0f, cr, cg, cb)
            val v1 = addVertex(corners[bIdx], n, t, 1f, 0f, cr, cg, cb)
            val v2 = addVertex(corners[c], n, t, 1f, 1f, cr, cg, cb)
            val v3 = addVertex(corners[d], n, t, 0f, 1f, cr, cg, cb)
            addQuad(v0, v1, v2, v3)
        }

        face(4, 5, 6, 7, f, rt, 1.0f)       // Front
        face(1, 0, 3, 2, -f, -rt, 0.9f)     // Back
        face(5, 1, 2, 6, rt, -f, 0.94f)     // Right
        face(0, 4, 7, 3, -rt, f, 0.94f)     // Left
        face(7, 6, 2, 3, u, rt, 1.0f)       // Top
        face(0, 1, 5, 4, -u, rt, 0.72f)     // Bottom
    }

    class PreparedMesh(
        val vertexCount: Int,
        val indexCount: Int,
        val useUshort: Boolean,
        val vertexBufferData: ByteBuffer,
        val indexBufferData: ByteBuffer,
        val centerX: Float,
        val centerY: Float,
        val centerZ: Float,
        val halfX: Float,
        val halfY: Float,
        val halfZ: Float
    ) {
        fun upload(
            engine: Engine,
            tracker: FilamentResourceTracker,
            materialInstance: MaterialInstance,
            castShadows: Boolean = false,
            receiveShadows: Boolean = true,
            culling: Boolean = true
        ): Int {
            val strideBytes = 32
            val vb = VertexBuffer.Builder()
                .vertexCount(vertexCount)
                .bufferCount(1)
                .attribute(
                    VertexBuffer.VertexAttribute.POSITION,
                    0,
                    VertexBuffer.AttributeType.FLOAT3,
                    0,
                    strideBytes
                )
                .attribute(
                    VertexBuffer.VertexAttribute.TANGENTS,
                    0,
                    VertexBuffer.AttributeType.SHORT4,
                    12,
                    strideBytes
                )
                .normalized(VertexBuffer.VertexAttribute.TANGENTS)
                .attribute(
                    VertexBuffer.VertexAttribute.UV0,
                    0,
                    VertexBuffer.AttributeType.FLOAT2,
                    20,
                    strideBytes
                )
                .attribute(
                    VertexBuffer.VertexAttribute.COLOR,
                    0,
                    VertexBuffer.AttributeType.UBYTE4,
                    28,
                    strideBytes
                )
                .normalized(VertexBuffer.VertexAttribute.COLOR)
                .build(engine)
            vb.setBufferAt(engine, 0, vertexBufferData)
            tracker.track(vb)

            val ib = IndexBuffer.Builder()
                .indexCount(indexCount)
                .bufferType(
                    if (useUshort) IndexBuffer.Builder.IndexType.USHORT
                    else IndexBuffer.Builder.IndexType.UINT
                )
                .build(engine)
            ib.setBuffer(engine, indexBufferData)
            tracker.track(ib)

            val entity = EntityManager.get().create()
            tracker.trackEntity(entity)

            RenderableManager.Builder(1)
                .boundingBox(Box(centerX, centerY, centerZ, halfX, halfY, halfZ))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vb, ib, 0, indexCount)
                .material(0, materialInstance)
                .castShadows(castShadows)
                .receiveShadows(receiveShadows)
                .culling(culling)
                .build(engine, entity)

            return entity
        }
    }

    /**
     * Packs interleaved vertex/index buffers on CPU (thread-safe on Dispatchers.Default).
     */
    fun prepareMesh(): PreparedMesh {
        require(vertexCount > 0 && indexCount > 0) { "Cannot build empty mesh" }

        val strideBytes = 32
        val vBufferData = ByteBuffer.allocateDirect(vertexCount * strideBytes)
            .order(ByteOrder.nativeOrder())

        for (i in 0 until vertexCount) {
            val p3 = i * 3
            vBufferData.putFloat(positions[p3])
            vBufferData.putFloat(positions[p3 + 1])
            vBufferData.putFloat(positions[p3 + 2])

            packTangentFrameShort4(
                tangents[p3], tangents[p3 + 1], tangents[p3 + 2],
                normals[p3], normals[p3 + 1], normals[p3 + 2],
                vBufferData
            )

            val uv2 = i * 2
            vBufferData.putFloat(uvs[uv2])
            vBufferData.putFloat(uvs[uv2 + 1])

            val c4 = i * 4
            vBufferData.put(colors[c4])
            vBufferData.put(colors[c4 + 1])
            vBufferData.put(colors[c4 + 2])
            vBufferData.put(colors[c4 + 3])
        }
        vBufferData.flip()

        val useUshort = vertexCount <= 65535
        val iBufferData = ByteBuffer.allocateDirect(
            indexCount * if (useUshort) Short.SIZE_BYTES else Int.SIZE_BYTES
        ).order(ByteOrder.nativeOrder())

        if (useUshort) {
            for (i in 0 until indexCount) iBufferData.putShort(indices[i].toShort())
        } else {
            for (i in 0 until indexCount) iBufferData.putInt(indices[i])
        }
        iBufferData.flip()

        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val cz = (minZ + maxZ) * 0.5f
        val hx = max(0.05f, (maxX - minX) * 0.5f)
        val hy = max(0.05f, (maxY - minY) * 0.5f)
        val hz = max(0.05f, (maxZ - minZ) * 0.5f)

        return PreparedMesh(
            vertexCount = vertexCount,
            indexCount = indexCount,
            useUshort = useUshort,
            vertexBufferData = vBufferData,
            indexBufferData = iBufferData,
            centerX = cx,
            centerY = cy,
            centerZ = cz,
            halfX = hx,
            halfY = hy,
            halfZ = hz
        )
    }

    fun buildRenderable(
        engine: Engine,
        tracker: FilamentResourceTracker,
        materialInstance: MaterialInstance,
        castShadows: Boolean = false,
        receiveShadows: Boolean = true,
        culling: Boolean = true
    ): Int = prepareMesh().upload(
        engine = engine,
        tracker = tracker,
        materialInstance = materialInstance,
        castShadows = castShadows,
        receiveShadows = receiveShadows,
        culling = culling
    )

    companion object {
        /**
         * Encodes orthonormal (T, B = N x T, N) into a unit quaternion and writes 4 snorm16 shorts.
         */
        fun packTangentFrameShort4(
            tx: Float, ty: Float, tz: Float,
            nx: Float, ny: Float, nz: Float,
            out: ByteBuffer
        ) {
            // B = N x T (right-handed TBN matrix [T B N])
            val bx = ny * tz - nz * ty
            val by = nz * tx - nx * tz
            val bz = nx * ty - ny * tx

            val m00 = tx; val m01 = bx; val m02 = nx
            val m10 = ty; val m11 = by; val m12 = ny
            val m20 = tz; val m21 = bz; val m22 = nz

            var qx: Float
            var qy: Float
            var qz: Float
            var qw: Float

            val trace = m00 + m11 + m22
            if (trace > 0f) {
                val s = sqrt(trace + 1.0f) * 2f
                qw = 0.25f * s
                qx = (m21 - m12) / s
                qy = (m02 - m20) / s
                qz = (m10 - m01) / s
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1.0f + m00 - m11 - m22) * 2f
                qw = (m21 - m12) / s
                qx = 0.25f * s
                qy = (m01 + m10) / s
                qz = (m02 + m20) / s
            } else if (m11 > m22) {
                val s = sqrt(1.0f + m11 - m00 - m22) * 2f
                qw = (m02 - m20) / s
                qx = (m01 + m10) / s
                qy = 0.25f * s
                qz = (m12 + m21) / s
            } else {
                val s = sqrt(1.0f + m22 - m00 - m11) * 2f
                qw = (m10 - m01) / s
                qx = (m02 + m20) / s
                qy = (m12 + m21) / s
                qz = 0.25f * s
            }

            val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw).coerceAtLeast(1e-6f)
            qx /= len
            qy /= len
            qz /= len
            qw /= len
            if (qw < 0f) {
                qx = -qx; qy = -qy; qz = -qz; qw = -qw
            }

            out.putShort((qx * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
            out.putShort((qy * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
            out.putShort((qz * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
            out.putShort((qw * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
        }
    }
}
