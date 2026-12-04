package com.example.environment

import android.content.res.AssetManager
import com.example.track.Vec3
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Scene
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.FilamentInstance
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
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
 * Shares GPU vertex/index buffers and PBR textures across all instances of each asset.
 */
class ExternalModelManager(
    private val engine: Engine,
    private val assets: AssetManager
) {
    private val materialProvider = UbershaderProvider(engine)
    private val assetLoader = AssetLoader(engine, materialProvider, EntityManager.get())
    private val resourceLoader = ResourceLoader(engine)

    private val loadedGroups = mutableListOf<InstancedGroup>()
    private val loadedHeroAssets = mutableListOf<FilamentAsset>()
    private val heroAssetsByPath = mutableMapOf<String, FilamentAsset>()
    private val lazyGroupRegistry = mutableListOf<LazyInstancedGroup>()

    var bytesLoadedNow: Long = 0L
        private set
    var bytesDeferredAtStartup: Long = 0L
        private set
    var heroReuseHits: Int = 0
        private set
    var lazyGroupsMaterialized: Int = 0
        private set

    data class InstancedGroup(
        val asset: FilamentAsset,
        val instances: List<FilamentInstance>,
        var isVisibleInScene: Boolean = true
    )

    class LazyInstancedGroup(
        val assetPath: String,
        val placements: List<InstancePlacement>,
        val assetByteSize: Long,
        var group: InstancedGroup? = null
    ) {
        val isLoaded: Boolean
            get() = group != null
    }

    fun registerDeferredGroup(
        assetPath: String,
        placements: List<InstancePlacement>
    ): LazyInstancedGroup? {
        if (placements.isEmpty()) return null
        val size = queryAssetByteSize(assetPath)
        bytesDeferredAtStartup += size
        return LazyInstancedGroup(
            assetPath = assetPath,
            placements = placements,
            assetByteSize = size,
            group = null
        ).also { lazyGroupRegistry.add(it) }
    }

    fun ensureGroupVisible(
        scene: Scene,
        lazyGroup: LazyInstancedGroup,
        visible: Boolean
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
            addToSceneInitially = true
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
        addToSceneInitially: Boolean = true
    ): InstancedGroup? {
        if (placements.isEmpty()) return null

        val bytes = assets.open(assetPath).use { it.readBytes() }
        bytesLoadedNow += bytes.size
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.flip()

        val instanceArray = arrayOfNulls<FilamentInstance>(placements.size)
        val primaryAsset = assetLoader.createInstancedAsset(buffer, instanceArray) ?: return null
        resourceLoader.loadResources(primaryAsset)
        primaryAsset.releaseSourceData()

        val tm = engine.transformManager
        val outInstances = ArrayList<FilamentInstance>(placements.size)
        val mat = FloatArray(16)

        for (i in placements.indices) {
            val inst = instanceArray[i] ?: continue
            val p = placements[i]
            buildTrsMatrix(p.position, p.yawRadians, p.pitchRadians, p.scale, mat)
            val tInst = tm.getInstance(inst.root)
            if (tInst != 0) {
                tm.setTransform(tInst, mat)
            }
            if (addToSceneInitially) {
                scene.addEntities(inst.entities)
            }
            outInstances.add(inst)
        }

        val group = InstancedGroup(primaryAsset, outInstances, isVisibleInScene = addToSceneInitially)
        loadedGroups.add(group)
        return group
    }

    fun setGroupVisible(scene: Scene, group: InstancedGroup?, visible: Boolean) {
        group ?: return
        if (group.isVisibleInScene == visible) return
        group.isVisibleInScene = visible
        for (inst in group.instances) {
            if (visible) {
                scene.addEntities(inst.entities)
            } else {
                scene.removeEntities(inst.entities)
            }
        }
    }

    fun destroy(scene: Scene) {
        resourceLoader.asyncCancelLoad()
        for (group in loadedGroups) {
            for (inst in group.instances) {
                scene.removeEntities(inst.entities)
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

        // R_y(yaw) * R_x(pitch) * scale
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
