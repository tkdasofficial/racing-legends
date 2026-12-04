package com.example.environment

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.performance.GraphicsQuality
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin glTF 2.0 (.glb) Validator, Runtime LOD Decimator & Texture Optimizer.
 *
 * Preserves all original `.glb` files in `assets/` untouched while generating cached,
 * quality-tuned LOD binaries in `cacheDir`:
 * - Decimates over-tessellated opaque meshes via normal-aware 3D vertex clustering
 * - Compacts 32-bit indices to 16-bit UNSIGNED_SHORT whenever vertices <= 65535
 * - Restores hardware backface culling (`doubleSided = false`) on solid opaque rock/barrier meshes
 * - Downscales oversized embedded textures on LOW/MEDIUM tiers to cut VRAM up to 75%
 */
object GlbRuntimeOptimizer {

    private const val TAG = "GlbRuntimeOptimizer"
    private const val GLB_MAGIC = 0x46546C67 // "glTF"
    private const val GLB_VERSION = 2
    private const val CHUNK_JSON = 0x4E4F534A // "JSON"
    private const val CHUNK_BIN = 0x004E4942  // "BIN\0"
    private const val OPTIMIZER_SCHEMA = "glb-opt-v3"

    data class GlbValidationReport(
        val assetPath: String,
        val isValid: Boolean,
        val byteSize: Int,
        val meshCount: Int,
        val nodeCount: Int,
        val materialCount: Int,
        val imageCount: Int,
        val totalVertices: Int,
        val totalTriangles: Int,
        val hasNormals: Boolean,
        val hasUvs: Boolean,
        val error: String? = null
    )

    data class OptimizationProfile(
        val schemaTag: String,
        val targetTriangleRatio: Float,
        val minTrianglesToDecimate: Int,
        val maxTextureDim: Int,
        val jpegQuality: Int,
        val forceOpaqueBackfaceCull: Boolean
    )

