package com.example.environment

import android.content.res.AssetManager
import com.example.performance.GraphicsQuality
import com.example.track.Vec3
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Scene
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.FilamentInstance
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

data class InstancePlacement(
    val position: Vec3,
    val yawRadians: Float,
    val scale: Float,
    val pitchRadians: Float = 0f
)

/**
 * Loads and manages instanced external CC0 glTF/GLB models from Poly Haven via gltfio
 * (AssetLoader.createInstancedAsset + ResourceLoader + UbershaderProvider).
 *
 * Enhancements:
 * - Reads & LOD-optimizes GLB binaries off the Main thread via [prepareInstancedGlb]
 * - Supports zero-allocation spatial distance culling across all instanced environment groups
 * - Shares GPU vertex/index buffers and PBR textures across all instances of each asset
 */
class ExternalModelManager(
    private val engine: Engine,
    private val assets: AssetManager
) {
    enum class CullCategory {
        PERMANENT_HORIZON,
        MID_PROP,
        DETAIL_PROP
    }

    class PreparedGlbBuffer(
        val assetPath: String,
        val placements: List<InstancePlacement>,
        val buffer: ByteBuffer,
        val byteSize: Long,
        val category: CullCategory,
        val castShadows: Boolean,
        val receiveShadows: Boolean
    )

    class PreparedHeroGlbBuffer(
        val assetPath: String,
        val buffer: ByteBuffer,
        val byteSize: Long
    )

    class InstancedEntry(
        val instance: FilamentInstance,
        val posX: Float,
        val posZ: Float,
        var inScene: Boolean
    )

    data class InstancedGroup(
        val assetPath: String,
        val asset: FilamentAsset,
        val entries: List<InstancedEntry>,
        val category: CullCategory,
        var tierVisible: Boolean = true
    ) {
        val instances: List<FilamentInstance>
            get() = entries.map { it.instance }
    }

    class LazyInstancedGroup(
        val assetPath: String,
        val placements: List<InstancePlacement>,
        val assetByteSize: Long,
        val category: CullCategory = CullCategory.MID_PROP,
        val castShadows: Boolean = false,
        val receiveShadows: Boolean = true,
        var group: InstancedGroup? = null,
        @Volatile var isMaterializing: Boolean = false
    ) {
        val isLoaded: Boolean
            get() = group != null
    }

    private val materialProvider = UbershaderProvider(engine)
    private val assetLoader = AssetLoader(engine, materialProvider, EntityManager.get())
    private val resourceLoader = ResourceLoader(engine)

    private val loadedGroups = mutableListOf<InstancedGroup>()
    private val loadedHeroAssets = mutableListOf<FilamentAsset>()
    private val heroAssetsByPath = mutableMapOf<String, FilamentAsset>()
    private val lazyGroupRegistry = mutableListOf<LazyInstancedGroup>()

    @Volatile var bytesLoadedNow: Long = 0L
        private set
    @Volatile var bytesDeferredAtStartup: Long = 0L
        private set
    @Volatile var heroReuseHits: Int = 0
        private set
    @Volatile var lazyGroupsMaterialized: Int = 0
        private set

    fun assetExists(assetPath: String): Boolean = AssetDependencyManifest.assetExists(assets, assetPath)

    fun resolveHeroAssetPath(preferredPath: String): String? {
        if (assetExists(preferredPath)) return preferredPath
        val inVehiclesDir = try {
            assets.list("vehicles")?.firstOrNull { it.endsWith(".glb", ignoreCase = true) }
        } catch (_: Throwable) {
            null
        }
        if (inVehiclesDir != null) return "vehicles/$inVehiclesDir"

        val inRootDir = try {
            assets.list("")?.firstOrNull {
                it.endsWith(".glb", ignoreCase = true) &&
                    (it.contains("lamborghini", ignoreCase = true) ||
                        it.contains("sian", ignoreCase = true) ||
                        it.contains("car", ignoreCase = true) ||
                        it.contains("vehicle", ignoreCase = true))
            }
        } catch (_: Throwable) {
            null
        }
        return inRootDir
    }

    fun registerDeferredGroup(
        assetPath: String,
        placements: List<InstancePlacement>,
        category: CullCategory = CullCategory.MID_PROP,
        castShadows: Boolean = false,
        receiveShadows: Boolean = true
    ): LazyInstancedGroup? {
        if (placements.isEmpty()) return null
        val size = queryAssetByteSize(assetPath)
        bytesDeferredAtStartup += size
        return LazyInstancedGroup(
            assetPath = assetPath,
            placements = placements,
            assetByteSize = size,
            category = category,
            castShadows = castShadows,
            receiveShadows = receiveShadows,
            group = null
        ).also { lazyGroupRegistry.add(it) }
    }

    /**
     * Reads & runtime-optimizes GLB bytes on `Dispatchers.IO` into a direct native [ByteBuffer]
     * so Filament `AssetLoader` upload on the Main thread touches zero disk I/O or decimation CPU.
     */
    suspend fun prepareInstancedGlb(
        assetPath: String,
        placements: List<InstancePlacement>,
        cacheManager: AssetCacheManager?,
        quality: GraphicsQuality,
        category: CullCategory,
        castShadows: Boolean = false,
        receiveShadows: Boolean = true
    ): PreparedGlbBuffer? = withContext(Dispatchers.IO) {
        if (placements.isEmpty() || !assetExists(assetPath)) return@withContext null
        val rawBytes = assets.open(assetPath).use { it.readBytes() }
        val profile = GlbRuntimeOptimizer.profileFor(assetPath, quality)
        val finalBytes = if (profile != null) {
            cacheManager?.loadOrOptimizeGlb(assetPath, rawBytes, profile)
                ?: GlbRuntimeOptimizer.optimizeGlb(rawBytes, profile)
        } else {
            rawBytes
        }
        val buf = ByteBuffer.allocateDirect(finalBytes.size).order(ByteOrder.nativeOrder())
        buf.put(finalBytes)
        buf.flip()
        PreparedGlbBuffer(
            assetPath = assetPath,
            placements = placements,
            buffer = buf,
            byteSize = finalBytes.size.toLong(),
            category = category,
            castShadows = castShadows,
            receiveShadows = receiveShadows
        )
    }

    fun uploadPreparedGroup(
        prepared: PreparedGlbBuffer,
        scene: Scene,
        addToSceneInitially: Boolean = true
    ): InstancedGroup? {
        if (prepared.placements.isEmpty()) return null
        bytesLoadedNow += prepared.byteSize

        val instanceArray = arrayOfNulls<FilamentInstance>(prepared.placements.size)
        val primaryAsset = assetLoader.createInstancedAsset(prepared.buffer, instanceArray) ?: return null
        resourceLoader.loadResources(primaryAsset)
        primaryAsset.releaseSourceData()

        val tm = engine.transformManager
        val rm = engine.renderableManager
        val entries = ArrayList<InstancedEntry>(prepared.placements.size)
        val mat = FloatArray(16)

        for (i in prepared.placements.indices) {
            val inst = instanceArray[i] ?: continue
            val p = prepared.placements[i]
            buildTrsMatrix(p.position, p.yawRadians, p.pitchRadians, p.scale, mat)
            val tInst = tm.getInstance(inst.root)
            if (tInst != 0) {
                tm.setTransform(tInst, mat)
            }
            val ents = inst.entities
            for (e in ents) {
                val rInst = rm.getInstance(e)
                if (rInst != 0) {
                    rm.setCastShadows(rInst, prepared.castShadows)
                    rm.setReceiveShadows(rInst, prepared.receiveShadows)
                    rm.setCulling(rInst, true)
                }
            }
            if (addToSceneInitially) {
                scene.addEntities(ents)
            }
            entries.add(
                InstancedEntry(
                    instance = inst,
                    posX = p.position.x,
                    posZ = p.position.z,
                    inScene = addToSceneInitially
                )
            )
        }

        val group = InstancedGroup(
            assetPath = prepared.assetPath,
            asset = primaryAsset,
            entries = entries,
            category = prepared.category,
            tierVisible = addToSceneInitially
        )
        loadedGroups.add(group)
        return group
    }

    suspend fun materializeLazyGroupAsync(
        scene: Scene,
        lazyGroup: LazyInstancedGroup,
        cacheManager: AssetCacheManager?,
        quality: GraphicsQuality,
        visibleAfterLoad: Boolean,
        isAborted: () -> Boolean
    ): InstancedGroup? {
        lazyGroup.group?.let { existing ->
            if (!isAborted()) {
                setGroupVisible(scene, existing, visibleAfterLoad)
            }
            return existing
        }
        if (lazyGroup.isMaterializing) return null
        lazyGroup.isMaterializing = true
        return try {
            val prepared = prepareInstancedGlb(
                assetPath = lazyGroup.assetPath,
                placements = lazyGroup.placements,
                cacheManager = cacheManager,
                quality = quality,
                category = lazyGroup.category,
                castShadows = lazyGroup.castShadows,
                receiveShadows = lazyGroup.receiveShadows
            ) ?: return null
            if (isAborted()) return null
            val uploaded = uploadPreparedGroup(
                prepared = prepared,
                scene = scene,
                addToSceneInitially = visibleAfterLoad
            )
            if (uploaded != null) {
                lazyGroup.group = uploaded
                lazyGroupsMaterialized++
            }
            uploaded
        } finally {
            lazyGroup.isMaterializing = false
        }
    }

    fun ensureGroupVisible(
        scene: Scene,
        lazyGroup: LazyInstancedGroup,
        visible: Boolean,
        cacheManager: AssetCacheManager? = null,
        quality: GraphicsQuality = GraphicsQuality.MEDIUM
    ) {
        if (!visible) {
            lazyGroup.group?.let { setGroupVisible(scene, it, false) }
            return
        }
        val existing = lazyGroup.group
        if (existing != null) {
            setGroupVisible(scene, existing, true)
            return
        }
        val loaded = loadInstancedGlb(
            assetPath = lazyGroup.assetPath,
            placements = lazyGroup.placements,
            scene = scene,
            addToSceneInitially = true,
            cacheManager = cacheManager,
            quality = quality,
            category = lazyGroup.category,
            castShadows = lazyGroup.castShadows,
            receiveShadows = lazyGroup.receiveShadows
        )
        if (loaded != null) {
            lazyGroup.group = loaded
            lazyGroupsMaterialized++
        }
    }

    private fun queryAssetByteSize(assetPath: String): Long {
        return try {
            assets.openFd(assetPath).use { it.length }
        } catch (_: Throwable) {
            try {
                assets.open(assetPath).use { it.available().toLong() }
            } catch (_: Throwable) {
                0L
            }
        }
    }

    suspend fun prepareHeroAsset(
        assetPath: String,
        cacheManager: AssetCacheManager?,
        quality: GraphicsQuality
    ): PreparedHeroGlbBuffer? = withContext(Dispatchers.IO) {
        if (!assetExists(assetPath)) return@withContext null
        val rawBytes = assets.open(assetPath).use { it.readBytes() }
        val profile = GlbRuntimeOptimizer.profileFor(assetPath, quality)
        val finalBytes = if (profile != null) {
            cacheManager?.loadOrOptimizeGlb(assetPath, rawBytes, profile)
                ?: GlbRuntimeOptimizer.optimizeGlb(rawBytes, profile)
        } else {
            rawBytes
        }
        val buf = ByteBuffer.allocateDirect(finalBytes.size).order(ByteOrder.nativeOrder())
        buf.put(finalBytes)
        buf.flip()
        PreparedHeroGlbBuffer(
            assetPath = assetPath,
            buffer = buf,
            byteSize = finalBytes.size.toLong()
        )
    }

    fun uploadPreparedHeroAsset(
        prepared: PreparedHeroGlbBuffer,
        scene: Scene,
        addToSceneInitially: Boolean = true
    ): FilamentAsset? {
        heroAssetsByPath[prepared.assetPath]?.let { existing ->
            heroReuseHits++
            if (addToSceneInitially) {
                scene.addEntities(existing.entities)
            }
            return existing
        }

        bytesLoadedNow += prepared.byteSize
        val asset = assetLoader.createAsset(prepared.buffer) ?: return null
        resourceLoader.loadResources(asset)
        asset.releaseSourceData()
        if (addToSceneInitially) {
            scene.addEntities(asset.entities)
        }
        loadedHeroAssets.add(asset)
        heroAssetsByPath[prepared.assetPath] = asset
        return asset
    }

    fun loadHeroAsset(
        assetPath: String,
        scene: Scene,
        addToSceneInitially: Boolean = true
    ): FilamentAsset? {
        heroAssetsByPath[assetPath]?.let { existing ->
            heroReuseHits++
            if (addToSceneInitially) {
                scene.addEntities(existing.entities)
            }
            return existing
        }

        if (!assetExists(assetPath)) {
            return null
        }

        val bytes = assets.open(assetPath).use { it.readBytes() }
        bytesLoadedNow += bytes.size
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.flip()

        val asset = assetLoader.createAsset(buffer) ?: return null
        resourceLoader.loadResources(asset)
        asset.releaseSourceData()
        if (addToSceneInitially) {
            scene.addEntities(asset.entities)
        }
        loadedHeroAssets.add(asset)
        heroAssetsByPath[assetPath] = asset
        return asset
    }

    fun loadInstancedGlb(
        assetPath: String,
        placements: List<InstancePlacement>,
        scene: Scene,
        addToSceneInitially: Boolean = true,
        cacheManager: AssetCacheManager? = null,
        quality: GraphicsQuality = GraphicsQuality.MEDIUM,
        category: CullCategory = CullCategory.PERMANENT_HORIZON,
        castShadows: Boolean = false,
        receiveShadows: Boolean = true
    ): InstancedGroup? {
        if (placements.isEmpty() || !assetExists(assetPath)) return null

        val rawBytes = assets.open(assetPath).use { it.readBytes() }
        val profile = GlbRuntimeOptimizer.profileFor(assetPath, quality)
        val finalBytes = if (profile != null) {
            cacheManager?.loadOrOptimizeGlb(assetPath, rawBytes, profile)
                ?: GlbRuntimeOptimizer.optimizeGlb(rawBytes, profile)
        } else {
            rawBytes
        }
        val buffer = ByteBuffer.allocateDirect(finalBytes.size).order(ByteOrder.nativeOrder())
        buffer.put(finalBytes)
        buffer.flip()

        return uploadPreparedGroup(
            prepared = PreparedGlbBuffer(
                assetPath = assetPath,
                placements = placements,
                buffer = buffer,
                byteSize = finalBytes.size.toLong(),
                category = category,
                castShadows = castShadows,
                receiveShadows = receiveShadows
            ),
            scene = scene,
            addToSceneInitially = addToSceneInitially
        )
    }

    fun setGroupVisible(scene: Scene, group: InstancedGroup?, visible: Boolean) {
        group ?: return
        if (group.tierVisible == visible) return
        group.tierVisible = visible
        val entries = group.entries
        for (i in entries.indices) {
            val entry = entries[i]
            if (!visible && entry.inScene) {
                scene.removeEntities(entry.instance.entities)
                entry.inScene = false
            } else if (visible && !entry.inScene) {
                scene.addEntities(entry.instance.entities)
                entry.inScene = true
            }
        }
    }

    /**
     * Zero-allocation incremental spatial + forward view-cone culling for instanced props.
     * Hides off-range roadside props/foliage outside [maxMidDistSq] / [maxDetailDistSq], plus
     * far behind-camera props when [camFwdX]/[camFwdZ] are provided.
     */
    fun updateDistanceCulling(
        scene: Scene,
        camX: Float,
        camZ: Float,
        maxMidDistSq: Float,
        maxDetailDistSq: Float,
        camFwdX: Float = 0f,
        camFwdZ: Float = 0f
    ) {
        val useConeCull = (camFwdX * camFwdX + camFwdZ * camFwdZ) > 0.5f
        for (g in loadedGroups.indices) {
            val group = loadedGroups[g]
            if (group.category == CullCategory.PERMANENT_HORIZON) continue
            val entries = group.entries
            if (!group.tierVisible) {
                for (i in entries.indices) {
                    val entry = entries[i]
                    if (entry.inScene) {
                        scene.removeEntities(entry.instance.entities)
                        entry.inScene = false
                    }
                }
                continue
            }
            val limitSq = if (group.category == CullCategory.MID_PROP) maxMidDistSq else maxDetailDistSq
            val rearGuardSq = 28f * 28f
            for (i in entries.indices) {
                val entry = entries[i]
                val dx = entry.posX - camX
                val dz = entry.posZ - camZ
                val distSq = dx * dx + dz * dz
                val shouldShow = if (distSq > limitSq) {
                    false
                } else if (useConeCull && distSq > rearGuardSq) {
                    val invDist = 1f / kotlin.math.sqrt(distSq)
                    (dx * camFwdX + dz * camFwdZ) * invDist > -0.38f
                } else {
                    true
                }
                if (shouldShow != entry.inScene) {
                    if (shouldShow) {
                        scene.addEntities(entry.instance.entities)
                    } else {
                        scene.removeEntities(entry.instance.entities)
                    }
                    entry.inScene = shouldShow
                }
            }
        }
    }

    fun loadedInstanceStats(): Pair<Int, Int> {
        var total = 0
        var active = 0
        for (g in loadedGroups.indices) {
            val entries = loadedGroups[g].entries
            total += entries.size
            for (i in entries.indices) {
                if (entries[i].inScene) active++
            }
        }
        return active to total
    }

    fun destroy(scene: Scene) {
        resourceLoader.asyncCancelLoad()
        for (group in loadedGroups) {
            for (entry in group.entries) {
                if (entry.inScene) {
                    scene.removeEntities(entry.instance.entities)
                    entry.inScene = false
                }
            }
            scene.removeEntities(group.asset.entities)
            assetLoader.destroyAsset(group.asset)
        }
        loadedGroups.clear()
        lazyGroupRegistry.clear()
        for (hero in loadedHeroAssets) {
            scene.removeEntities(hero.entities)
            assetLoader.destroyAsset(hero)
        }
        loadedHeroAssets.clear()
        heroAssetsByPath.clear()
        resourceLoader.destroy()
        assetLoader.destroy()
        materialProvider.destroy()
    }

    private fun buildTrsMatrix(
        pos: Vec3,
        yaw: Float,
        pitch: Float,
        scale: Float,
        out: FloatArray
    ) {
        val cy = cos(yaw); val sy = sin(yaw)
        val cp = cos(pitch); val sp = sin(pitch)

        out[0] = cy * scale
        out[1] = 0f
        out[2] = -sy * scale
        out[3] = 0f

        out[4] = sy * sp * scale
        out[5] = cp * scale
        out[6] = cy * sp * scale
        out[7] = 0f

        out[8] = sy * cp * scale
        out[9] = -sp * scale
        out[10] = cy * cp * scale
        out[11] = 0f

        out[12] = pos.x
        out[13] = pos.y
        out[14] = pos.z
        out[15] = 1f
    }
}
