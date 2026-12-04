package com.example.environment

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Properties

/**
 * Persistent, content-hash-keyed asset and processed-artifact cache.
 *
 * Addresses three layers of repeated runtime processing without modifying game visuals or assets:
 * 1. Compiled Filament `.filamat` shader binaries (cached by SHA-256 of GLSL + material signature)
 * 2. Precomputed Alpine terrain elevation & road-distance grid (cached by SHA-256 of track + terrain math)
 * 3. External/URL asset downloads (optional helper supporting ETag / Last-Modified + SHA-256 reuse)
 *
 * Stale cache files with mismatched content hashes are automatically deleted and rebuilt on change.
 */
class AssetCacheManager(
    cacheRootDir: File,
    private val httpFetcher: ExternalHttpFetcher = DefaultHttpFetcher()
) {
    interface ExternalHttpFetcher {
        data class FetchResult(
            val statusCode: Int,
            val bytes: ByteArray? = null,
            val eTag: String? = null,
            val lastModified: String? = null
        )

        fun fetch(
            url: String,
            ifNoneMatch: String?,
            ifModifiedSince: String?
        ): FetchResult
    }

    class DefaultHttpFetcher : ExternalHttpFetcher {
        override fun fetch(
            url: String,
            ifNoneMatch: String?,
            ifModifiedSince: String?
        ): ExternalHttpFetcher.FetchResult {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                useCaches = true
                if (!ifNoneMatch.isNullOrBlank()) setRequestProperty("If-None-Match", ifNoneMatch)
                if (!ifModifiedSince.isNullOrBlank()) setRequestProperty("If-Modified-Since", ifModifiedSince)
            }
            return try {
                val code = conn.responseCode
                val eTag = conn.getHeaderField("ETag")
                val lastMod = conn.getHeaderField("Last-Modified")
                val bytes = if (code in 200..299) {
                    conn.inputStream.use { it.readBytes() }
                } else {
                    null
                }
                ExternalHttpFetcher.FetchResult(
                    statusCode = code,
                    bytes = bytes,
                    eTag = eTag,
                    lastModified = lastMod
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    data class CacheStats(
        val shaderCacheHits: Int = 0,
        val shaderCacheMisses: Int = 0,
        val shaderBytesReused: Long = 0L,
        val valleyGridCacheHit: Boolean = false,
        val valleyGridCacheWrites: Int = 0,
        val externalCacheHits: Int = 0,
        val externalCacheMisses: Int = 0,
        val externalBytesReused: Long = 0L
    )

    private val baseDir = File(cacheRootDir, "racing_asset_cache").apply { mkdirs() }
    private val shaderDir = File(baseDir, "shaders").apply { mkdirs() }
    private val worldDir = File(baseDir, "world").apply { mkdirs() }
    private val externalDir = File(baseDir, "external").apply { mkdirs() }
    private val glbLodDir = File(baseDir, "glb_lod").apply { mkdirs() }

    @Volatile private var _shaderCacheHits = 0
    @Volatile private var _shaderCacheMisses = 0
    @Volatile private var _shaderBytesReused = 0L
    @Volatile private var _valleyGridCacheHit = false
    @Volatile private var _valleyGridCacheWrites = 0
    @Volatile private var _externalCacheHits = 0
    @Volatile private var _externalCacheMisses = 0
    @Volatile private var _externalBytesReused = 0L
    @Volatile private var _glbLodCacheHits = 0
    @Volatile private var _glbLodCacheWrites = 0

    @Synchronized
    fun snapshotStats(): CacheStats = CacheStats(
        shaderCacheHits = _shaderCacheHits,
        shaderCacheMisses = _shaderCacheMisses,
        shaderBytesReused = _shaderBytesReused,
        valleyGridCacheHit = _valleyGridCacheHit,
        valleyGridCacheWrites = _valleyGridCacheWrites,
        externalCacheHits = _externalCacheHits,
        externalCacheMisses = _externalCacheMisses,
        externalBytesReused = _externalBytesReused
    )

    fun glbLodCacheMetrics(): Pair<Int, Int> = _glbLodCacheHits to _glbLodCacheWrites

    /**
     * Loads a cached runtime-optimized GLB LOD matching [assetPath] + SHA-256([sourceHash]|[profile.schemaTag]),
     * or runs [GlbRuntimeOptimizer.optimizeGlb] and persists the result atomically.
     */
    fun loadOrOptimizeGlb(
        assetPath: String,
        sourceBytes: ByteArray,
        profile: GlbRuntimeOptimizer.OptimizationProfile
    ): ByteArray {
        val safeName = sanitizeKey(assetPath)
        val sourceHash = sha256Hex(sourceBytes).take(12)
        val profHash = sha256Hex(profile.schemaTag).take(8)
        val target = File(glbLodDir, "${safeName}_${sourceHash}_${profHash}.glb")

        if (target.isFile && target.length() >= 20L) {
            try {
                val cached = target.readBytes()
                if (cached.size >= 20) {
                    _glbLodCacheHits++
                    return cached
                }
            } catch (_: Throwable) {
                target.delete()
            }
        }

        val optimized = GlbRuntimeOptimizer.optimizeGlb(sourceBytes, profile)
        if (optimized.isNotEmpty() && optimized !== sourceBytes) {
            glbLodDir.listFiles()?.forEach { existing ->
                if (existing.name.startsWith("${safeName}_") &&
                    existing.name.endsWith("_${profHash}.glb") &&
                    existing.name != target.name
                ) {
                    existing.delete()
                }
            }
            writeBytesAtomically(target, optimized)
            _glbLodCacheWrites++
        }
        return optimized
    }

    /**
     * Reads cached compiled `.filamat` shader bytes matching [materialName] + SHA-256([specSignature]),
     * or returns `null` when missing/corrupt/stale.
     */
    fun readCachedShaderBytes(materialName: String, specSignature: String): ByteArray? {
        val safeName = sanitizeKey(materialName)
        val hash = sha256Hex(specSignature).take(16)
        val target = File(shaderDir, "${safeName}_${hash}.filamat")
        if (!target.isFile || target.length() < 16L) {
            _shaderCacheMisses++
            return null
        }
        return try {
            val bytes = target.readBytes()
            _shaderCacheHits++
            _shaderBytesReused += bytes.size
            bytes
        } catch (_: Throwable) {
            _shaderCacheMisses++
            null
        }
    }

    /**
     * Stores compiled `.filamat` bytes under [materialName] + SHA-256([specSignature]) and
     * immediately invalidates any prior stale hashes for [materialName].
     */
    fun writeCachedShaderBytes(materialName: String, specSignature: String, payloadBytes: ByteArray) {
        if (payloadBytes.isEmpty()) return
        val safeName = sanitizeKey(materialName)
        val hash = sha256Hex(specSignature).take(16)
        val target = File(shaderDir, "${safeName}_${hash}.filamat")

        shaderDir.listFiles()?.forEach { existing ->
            if (existing.name.startsWith("${safeName}_") &&
                existing.name.endsWith(".filamat") &&
                existing.name != target.name
            ) {
                existing.delete()
            }
        }
        writeBytesAtomically(target, payloadBytes)
    }

    fun invalidateShader(materialName: String) {
        val safeName = sanitizeKey(materialName)
        shaderDir.listFiles()?.forEach { existing ->
            if (existing.name.startsWith("${safeName}_") && existing.name.endsWith(".filamat")) {
                existing.delete()
            }
        }
    }

    /**
     * Loads a precomputed valley height & road-distance grid matching [specHash] from disk,
     * or invokes [compute] and caches the binary result. Stale `valley_grid_*.bin` files are deleted.
     */
    fun loadOrComputeValleyGrid(
        specSignature: String,
        expectedSide: Int,
        compute: () -> EnvironmentBuilder.PrecomputedValleyGrid
    ): EnvironmentBuilder.PrecomputedValleyGrid {
        val hash = sha256Hex(specSignature).take(16)
        val target = File(worldDir, "valley_grid_${hash}.bin")
        val expectedLength = expectedSide * expectedSide

        if (target.isFile && target.length() > 16L) {
            val loaded = tryReadValleyGrid(target, expectedLength)
            if (loaded != null) {
                _valleyGridCacheHit = true
                return loaded
            }
            target.delete()
        }

        _valleyGridCacheHit = false
        val computed = compute()
        if (computed.heightGrid.size == expectedLength && computed.distRoadGrid.size == expectedLength) {
            worldDir.listFiles()?.forEach { existing ->
                if (existing.name.startsWith("valley_grid_") &&
                    existing.name.endsWith(".bin") &&
                    existing.name != target.name
                ) {
                    existing.delete()
                }
            }
            writeValleyGrid(target, expectedSide, computed)
            _valleyGridCacheWrites++
        }
        return computed
    }

    /**
     * Persistent cache helper for externally fetched 3D assets (GLB/GLTF/textures).
     * - If [expectedSha256] is provided and matches the verified cached file, reuses disk bytes immediately
     *   with zero HTTP requests.
     * - Otherwise sends conditional HTTP headers (`If-None-Match` / `If-Modified-Since`) and reuses
     *   cached bytes on `304 Not Modified`, or updates & invalidates stale entries on `200 OK`.
     */
    fun fetchExternalAssetWithCache(
        url: String,
        expectedSha256: String? = null
    ): ByteArray {
        val urlKey = sha256Hex(url).take(20)
        val dataFile = File(externalDir, "${urlKey}.bin")
        val metaFile = File(externalDir, "${urlKey}.meta")

        val meta = Properties()
        if (metaFile.isFile) {
            try {
                metaFile.inputStream().use { meta.load(it) }
            } catch (_: Throwable) {
                meta.clear()
            }
        }

        val cachedHash = meta.getProperty("sha256")
        if (dataFile.isFile && cachedHash != null) {
            val cachedBytes = dataFile.readBytes()
            val actualHash = sha256Hex(cachedBytes)
            if (actualHash.equals(cachedHash, ignoreCase = true)) {
                if (expectedSha256 != null && expectedSha256.equals(actualHash, ignoreCase = true)) {
                    _externalCacheHits++
                    _externalBytesReused += cachedBytes.size
                    return cachedBytes
                }
                val result = httpFetcher.fetch(
                    url = url,
                    ifNoneMatch = meta.getProperty("etag"),
                    ifModifiedSince = meta.getProperty("lastModified")
                )
                if (result.statusCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    _externalCacheHits++
                    _externalBytesReused += cachedBytes.size
                    return cachedBytes
                }
                if (result.statusCode in 200..299 && result.bytes != null) {
                    val freshHash = sha256Hex(result.bytes)
                    if (expectedSha256 != null && !expectedSha256.equals(freshHash, ignoreCase = true)) {
                        error("Downloaded asset hash mismatch for $url")
                    }
                    persistExternalEntry(dataFile, metaFile, result, freshHash)
                    _externalCacheMisses++
                    return result.bytes
                }
                // Offline fallback to verified cached copy if server is unreachable
                _externalCacheHits++
                _externalBytesReused += cachedBytes.size
                return cachedBytes
            } else {
                // Corrupt cache entry: invalidate before downloading
                dataFile.delete()
                metaFile.delete()
            }
        }

        val fresh = httpFetcher.fetch(url, ifNoneMatch = null, ifModifiedSince = null)
        val freshBytes = fresh.bytes ?: error("Failed to download asset from $url (status=${fresh.statusCode})")
        val freshHash = sha256Hex(freshBytes)
        if (expectedSha256 != null && !expectedSha256.equals(freshHash, ignoreCase = true)) {
            error("Downloaded asset hash mismatch for $url")
        }
        persistExternalEntry(dataFile, metaFile, fresh, freshHash)
        _externalCacheMisses++
        return freshBytes
    }

    private fun persistExternalEntry(
        dataFile: File,
        metaFile: File,
        result: ExternalHttpFetcher.FetchResult,
        sha256: String
    ) {
        val bytes = result.bytes ?: return
        writeBytesAtomically(dataFile, bytes)
        val props = Properties().apply {
            setProperty("sha256", sha256)
            setProperty("size", bytes.size.toString())
            if (!result.eTag.isNullOrBlank()) setProperty("etag", result.eTag)
            if (!result.lastModified.isNullOrBlank()) setProperty("lastModified", result.lastModified)
        }
        val tmpMeta = File(metaFile.parentFile, "${metaFile.name}.tmp")
        tmpMeta.outputStream().use { props.store(it, "ExternalAssetCache") }
        if (metaFile.exists()) metaFile.delete()
        tmpMeta.renameTo(metaFile)
    }

    private fun tryReadValleyGrid(
        file: File,
        expectedLength: Int
    ): EnvironmentBuilder.PrecomputedValleyGrid? {
        return try {
            DataInputStream(BufferedInputStream(file.inputStream(), 16 * 1024)).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                val count = input.readInt()
                if (magic != VALLEY_MAGIC || version != VALLEY_FORMAT_VERSION || count != expectedLength) {
                    return null
                }
                val heights = FloatArray(count)
                val dists = FloatArray(count)
                for (i in 0 until count) heights[i] = input.readFloat()
                for (i in 0 until count) dists[i] = input.readFloat()
                EnvironmentBuilder.PrecomputedValleyGrid(heights, dists)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeValleyGrid(
        target: File,
        gridSide: Int,
        grid: EnvironmentBuilder.PrecomputedValleyGrid
    ) {
        val count = gridSide * gridSide
        val tmp = File(target.parentFile, "${target.name}.tmp")
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 16 * 1024)).use { out ->
            out.writeInt(VALLEY_MAGIC)
            out.writeInt(VALLEY_FORMAT_VERSION)
            out.writeInt(count)
            for (i in 0 until count) out.writeFloat(grid.heightGrid[i])
            for (i in 0 until count) out.writeFloat(grid.distRoadGrid[i])
        }
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    companion object {
        private const val VALLEY_MAGIC = 0x524C5647 // "RLVG"
        private const val VALLEY_FORMAT_VERSION = 1

        fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        fun toDirectNativeBuffer(bytes: ByteArray): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            buf.put(bytes)
            buf.flip()
            return buf
        }

        private fun sanitizeKey(raw: String): String =
            raw.replace(Regex("[^A-Za-z0-9_.-]"), "_")

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