    fun profileFor(assetPath: String, quality: GraphicsQuality): OptimizationProfile? {
        if (assetPath.contains("vehicles/")) {
            return when (quality) {
                GraphicsQuality.ULTRA, GraphicsQuality.HIGH -> null // Preserve 100% original hero vehicle mesh & textures
                GraphicsQuality.MEDIUM -> OptimizationProfile(
                    schemaTag = "$OPTIMIZER_SCHEMA|VEH_MED",
                    targetTriangleRatio = 0.45f,
                    minTrianglesToDecimate = 2200,
                    maxTextureDim = 512,
                    jpegQuality = 88,
                    forceOpaqueBackfaceCull = false
                )
                GraphicsQuality.LOW -> OptimizationProfile(
                    schemaTag = "$OPTIMIZER_SCHEMA|VEH_LOW",
                    targetTriangleRatio = 0.28f,
                    minTrianglesToDecimate = 1500,
                    maxTextureDim = 256,
                    jpegQuality = 82,
                    forceOpaqueBackfaceCull = false
                )
            }
        }
        return when (quality) {
            GraphicsQuality.ULTRA, GraphicsQuality.HIGH -> null // Preserve 100% original mesh & texture fidelity
            GraphicsQuality.MEDIUM -> {
                val isHighPolyStatic = assetPath.contains("mountainside") ||
                    assetPath.contains("concrete_road_barrier") ||
                    assetPath.contains("boulder_01") ||
                    assetPath.contains("rock_moss_set_01") ||
                    assetPath.contains("tree_stump_01") ||
                    assetPath.contains("street_lamp_01")
                OptimizationProfile(
                    schemaTag = "$OPTIMIZER_SCHEMA|MED",
                    targetTriangleRatio = if (isHighPolyStatic) 0.28f else 0.55f,
                    minTrianglesToDecimate = 2500,
                    maxTextureDim = 512,
                    jpegQuality = 85,
                    forceOpaqueBackfaceCull = !assetPath.contains("fence") &&
                        !assetPath.contains("shrub") &&
                        !assetPath.contains("fern") &&
                        !assetPath.contains("grass")
                )
            }
            GraphicsQuality.LOW -> {
                val isMountain = assetPath.contains("mountainside")
                OptimizationProfile(
                    schemaTag = "$OPTIMIZER_SCHEMA|LOW",
                    targetTriangleRatio = if (isMountain) 0.12f else 0.16f,
                    minTrianglesToDecimate = 1400,
                    maxTextureDim = 256,
                    jpegQuality = 78,
                    forceOpaqueBackfaceCull = !assetPath.contains("fence") &&
                        !assetPath.contains("shrub") &&
                        !assetPath.contains("fern") &&
                        !assetPath.contains("grass")
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun validateGlb(assetPath: String, bytes: ByteArray): GlbValidationReport {
        if (bytes.size < 20) {
            return GlbValidationReport(assetPath, false, bytes.size, 0, 0, 0, 0, 0, 0, false, false, "File smaller than 20 bytes")
        }
        return try {
            val header = ByteBuffer.wrap(bytes, 0, 20).order(ByteOrder.LITTLE_ENDIAN)
            val magic = header.int
            val version = header.int
            val declaredLen = header.int
            val jsonLen = header.int
            val jsonType = header.int

            if (magic != GLB_MAGIC || version != GLB_VERSION || declaredLen != bytes.size || jsonType != CHUNK_JSON) {
                return GlbValidationReport(assetPath, false, bytes.size, 0, 0, 0, 0, 0, 0, false, false, "Invalid GLB header/chunk")
            }

            val jsonStr = String(bytes, 20, jsonLen, Charsets.UTF_8)
            val gltf = JsonCodec.parseObject(jsonStr)
            val meshes = gltf.optList("meshes")
            val nodes = gltf.optList("nodes")
            val materials = gltf.optList("materials")
            val images = gltf.optList("images")
            val accessors = gltf.optList("accessors")

            var totalVerts = 0
            var totalTris = 0
            var hasNormals = true
            var hasUvs = true

            for (m in meshes.indices) {
                val meshObj = meshes[m] as? MutableMap<String, Any?> ?: continue
                val prims = meshObj.optList("primitives")
                for (p in prims.indices) {
                    val prim = prims[p] as? MutableMap<String, Any?> ?: continue
                    val attrs = prim.optObj("attributes") ?: continue
                    val posIdx = attrs.optInt("POSITION", -1)
                    if (posIdx < 0 || posIdx >= accessors.size) {
                        return GlbValidationReport(assetPath, false, bytes.size, meshes.size, nodes.size, materials.size, images.size, totalVerts, totalTris, false, false, "Missing POSITION accessor")
                    }
                    val posAcc = accessors[posIdx] as? MutableMap<String, Any?> ?: continue
                    totalVerts += posAcc.optInt("count", 0)
                    if (!attrs.containsKey("NORMAL")) hasNormals = false
                    if (!attrs.containsKey("TEXCOORD_0")) hasUvs = false

                    val idxAccIdx = prim.optInt("indices", -1)
                    if (idxAccIdx >= 0 && idxAccIdx < accessors.size) {
                        val idxAcc = accessors[idxAccIdx] as? MutableMap<String, Any?>
                        if (idxAcc != null) {
                            totalTris += idxAcc.optInt("count", 0) / 3
                        }
                    }
                }
            }

            GlbValidationReport(
                assetPath = assetPath,
                isValid = totalVerts > 0,
                byteSize = bytes.size,
                meshCount = meshes.size,
                nodeCount = nodes.size,
                materialCount = materials.size,
                imageCount = images.size,
                totalVertices = totalVerts,
                totalTriangles = totalTris,
                hasNormals = hasNormals,
                hasUvs = hasUvs
            )
        } catch (t: Throwable) {
            GlbValidationReport(assetPath, false, bytes.size, 0, 0, 0, 0, 0, 0, false, false, t.message ?: "Parse error")
        }
    }

    /**
     * Optimizes a GLB binary according to [profile]. Returns original [sourceBytes] safely on
     * any unsupported glTF feature (e.g., Draco compression, skinning, or morph targets).
     */
    @Suppress("UNCHECKED_CAST")
    fun optimizeGlb(sourceBytes: ByteArray, profile: OptimizationProfile): ByteArray {
        if (sourceBytes.size < 28) return sourceBytes
        return try {
            val header = ByteBuffer.wrap(sourceBytes, 0, 20).order(ByteOrder.LITTLE_ENDIAN)
            if (header.int != GLB_MAGIC || header.int != GLB_VERSION) return sourceBytes
            val declaredLen = header.int
            if (declaredLen != sourceBytes.size) return sourceBytes
            val jsonLen = header.int
            if (header.int != CHUNK_JSON) return sourceBytes

            val binHeaderOff = 20 + jsonLen
            if (binHeaderOff + 8 > sourceBytes.size) return sourceBytes
            val binHdr = ByteBuffer.wrap(sourceBytes, binHeaderOff, 8).order(ByteOrder.LITTLE_ENDIAN)
            val binLen = binHdr.int
            if (binHdr.int != CHUNK_BIN) return sourceBytes
            val binStart = binHeaderOff + 8
            if (binStart + binLen > sourceBytes.size) return sourceBytes

            val gltf = JsonCodec.parseObject(String(sourceBytes, 20, jsonLen, Charsets.UTF_8))

            // Skip unsupported compressed/quantized/skinned/animated GLBs safely,
            // while allowing material/UV extensions such as KHR_texture_transform.
            val extRequired = gltf.optListOrNull("extensionsRequired")
            if (extRequired != null) {
                for (ext in extRequired) {
                    val name = ext?.toString().orEmpty()
                    if (name == "KHR_draco_mesh_compression" ||
                        name == "EXT_meshopt_compression" ||
                        name == "KHR_mesh_quantization"
                    ) {
                        return sourceBytes
                    }
                }
            }
            if (gltf.containsKey("skins") || gltf.containsKey("animations")) return sourceBytes

            val oldAccessors = gltf.optListOrNull("accessors") ?: return sourceBytes
            val oldBufferViews = gltf.optListOrNull("bufferViews") ?: return sourceBytes
            val oldMeshes = gltf.optListOrNull("meshes") ?: return sourceBytes
            val oldImages = gltf.optList("images")
            val oldMaterials = gltf.optList("materials")

            val newBin = ByteArrayOutputStream(max(4096, binLen / 2))
            val newBufferViews = ArrayList<Any?>()
            val newAccessors = ArrayList<Any?>()

            fun appendAlignedToBin(bytes: ByteArray): Int {
                val cur = newBin.size()
                val pad = (4 - (cur and 3)) and 3
                for (p in 0 until pad) newBin.write(0)
                val offset = newBin.size()
                newBin.write(bytes)
                return offset
            }

            fun addNewBufferView(bytes: ByteArray, target: Int? = null): Int {
                val offset = appendAlignedToBin(bytes)
                val bv = LinkedHashMap<String, Any?>()
                bv["buffer"] = 0
                bv["byteOffset"] = offset
                bv["byteLength"] = bytes.size
                if (target != null) bv["target"] = target
                val idx = newBufferViews.size
                newBufferViews.add(bv)
                return idx
            }

            fun readAccessorRaw(accIdx: Int): AccessorSlice {
                val acc = oldAccessors[accIdx] as MutableMap<String, Any?>
                val bvIdx = acc.reqInt("bufferView")
                val bv = oldBufferViews[bvIdx] as MutableMap<String, Any?>
                val bvOff = bv.optInt("byteOffset", 0)
                val accOff = acc.optInt("byteOffset", 0)
                val count = acc.reqInt("count")
                val compType = acc.reqInt("componentType")
                val typeStr = acc.reqString("type")
                val compCount = componentCountOf(typeStr)
                val elemSize = compCount * componentByteSize(compType)
                val stride = bv.optInt("byteStride", elemSize).let { if (it <= 0) elemSize else it }
                return AccessorSlice(
                    acc = acc,
                    count = count,
                    compType = compType,
                    typeStr = typeStr,
                    compCount = compCount,
                    normalized = acc.optBool("normalized", false),
                    baseOffset = binStart + bvOff + accOff,
                    stride = stride
                )
            }

            // 1. Copy & optionally downscale embedded images first
            for (i in oldImages.indices) {
                val img = oldImages[i] as? MutableMap<String, Any?> ?: continue
                val bvIdx = img.optInt("bufferView", -1)
                if (bvIdx < 0) continue
                val bv = oldBufferViews[bvIdx] as MutableMap<String, Any?>
                val off = binStart + bv.optInt("byteOffset", 0)
                val len = bv.reqInt("byteLength")
                val origImgBytes = sourceBytes.copyOfRange(off, off + len)
                val mime = img.optStr("mimeType", "image/jpeg")

                val (finalImgBytes, finalMime) = downscaleImageIfPossible(
                    origImgBytes,
                    mime,
                    profile.maxTextureDim,
                    profile.jpegQuality
                )
                val newBvIdx = addNewBufferView(finalImgBytes)
                img["bufferView"] = newBvIdx
                img["mimeType"] = finalMime
            }

            // 2. Optimize materials (disable unnecessary doubleSided on solid opaque rock/barrier/mountain)
            if (profile.forceOpaqueBackfaceCull) {
                for (i in oldMaterials.indices) {
                    val mat = oldMaterials[i] as? MutableMap<String, Any?> ?: continue
                    val alpha = mat.optStr("alphaMode", "OPAQUE")
                    if (alpha == "OPAQUE" && mat.optBool("doubleSided", false)) {
                        mat["doubleSided"] = false
                    }
                }
            }

            // 3. Optimize or copy mesh primitives
            val copiedPrimitiveCache = mutableMapOf<Int, Int>()
            fun copyAccessorVerbatim(oldIdx: Int, targetHint: Int?): Int {
                copiedPrimitiveCache[oldIdx]?.let { return it }
                val slice = readAccessorRaw(oldIdx)
                val elemBytes = slice.compCount * componentByteSize(slice.compType)
                val out = ByteArray(slice.count * elemBytes)
                if (slice.stride == elemBytes) {
                    System.arraycopy(sourceBytes, slice.baseOffset, out, 0, out.size)
                } else {
                    for (k in 0 until slice.count) {
                        System.arraycopy(
                            sourceBytes,
                            slice.baseOffset + k * slice.stride,
                            out,
                            k * elemBytes,
                            elemBytes
                        )
                    }
                }
                val bvIdx = addNewBufferView(out, targetHint)
                val clonedAcc = LinkedHashMap(slice.acc).apply {
                    put("bufferView", bvIdx)
                    remove("byteOffset")
                }
                val newIdx = newAccessors.size
                newAccessors.add(clonedAcc)
                copiedPrimitiveCache[oldIdx] = newIdx
                return newIdx
            }

            for (m in oldMeshes.indices) {
                val meshObj = oldMeshes[m] as? MutableMap<String, Any?> ?: continue
                val prims = meshObj.optList("primitives")
                for (p in prims.indices) {
                    val prim = prims[p] as? MutableMap<String, Any?> ?: continue
                    val mode = prim.optInt("mode", 4)
                    val idxAccIdx = prim.optInt("indices", -1)
                    val attrs = prim.optObj("attributes") ?: continue
                    val posAccIdx = attrs.optInt("POSITION", -1)

                    if (mode != 4 || idxAccIdx < 0 || posAccIdx < 0 || prim.containsKey("targets")) {
                        if (idxAccIdx >= 0) prim["indices"] = copyAccessorVerbatim(idxAccIdx, 34963)
                        for (k in attrs.keys.toList()) {
                            attrs[k] = copyAccessorVerbatim(attrs.reqInt(k), 34962)
                        }
                        continue
                    }

                    val idxSlice = readAccessorRaw(idxAccIdx)
                    val triCount = idxSlice.count / 3
                    val posSlice = readAccessorRaw(posAccIdx)

                    val canDecimate = triCount >= profile.minTrianglesToDecimate &&
                        posSlice.compType == 5126 && posSlice.typeStr == "VEC3" &&
                        !attrs.containsKey("JOINTS_0") && !attrs.containsKey("WEIGHTS_0")

                    if (!canDecimate) {
                        prim["indices"] = copyAccessorVerbatim(idxAccIdx, 34963)
                        for (k in attrs.keys.toList()) {
                            attrs[k] = copyAccessorVerbatim(attrs.reqInt(k), 34962)
                        }
                        continue
                    }

                    val normSlice = attrs.optInt("NORMAL", -1).takeIf { it >= 0 }?.let { readAccessorRaw(it) }
                    val tangSlice = attrs.optInt("TANGENT", -1).takeIf { it >= 0 }?.let { readAccessorRaw(it) }
                    val uvSlice = attrs.optInt("TEXCOORD_0", -1).takeIf { it >= 0 }?.let { readAccessorRaw(it) }
                    val extraUvSlices = attrs.keys
                        .filter { it.startsWith("TEXCOORD_") && it != "TEXCOORD_0" }
                        .sorted()
                        .mapNotNull { key ->
                            attrs.optInt(key, -1).takeIf { it >= 0 }?.let { key to readAccessorRaw(it) }
                        }
                    val colSlice = attrs.optInt("COLOR_0", -1).takeIf { it >= 0 }?.let { readAccessorRaw(it) }

                    val decimated = decimateTriangleMesh(
                        sourceBytes = sourceBytes,
                        posSlice = posSlice,
                        normSlice = normSlice,
                        tangSlice = tangSlice,
                        uvSlice = uvSlice,
                        extraUvSlices = extraUvSlices,
                        colSlice = colSlice,
                        idxSlice = idxSlice,
                        targetRatio = profile.targetTriangleRatio
                    )

                    if (decimated == null || decimated.triangleCount <= 0) {
                        prim["indices"] = copyAccessorVerbatim(idxAccIdx, 34963)
                        for (k in attrs.keys.toList()) {
                            attrs[k] = copyAccessorVerbatim(attrs.reqInt(k), 34962)
                        }
                        continue
                    }

                    val newAttrs = LinkedHashMap<String, Any?>()
                    val posBv = addNewBufferView(decimated.positionsBytes, 34962)
                    val posAcc = LinkedHashMap<String, Any?>().apply {
                        put("bufferView", posBv)
                        put("componentType", 5126)
                        put("count", decimated.vertexCount)
                        put("type", "VEC3")
                        put("min", listOf(decimated.minX, decimated.minY, decimated.minZ))
                        put("max", listOf(decimated.maxX, decimated.maxY, decimated.maxZ))
                    }
                    newAttrs["POSITION"] = newAccessors.size
                    newAccessors.add(posAcc)

                    if (decimated.normalsBytes != null) {
                        val nBv = addNewBufferView(decimated.normalsBytes, 34962)
                        val nAcc = LinkedHashMap<String, Any?>().apply {
                            put("bufferView", nBv)
                            put("componentType", 5126)
                            put("count", decimated.vertexCount)
                            put("type", "VEC3")
                        }
                        newAttrs["NORMAL"] = newAccessors.size
                        newAccessors.add(nAcc)
                    }

                    if (decimated.tangentsBytes != null) {
                        val tBv = addNewBufferView(decimated.tangentsBytes, 34962)
                        val tAcc = LinkedHashMap<String, Any?>().apply {
                            put("bufferView", tBv)
                            put("componentType", 5126)
                            put("count", decimated.vertexCount)
                            put("type", "VEC4")
                        }
                        newAttrs["TANGENT"] = newAccessors.size
                        newAccessors.add(tAcc)
                    }

                    if (decimated.uvsBytes != null) {
                        val uvBv = addNewBufferView(decimated.uvsBytes, 34962)
                        val uvAcc = LinkedHashMap<String, Any?>().apply {
                            put("bufferView", uvBv)
                            put("componentType", 5126)
                            put("count", decimated.vertexCount)
                            put("type", "VEC2")
                        }
                        newAttrs["TEXCOORD_0"] = newAccessors.size
                        newAccessors.add(uvAcc)
                    }

                    for ((uvKey, uvBytes) in decimated.extraUvsBytes) {
                        val eBv = addNewBufferView(uvBytes, 34962)
                        val eAcc = LinkedHashMap<String, Any?>().apply {
                            put("bufferView", eBv)
                            put("componentType", 5126)
                            put("count", decimated.vertexCount)
                            put("type", "VEC2")
                        }
                        newAttrs[uvKey] = newAccessors.size
                        newAccessors.add(eAcc)
                    }

                    if (decimated.colorsBytes != null) {
                        val colBv = addNewBufferView(decimated.colorsBytes, 34962)
                        val colAcc = LinkedHashMap<String, Any?>().apply {
                            put("bufferView", colBv)
                            put("componentType", 5121)
                            put("normalized", true)
                            put("count", decimated.vertexCount)
                            put("type", "VEC4")
                        }
                        newAttrs["COLOR_0"] = newAccessors.size
                        newAccessors.add(colAcc)
                    }

                    val idxBv = addNewBufferView(decimated.indicesBytes, 34963)
                    val idxAcc = LinkedHashMap<String, Any?>().apply {
                        put("bufferView", idxBv)
                        put("componentType", if (decimated.useShortIndices) 5123 else 5125)
                        put("count", decimated.triangleCount * 3)
                        put("type", "SCALAR")
                    }
                    prim["attributes"] = newAttrs
                    prim["indices"] = newAccessors.size
                    newAccessors.add(idxAcc)
                }
            }

            val binPad = (4 - (newBin.size() and 3)) and 3
            for (p in 0 until binPad) newBin.write(0)
            val finalBin = newBin.toByteArray()

            gltf["bufferViews"] = newBufferViews
            gltf["accessors"] = newAccessors
            gltf["buffers"] = listOf(linkedMapOf<String, Any?>("byteLength" to finalBin.size))

            val rawJsonBytes = JsonCodec.stringify(gltf).toByteArray(Charsets.UTF_8)
            val jsonPad = (4 - (rawJsonBytes.size and 3)) and 3
            val finalJsonSize = rawJsonBytes.size + jsonPad
            val totalGlbSize = 12 + 8 + finalJsonSize + 8 + finalBin.size

            val out = ByteBuffer.allocate(totalGlbSize).order(ByteOrder.LITTLE_ENDIAN)
            out.putInt(GLB_MAGIC)
            out.putInt(GLB_VERSION)
            out.putInt(totalGlbSize)
            out.putInt(finalJsonSize)
            out.putInt(CHUNK_JSON)
            out.put(rawJsonBytes)
            for (p in 0 until jsonPad) out.put(0x20.toByte())
            out.putInt(finalBin.size)
            out.putInt(CHUNK_BIN)
            out.put(finalBin)

            out.array()
        } catch (t: Throwable) {
            try {
                Log.w(TAG, "Optimization fallback to original GLB: ${t.message}")
            } catch (_: Throwable) {
                // Safe when running on pure-JVM unit tests without Android runtime
            }
            sourceBytes
        }
    }

    private data class AccessorSlice(
        val acc: MutableMap<String, Any?>,
        val count: Int,
        val compType: Int,
        val typeStr: String,
        val compCount: Int,
        val normalized: Boolean,
        val baseOffset: Int,
        val stride: Int
    )

    private class DecimatedMeshBytes(
        val vertexCount: Int,
        val triangleCount: Int,
        val useShortIndices: Boolean,
        val positionsBytes: ByteArray,
        val normalsBytes: ByteArray?,
        val tangentsBytes: ByteArray?,
        val uvsBytes: ByteArray?,
        val extraUvsBytes: List<Pair<String, ByteArray>>,
        val colorsBytes: ByteArray?,
        val indicesBytes: ByteArray,
        val minX: Float,
        val minY: Float,
        val minZ: Float,
        val maxX: Float,
        val maxY: Float,
        val maxZ: Float
    )

    private fun decimateTriangleMesh(
        sourceBytes: ByteArray,
        posSlice: AccessorSlice,
        normSlice: AccessorSlice?,
        tangSlice: AccessorSlice?,
        uvSlice: AccessorSlice?,
        extraUvSlices: List<Pair<String, AccessorSlice>>,
        colSlice: AccessorSlice?,
        idxSlice: AccessorSlice,
        targetRatio: Float
    ): DecimatedMeshBytes? {
        val vCount = posSlice.count
        val triCount = idxSlice.count / 3
        if (vCount <= 0 || triCount <= 0) return null

        val buf = ByteBuffer.wrap(sourceBytes).order(ByteOrder.LITTLE_ENDIAN)

        // 1. Read vertex positions & compute AABB
        val pos = FloatArray(vCount * 3)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        for (i in 0 until vCount) {
            val off = posSlice.baseOffset + i * posSlice.stride
            val x = buf.getFloat(off)
            val y = buf.getFloat(off + 4)
            val z = buf.getFloat(off + 8)
            val p3 = i * 3
            pos[p3] = x; pos[p3 + 1] = y; pos[p3 + 2] = z
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        }

        val spanX = max(1e-4f, maxX - minX)
        val spanY = max(1e-4f, maxY - minY)
        val spanZ = max(1e-4f, maxZ - minZ)

        // Choose initial grid resolution & coarse UV/normal quantization, then refine once if oversized
        val targetVerts = (vCount * targetRatio).coerceIn(180f, 32000f)
        var gridDim = ceil(kotlin.math.cbrt(targetVerts.toDouble()) * 1.45).toInt().coerceIn(6, 96)

        val normSliceNonNull = normSlice?.takeIf { it.compType == 5126 && it.typeStr == "VEC3" }
        val tangSliceNonNull = tangSlice?.takeIf { it.compType == 5126 && it.typeStr == "VEC4" }
        val uvSliceNonNull = uvSlice?.takeIf { it.compType == 5126 && it.typeStr == "VEC2" }
        val validExtraUvs = extraUvSlices.filter { (_, s) -> s.compType == 5126 && s.typeStr == "VEC2" }
        val colSliceNonNull = colSlice?.takeIf { it.compCount >= 3 }
        val hasNorm = normSliceNonNull != null
        val hasTang = tangSliceNonNull != null
        val hasUv = uvSliceNonNull != null

        val norm = if (normSliceNonNull != null) FloatArray(vCount * 3).also { arr ->
            for (i in 0 until vCount) {
                val off = normSliceNonNull.baseOffset + i * normSliceNonNull.stride
                arr[i * 3] = buf.getFloat(off)
                arr[i * 3 + 1] = buf.getFloat(off + 4)
                arr[i * 3 + 2] = buf.getFloat(off + 8)
            }
        } else null

        val tang = if (tangSliceNonNull != null) FloatArray(vCount * 4).also { arr ->
            for (i in 0 until vCount) {
                val off = tangSliceNonNull.baseOffset + i * tangSliceNonNull.stride
                arr[i * 4] = buf.getFloat(off)
                arr[i * 4 + 1] = buf.getFloat(off + 4)
                arr[i * 4 + 2] = buf.getFloat(off + 8)
                arr[i * 4 + 3] = buf.getFloat(off + 12)
            }
        } else null

        val uv = if (uvSliceNonNull != null) FloatArray(vCount * 2).also { arr ->
            for (i in 0 until vCount) {
                val off = uvSliceNonNull.baseOffset + i * uvSliceNonNull.stride
                arr[i * 2] = buf.getFloat(off)
                arr[i * 2 + 1] = buf.getFloat(off + 4)
            }
        } else null

        val extraUvs = validExtraUvs.map { (key, slice) ->
            key to FloatArray(vCount * 2).also { arr ->
                for (i in 0 until vCount) {
                    val off = slice.baseOffset + i * slice.stride
                    arr[i * 2] = buf.getFloat(off)
                    arr[i * 2 + 1] = buf.getFloat(off + 4)
                }
            }
        }

        // Precompute stable 8-octant normal bucket per vertex so sharp silhouettes stay crisp
        val vertTagBits = IntArray(vCount)
        for (i in 0 until vCount) {
            val p3 = i * 3
            vertTagBits[i] = if (norm != null) {
                (if (norm[p3] >= 0f) 4 else 0) or
                    (if (norm[p3 + 1] >= 0f) 2 else 0) or
                    (if (norm[p3 + 2] >= 0f) 1 else 0)
            } else 0
        }

        val remap = IntArray(vCount)
        val clusterMap = HashMap<Long, Int>((targetVerts * 1.6f).toInt().coerceAtLeast(256))
        var clusterCount = 0

        fun assignClusters(dim: Int): Int {
            clusterMap.clear()
            var count = 0
            val invCellX = dim / spanX
            val invCellY = dim / spanY
            val invCellZ = dim / spanZ
            for (i in 0 until vCount) {
                val p3 = i * 3
                val gx = ((pos[p3] - minX) * invCellX).toInt().coerceIn(0, dim - 1)
                val gy = ((pos[p3 + 1] - minY) * invCellY).toInt().coerceIn(0, dim - 1)
                val gz = ((pos[p3 + 2] - minZ) * invCellZ).toInt().coerceIn(0, dim - 1)

                val key = (gx.toLong() shl 46) or
                    (gy.toLong() shl 32) or
                    (gz.toLong() shl 18) or
                    vertTagBits[i].toLong()

                var cid = clusterMap[key] ?: -1
                if (cid < 0) {
                    cid = count++
                    clusterMap[key] = cid
                }
                remap[i] = cid
            }
            return count
        }

        val maxAcceptableVerts = min(vCount * 0.82f, targetVerts * 1.25f).toInt().coerceAtLeast(180)
        clusterCount = assignClusters(gridDim)
        var refinePass = 0
        while (refinePass < 3 && clusterCount > maxAcceptableVerts && gridDim > 6) {
            val scale = sqrt(targetVerts / clusterCount.toFloat()).coerceIn(0.45f, 0.85f)
            val refinedDim = (gridDim * scale).roundToInt().coerceIn(6, gridDim - 1)
            if (refinedDim >= gridDim) break
            gridDim = refinedDim
            clusterCount = assignClusters(gridDim)
            refinePass++
        }

        // If clustering didn't meaningfully reduce vertices, skip rewriting
        if (clusterCount > (vCount * 0.88f).toInt()) return null

        val sumX = FloatArray(clusterCount)
        val sumY = FloatArray(clusterCount)
        val sumZ = FloatArray(clusterCount)
        val sumNx = if (hasNorm) FloatArray(clusterCount) else null
        val sumNy = if (hasNorm) FloatArray(clusterCount) else null
        val sumNz = if (hasNorm) FloatArray(clusterCount) else null
        val sumTx = if (hasTang) FloatArray(clusterCount) else null
        val sumTy = if (hasTang) FloatArray(clusterCount) else null
        val sumTz = if (hasTang) FloatArray(clusterCount) else null
        val sumU = if (hasUv) FloatArray(clusterCount) else null
        val sumV = if (hasUv) FloatArray(clusterCount) else null
        val sumExtraU = Array(extraUvs.size) { FloatArray(clusterCount) }
        val sumExtraV = Array(extraUvs.size) { FloatArray(clusterCount) }
        val repVertIdx = IntArray(clusterCount)
        val counts = IntArray(clusterCount)

        for (i in 0 until vCount) {
            val cid = remap[i]
            val p3 = i * 3
            if (counts[cid] == 0) repVertIdx[cid] = i
            counts[cid]++
            sumX[cid] += pos[p3]
            sumY[cid] += pos[p3 + 1]
            sumZ[cid] += pos[p3 + 2]
            if (norm != null) {
                sumNx!![cid] += norm[p3]
                sumNy!![cid] += norm[p3 + 1]
                sumNz!![cid] += norm[p3 + 2]
            }
            if (tang != null) {
                val t4 = i * 4
                sumTx!![cid] += tang[t4]
                sumTy!![cid] += tang[t4 + 1]
                sumTz!![cid] += tang[t4 + 2]
            }
            if (uv != null) {
                sumU!![cid] += uv[i * 2]
                sumV!![cid] += uv[i * 2 + 1]
            }
            for (k in extraUvs.indices) {
                val arr = extraUvs[k].second
                sumExtraU[k][cid] += arr[i * 2]
                sumExtraV[k][cid] += arr[i * 2 + 1]
            }
        }

        // 3. Remap triangles and drop degenerate ones
        val outIndices = IntArray(triCount * 3)
        var outIdxCount = 0
        for (t in 0 until triCount) {
            val baseT = t * 3
            val i0 = remap[readIndex(buf, idxSlice, baseT)]
            val i1 = remap[readIndex(buf, idxSlice, baseT + 1)]
            val i2 = remap[readIndex(buf, idxSlice, baseT + 2)]
            if (i0 != i1 && i1 != i2 && i0 != i2) {
                outIndices[outIdxCount++] = i0
                outIndices[outIdxCount++] = i1
                outIndices[outIdxCount++] = i2
            }
        }
        val outTris = outIdxCount / 3
        if (outTris == 0) return null

        // 4. Serialize compacted vertex buffers
        val posOut = ByteBuffer.allocate(clusterCount * 12).order(ByteOrder.LITTLE_ENDIAN)
        var outMinX = Float.POSITIVE_INFINITY; var outMinY = Float.POSITIVE_INFINITY; var outMinZ = Float.POSITIVE_INFINITY
        var outMaxX = Float.NEGATIVE_INFINITY; var outMaxY = Float.NEGATIVE_INFINITY; var outMaxZ = Float.NEGATIVE_INFINITY
        for (c in 0 until clusterCount) {
            val inv = 1f / counts[c].toFloat()
            val x = sumX[c] * inv
            val y = sumY[c] * inv
            val z = sumZ[c] * inv
            posOut.putFloat(x); posOut.putFloat(y); posOut.putFloat(z)
            if (x < outMinX) outMinX = x; if (x > outMaxX) outMaxX = x
            if (y < outMinY) outMinY = y; if (y > outMaxY) outMaxY = y
            if (z < outMinZ) outMinZ = z; if (z > outMaxZ) outMaxZ = z
        }

        val normOut = if (hasNorm) {
            ByteBuffer.allocate(clusterCount * 12).order(ByteOrder.LITTLE_ENDIAN).also { nb ->
                for (c in 0 until clusterCount) {
                    val nx = sumNx!![c]; val ny = sumNy!![c]; val nz = sumNz!![c]
                    val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
                    nb.putFloat(nx / len); nb.putFloat(ny / len); nb.putFloat(nz / len)
                }
            }.array()
        } else null

        val tangOut = if (tang != null) {
            ByteBuffer.allocate(clusterCount * 16).order(ByteOrder.LITTLE_ENDIAN).also { tb ->
                for (c in 0 until clusterCount) {
                    val tx = sumTx!![c]; val ty = sumTy!![c]; val tz = sumTz!![c]
                    val len = sqrt(tx * tx + ty * ty + tz * tz)
                    if (len > 1e-6f) {
                        tb.putFloat(tx / len); tb.putFloat(ty / len); tb.putFloat(tz / len)
                    } else {
                        tb.putFloat(1f); tb.putFloat(0f); tb.putFloat(0f)
                    }
                    tb.putFloat(tang[repVertIdx[c] * 4 + 3])
                }
            }.array()
        } else null

        val uvOut = if (hasUv) {
            ByteBuffer.allocate(clusterCount * 8).order(ByteOrder.LITTLE_ENDIAN).also { ub ->
                for (c in 0 until clusterCount) {
                    val inv = 1f / counts[c].toFloat()
                    ub.putFloat(sumU!![c] * inv)
                    ub.putFloat(sumV!![c] * inv)
                }
            }.array()
        } else null

        val extraUvOut = extraUvs.mapIndexed { k, (key, _) ->
            key to ByteBuffer.allocate(clusterCount * 8).order(ByteOrder.LITTLE_ENDIAN).also { ub ->
                val eu = sumExtraU[k]
                val ev = sumExtraV[k]
                for (c in 0 until clusterCount) {
                    val inv = 1f / counts[c].toFloat()
                    ub.putFloat(eu[c] * inv)
                    ub.putFloat(ev[c] * inv)
                }
            }.array()
        }

        val colOut = if (colSliceNonNull != null) {
            ByteArray(clusterCount * 4).also { cb ->
                for (c in 0 until clusterCount) {
                    val srcIdx = repVertIdx[c]
                    readColorRgba8(buf, colSliceNonNull, srcIdx, cb, c * 4)
                }
            }
        } else null

        val useShort = clusterCount <= 65535
        val idxBuf = ByteBuffer.allocate(outIdxCount * if (useShort) 2 else 4).order(ByteOrder.LITTLE_ENDIAN)
        if (useShort) {
            for (k in 0 until outIdxCount) idxBuf.putShort(outIndices[k].toShort())
        } else {
            for (k in 0 until outIdxCount) idxBuf.putInt(outIndices[k])
        }

        return DecimatedMeshBytes(
            vertexCount = clusterCount,
            triangleCount = outTris,
            useShortIndices = useShort,
            positionsBytes = posOut.array(),
            normalsBytes = normOut,
            tangentsBytes = tangOut,
            uvsBytes = uvOut,
            extraUvsBytes = extraUvOut,
            colorsBytes = colOut,
            indicesBytes = idxBuf.array(),
            minX = outMinX, minY = outMinY, minZ = outMinZ,
            maxX = outMaxX, maxY = outMaxY, maxZ = outMaxZ
        )
    }

    private fun readIndex(buf: ByteBuffer, slice: AccessorSlice, idx: Int): Int {
        val off = slice.baseOffset + idx * slice.stride
        return when (slice.compType) {
            5121 -> buf.get(off).toInt() and 0xFF
            5123 -> buf.getShort(off).toInt() and 0xFFFF
            5125 -> buf.getInt(off)
            else -> 0
        }
    }

    private fun readColorRgba8(buf: ByteBuffer, slice: AccessorSlice, vIdx: Int, out: ByteArray, outOff: Int) {
        val off = slice.baseOffset + vIdx * slice.stride
        when (slice.compType) {
            5121 -> { // UBYTE
                out[outOff] = buf.get(off)
                out[outOff + 1] = buf.get(off + 1)
                out[outOff + 2] = buf.get(off + 2)
                out[outOff + 3] = if (slice.compCount >= 4) buf.get(off + 3) else 0xFF.toByte()
            }
            5123 -> { // USHORT normalized
                out[outOff] = ((buf.getShort(off).toInt() and 0xFFFF) ushr 8).toByte()
                out[outOff + 1] = ((buf.getShort(off + 2).toInt() and 0xFFFF) ushr 8).toByte()
                out[outOff + 2] = ((buf.getShort(off + 4).toInt() and 0xFFFF) ushr 8).toByte()
                out[outOff + 3] = if (slice.compCount >= 4) ((buf.getShort(off + 6).toInt() and 0xFFFF) ushr 8).toByte() else 0xFF.toByte()
            }
            5126 -> { // FLOAT
                out[outOff] = (buf.getFloat(off).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                out[outOff + 1] = (buf.getFloat(off + 4).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                out[outOff + 2] = (buf.getFloat(off + 8).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                out[outOff + 3] = if (slice.compCount >= 4) (buf.getFloat(off + 12).coerceIn(0f, 1f) * 255f).roundToInt().toByte() else 0xFF.toByte()
            }
            else -> {
                out[outOff] = 0xFF.toByte(); out[outOff + 1] = 0xFF.toByte()
                out[outOff + 2] = 0xFF.toByte(); out[outOff + 3] = 0xFF.toByte()
            }
        }
    }

    private fun downscaleImageIfPossible(
        origBytes: ByteArray,
        origMime: String,
        maxDim: Int,
        jpegQuality: Int
    ): Pair<ByteArray, String> {
        if (maxDim <= 0 || maxDim >= 1024) return origBytes to origMime
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= maxDim && h <= maxDim || w <= 0 || h <= 0) {
                return origBytes to origMime
            }

            var sample = 1
            while ((w / sample) > maxDim || (h / sample) > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size, opts)
                ?: return origBytes to origMime

            val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
                val scale = min(maxDim.toFloat() / bmp.width, maxDim.toFloat() / bmp.height)
                val nw = max(1, (bmp.width * scale).roundToInt())
                val nh = max(1, (bmp.height * scale).roundToInt())
                Bitmap.createScaledBitmap(bmp, nw, nh, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }

            val baos = ByteArrayOutputStream(origBytes.size / 2)
            val isPng = origMime.contains("png", ignoreCase = true)
            if (isPng) {
                scaled.compress(Bitmap.CompressFormat.PNG, 90, baos)
            } else {
                scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            }
            scaled.recycle()
            val outBytes = baos.toByteArray()
            if (outBytes.isNotEmpty() && outBytes.size < origBytes.size) {
                outBytes to (if (isPng) "image/png" else "image/jpeg")
            } else {
                origBytes to origMime
            }
        } catch (_: Throwable) {
            origBytes to origMime
        }
    }

    private fun componentCountOf(typeStr: String): Int = when (typeStr) {
        "SCALAR" -> 1
        "VEC2" -> 2
        "VEC3" -> 3
        "VEC4" -> 4
        "MAT2" -> 4
        "MAT3" -> 9
        "MAT4" -> 16
        else -> 1
    }

    private fun componentByteSize(compType: Int): Int = when (compType) {
        5120, 5121 -> 1 // BYTE, UBYTE
        5122, 5123 -> 2 // SHORT, USHORT
        5125, 5126 -> 4 // UINT, FLOAT
        else -> 4
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.optList(key: String): List<Any?> =
        (this[key] as? List<Any?>) ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.optListOrNull(key: String): List<Any?>? =
        this[key] as? List<Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.optObj(key: String): MutableMap<String, Any?>? =
        this[key] as? MutableMap<String, Any?>

    private fun Map<String, Any?>.optInt(key: String, default: Int): Int =
        (this[key] as? Number)?.toInt() ?: default

    private fun Map<String, Any?>.reqInt(key: String): Int =
        (this[key] as Number).toInt()

    private fun Map<String, Any?>.optBool(key: String, default: Boolean): Boolean =
        (this[key] as? Boolean) ?: default

    private fun Map<String, Any?>.optStr(key: String, default: String): String =
        (this[key] as? String) ?: default

    private fun Map<String, Any?>.reqString(key: String): String =
        this[key] as String

    /** Minimal zero-dependency RFC 8259 JSON parser & serializer for glTF chunks. */
    private object JsonCodec {
        @Suppress("UNCHECKED_CAST")
        fun parseObject(src: String): MutableMap<String, Any?> {
            val parser = Parser(src)
            val res = parser.readValue()
            return res as? MutableMap<String, Any?> ?: error("Root JSON is not an object")
        }

        fun stringify(value: Any?): String = buildString(1024) { writeVal(value, this) }

        private fun writeVal(v: Any?, sb: StringBuilder) {
            when (v) {
                null -> sb.append("null")
                is Boolean -> sb.append(if (v) "true" else "false")
                is Int -> sb.append(v)
                is Long -> sb.append(v)
                is Float -> sb.append(if (v.isFinite()) v.toString() else "0")
                is Double -> {
                    val l = v.toLong()
                    if (l.toDouble() == v) sb.append(l) else sb.append(if (v.isFinite()) v.toString() else "0")
                }
                is Number -> sb.append(v.toString())
                is String -> writeStr(v, sb)
                is Map<*, *> -> {
                    sb.append('{')
                    var first = true
                    for ((k, elem) in v) {
                        if (!first) sb.append(',')
                        first = false
                        writeStr(k.toString(), sb)
                        sb.append(':')
                        writeVal(elem, sb)
                    }
                    sb.append('}')
                }
                is List<*> -> {
                    sb.append('[')
                    for (i in v.indices) {
                        if (i > 0) sb.append(',')
                        writeVal(v[i], sb)
                    }
                    sb.append(']')
                }
                else -> writeStr(v.toString(), sb)
            }
        }

        private fun writeStr(s: String, sb: StringBuilder) {
            sb.append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c.code < 0x20) {
                        sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
            sb.append('"')
        }

        private class Parser(private val s: String) {
            private var i = 0
            private val n = s.length

            private fun skipWs() {
                while (i < n) {
                    when (s[i]) {
                        ' ', '\t', '\r', '\n' -> i++
                        else -> return
                    }
                }
            }

            fun readValue(): Any? {
                skipWs()
                if (i >= n) error("Unexpected EOF")
                return when (val ch = s[i]) {
                    '{' -> readObject()
                    '[' -> readArray()
                    '"' -> readString()
                    't' -> { i += 4; true }
                    'f' -> { i += 5; false }
                    'n' -> { i += 4; null }
                    else -> if (ch == '-' || ch in '0'..'9') readNumber() else error("Bad char '$ch' at $i")
                }
            }

            private fun readObject(): MutableMap<String, Any?> {
                i++ // {
                val map = LinkedHashMap<String, Any?>()
                skipWs()
                if (i < n && s[i] == '}') { i++; return map }
                while (i < n) {
                    skipWs()
                    val key = readString()
                    skipWs()
                    if (i >= n || s[i] != ':') error("Expected ':' at $i")
                    i++
                    val valObj = readValue()
                    map[key] = valObj
                    skipWs()
                    if (i < n && s[i] == ',') { i++; continue }
                    if (i < n && s[i] == '}') { i++; return map }
                    error("Expected ',' or '}' at $i")
                }
                return map
            }

            private fun readArray(): ArrayList<Any?> {
                i++ // [
                val list = ArrayList<Any?>()
                skipWs()
                if (i < n && s[i] == ']') { i++; return list }
                while (i < n) {
                    list.add(readValue())
                    skipWs()
                    if (i < n && s[i] == ',') { i++; continue }
                    if (i < n && s[i] == ']') { i++; return list }
                    error("Expected ',' or ']' at $i")
                }
                return list
            }

            private fun readString(): String {
                i++ // opening quote
                val sb = StringBuilder()
                while (i < n) {
                    val c = s[i++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        val esc = s[i++]
                        when (esc) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(i, i + 4)
                                sb.append(hex.toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
                error("Unterminated string")
            }

            private fun readNumber(): Number {
                val start = i
                var isFloat = false
                if (s[i] == '-') i++
                while (i < n) {
                    val c = s[i]
                    if (c in '0'..'9') {
                        i++
                    } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                        isFloat = true
                        i++
                    } else {
                        break
                    }
                }
                val token = s.substring(start, i)
                return if (!isFloat) {
                    token.toLongOrNull() ?: token.toDouble()
                } else {
                    token.toDouble()
                }
            }
        }
    }
}
