package com.example.environment

import android.content.res.AssetManager

/**
 * Dependency & load-tier manifest for all bundled 3D models, textures, and skybox binaries.
 * Tracks which assets are required immediately at startup vs lazily materialized on quality upgrade,
 * without altering any bundled asset files or AssetCredits entries.
 */
object AssetDependencyManifest {

    enum class LoadTier {
        CORE_TEXTURE,
        CORE_SKYBOX,
        CORE_VEHICLE,
        CORE_ENVIRONMENT_GLB,
        MID_QUALITY_GLB,
        DETAIL_QUALITY_GLB
    }

    data class AssetEntry(
        val assetPath: String,
        val tier: LoadTier
    )

    val entries: List<AssetEntry> = listOf(
        // Hero vehicle GLB (required immediately)
        AssetEntry("vehicles/lamborghini_sian_fkp37.glb", LoadTier.CORE_VEHICLE),

        // Core permanent environment GLBs (visible in LOW / MEDIUM / HIGH)
        AssetEntry("models/mountainside.glb", LoadTier.CORE_ENVIRONMENT_GLB),
        AssetEntry("models/concrete_road_barrier.glb", LoadTier.CORE_ENVIRONMENT_GLB),

        // Mid-tier GLBs (loaded in MEDIUM & HIGH; lazy-deferred when starting in LOW)
        AssetEntry("models/modular_chainlink_fence.glb", LoadTier.MID_QUALITY_GLB),
        AssetEntry("models/street_lamp_01.glb", LoadTier.MID_QUALITY_GLB),
        AssetEntry("models/rock_moss_set_01.glb", LoadTier.MID_QUALITY_GLB),
        AssetEntry("models/boulder_01.glb", LoadTier.MID_QUALITY_GLB),
        AssetEntry("models/shrub_02.glb", LoadTier.MID_QUALITY_GLB),

        // Detail-tier GLBs (lazy-deferred at default MEDIUM/LOW startup; materialized on HIGH)
        AssetEntry("models/rock_07.glb", LoadTier.DETAIL_QUALITY_GLB),
        AssetEntry("models/shrub_03.glb", LoadTier.DETAIL_QUALITY_GLB),
        AssetEntry("models/fern_02.glb", LoadTier.DETAIL_QUALITY_GLB),
        AssetEntry("models/grass_medium_02.glb", LoadTier.DETAIL_QUALITY_GLB),
        AssetEntry("models/tree_stump_01.glb", LoadTier.DETAIL_QUALITY_GLB),

        // Skybox & IBL cubemap
        AssetEntry("textures/alpine_sky_128.bin", LoadTier.CORE_SKYBOX),

        // PBR textures referenced by materials & credits
        AssetEntry("textures/asphalt_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/asphalt_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/asphalt_arm.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/grass_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/grass_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/grass_arm.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/meadow_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/meadow_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/meadow_arm.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/rock_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/rock_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/rock_arm.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/pine_bark_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/pine_bark_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/pine_twig_rgba.png", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/pine_twig_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/fir_bark_diff.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/fir_bark_nor.jpg", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/fir_twig_rgba.png", LoadTier.CORE_TEXTURE),
        AssetEntry("textures/fir_twig_nor.jpg", LoadTier.CORE_TEXTURE)
    )

    data class VerifiedAssetDigest(
        val assetPath: String,
        val tier: LoadTier,
        val byteSize: Long,
        val sha256: String
    )

    fun assetExists(assets: AssetManager, assetPath: String): Boolean {
        return try {
            assets.open(assetPath).close()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun verifyPresentAssets(assets: AssetManager): List<VerifiedAssetDigest> {
        return entries.mapNotNull { entry ->
            if (!assetExists(assets, entry.assetPath)) return@mapNotNull null
            val bytes = assets.open(entry.assetPath).use { it.readBytes() }
            VerifiedAssetDigest(
                assetPath = entry.assetPath,
                tier = entry.tier,
                byteSize = bytes.size.toLong(),
                sha256 = AssetCacheManager.sha256Hex(bytes)
            )
        }
    }

    fun verifyAllAndDigest(assets: AssetManager): List<VerifiedAssetDigest> {
        return entries.map { entry ->
            val bytes = assets.open(entry.assetPath).use { it.readBytes() }
            VerifiedAssetDigest(
                assetPath = entry.assetPath,
                tier = entry.tier,
                byteSize = bytes.size.toLong(),
                sha256 = AssetCacheManager.sha256Hex(bytes)
            )
        }
    }
}
