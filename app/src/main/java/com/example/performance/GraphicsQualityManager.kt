package com.example.performance

import com.example.environment.EnvironmentEntities
import com.example.environment.ExternalModelManager
import com.google.android.filament.Engine
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.View

enum class GraphicsQuality(val label: String) {
    ULTRA("ULTRA"),
    HIGH("HIGH"),
    MEDIUM("MED"),
    LOW("LOW")
}

data class PerformanceTelemetry(
    val fps: Int = 60,
    val frameTimeMs: Float = 16.6f,
    val quality: GraphicsQuality = GraphicsQuality.MEDIUM,
    val fpsMode: TargetFpsMode = TargetFpsMode.AUTO
)

data class QualityTierRenderConfig(
    val forestCullDist: Float,
    val midPropCullDistSq: Float,
    val detailPropCullDistSq: Float,
    val showMid: Boolean,
    val showDetail: Boolean,
    val shadowCastEnabled: Boolean,
    val shadowMapSize: Int,
    val shadowCascades: Int,
    val shadowFar: Float
)

/**
 * Configures Filament rendering quality presets tailored from budget 3–4GB devices
 * (e.g., Snapdragon 680 / Adreno 610) up to flagship ULTRA GPUs, balancing crisp visual
 * fidelity, distance culling, shadow cascades, and consistent 30/60 FPS pacing.
 */
object GraphicsQualityManager {

    fun configFor(preset: GraphicsQuality): QualityTierRenderConfig = when (preset) {
        GraphicsQuality.ULTRA -> QualityTierRenderConfig(
            forestCullDist = 520f,
            midPropCullDistSq = 360f * 360f,
            detailPropCullDistSq = 210f * 210f,
            showMid = true,
            showDetail = true,
            shadowCastEnabled = true,
            shadowMapSize = 2048,
            shadowCascades = 4,
            shadowFar = 220f
        )
        GraphicsQuality.HIGH -> QualityTierRenderConfig(
            forestCullDist = 440f,
            midPropCullDistSq = 300f * 300f,
            detailPropCullDistSq = 165f * 165f,
            showMid = true,
            showDetail = true,
            shadowCastEnabled = true,
            shadowMapSize = 2048,
            shadowCascades = 3,
            shadowFar = 185f
        )
        GraphicsQuality.MEDIUM -> QualityTierRenderConfig(
            forestCullDist = 340f,
            midPropCullDistSq = 220f * 220f,
            detailPropCullDistSq = 115f * 115f,
            showMid = true,
            showDetail = false,
            shadowCastEnabled = true,
            shadowMapSize = 1024,
            shadowCascades = 2,
            shadowFar = 125f
        )
        GraphicsQuality.LOW -> QualityTierRenderConfig(
            forestCullDist = 250f,
            midPropCullDistSq = 150f * 150f,
            detailPropCullDistSq = 80f * 80f,
            showMid = false,
            showDetail = false,
            shadowCastEnabled = false,
            shadowMapSize = 512,
            shadowCascades = 1,
            shadowFar = 80f
        )
    }

    fun nextFpsMode(current: TargetFpsMode): TargetFpsMode = when (current) {
        TargetFpsMode.AUTO -> TargetFpsMode.FPS_60
        TargetFpsMode.FPS_60 -> TargetFpsMode.FPS_30
        TargetFpsMode.FPS_30 -> TargetFpsMode.AUTO
    }

    fun applyQuality(
        preset: GraphicsQuality,
        view: View,
        scene: Scene,
        sunEntity: Int,
        lightManager: LightManager,
        envEntities: EnvironmentEntities?,
        externalModels: ExternalModelManager? = null,
        camX: Float = 0f,
        camZ: Float = 0f,
        materializeDeferredSync: Boolean = false,
        engine: Engine? = null,
        pbrMaterials: com.example.rendering.PbrMaterials? = null
    ) {
        val cfg = configFor(preset)
        when (preset) {
            GraphicsQuality.ULTRA -> {
                view.antiAliasing = View.AntiAliasing.FXAA
                view.dithering = View.Dithering.TEMPORAL
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.HIGH
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.HIGH
                    minScale = 0.94f
                    maxScale = 1.0f
                    sharpness = 0.80f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = true
                    radius = 0.42f
                    power = 1.0f
                    quality = View.QualityLevel.HIGH
                }
                view.bloomOptions = view.bloomOptions.apply {
                    enabled = true
                    strength = 0.14f
                    threshold = true
                }
            }

            GraphicsQuality.HIGH -> {
                view.antiAliasing = View.AntiAliasing.FXAA
                view.dithering = View.Dithering.TEMPORAL
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.HIGH
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.HIGH
                    minScale = 0.86f
                    maxScale = 1.0f
                    sharpness = 0.72f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = true
                    radius = 0.35f
                    power = 0.9f
                    quality = View.QualityLevel.LOW
                }
                view.bloomOptions = view.bloomOptions.apply {
                    enabled = false
                }
            }

            GraphicsQuality.MEDIUM -> {
                view.antiAliasing = View.AntiAliasing.FXAA
                view.dithering = View.Dithering.TEMPORAL
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.MEDIUM
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.MEDIUM
                    minScale = 0.72f
                    maxScale = 1.0f
                    sharpness = 0.75f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = false
                }
                view.bloomOptions = view.bloomOptions.apply {
                    enabled = false
                }
            }

            GraphicsQuality.LOW -> {
                view.antiAliasing = View.AntiAliasing.NONE
                view.dithering = View.Dithering.NONE
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.LOW
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.LOW
                    minScale = 0.56f
                    maxScale = 0.80f
                    sharpness = 0.65f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = false
                }
                view.bloomOptions = view.bloomOptions.apply {
                    enabled = false
                }
            }
        }

        pbrMaterials?.updateQuality(preset)
        configureSunShadows(engine, sunEntity, lightManager, cfg)
        applyVisibilityAndCulling(
            scene = scene,
            envEntities = envEntities,
            externalModels = externalModels,
            cfg = cfg,
            preset = preset,
            camX = camX,
            camZ = camZ,
            materializeDeferredSync = materializeDeferredSync
        )
    }

    private fun configureSunShadows(
        engine: Engine?,
        sunEntity: Int,
        lightManager: LightManager,
        cfg: QualityTierRenderConfig
    ) {
        val inst = lightManager.getInstance(sunEntity)
        if (inst == 0) return
        if (engine != null) {
            val dir = FloatArray(3)
            val color = FloatArray(3)
            lightManager.getDirection(inst, dir)
            lightManager.getColor(inst, color)
            val intensity = lightManager.getIntensity(inst)
            lightManager.destroy(sunEntity)
            LightManager.Builder(LightManager.Type.SUN)
                .color(color[0], color[1], color[2])
                .intensity(intensity)
                .direction(dir[0], dir[1], dir[2])
                .castShadows(cfg.shadowCastEnabled)
                .shadowOptions(
                    LightManager.ShadowOptions().apply {
                        mapSize = cfg.shadowMapSize
                        shadowCascades = cfg.shadowCascades
                        shadowFar = cfg.shadowFar
                    }
                )
                .build(engine, sunEntity)
        } else {
            lightManager.setShadowCaster(inst, cfg.shadowCastEnabled)
        }
    }

    private fun applyVisibilityAndCulling(
        scene: Scene,
        envEntities: EnvironmentEntities?,
        externalModels: ExternalModelManager?,
        cfg: QualityTierRenderConfig,
        preset: GraphicsQuality,
        camX: Float,
        camZ: Float,
        materializeDeferredSync: Boolean
    ) {
        envEntities?.updateForestCulling(
            scene = scene,
            camX = camX,
            camZ = camZ,
            showMid = cfg.showMid,
            showDetail = cfg.showDetail,
            maxDist = cfg.forestCullDist
        )
        if (externalModels != null && envEntities != null) {
            for (group in envEntities.externalMidGroups) {
                externalModels.setGroupVisible(scene, group, cfg.showMid)
            }
            for (group in envEntities.externalDetailGroups) {
                externalModels.setGroupVisible(scene, group, cfg.showDetail)
            }
            for (lazyGroup in envEntities.externalMidLazyGroups) {
                if (!cfg.showMid) {
                    externalModels.setGroupVisible(scene, lazyGroup.group, false)
                } else if (lazyGroup.group != null) {
                    externalModels.setGroupVisible(scene, lazyGroup.group, true)
                } else if (materializeDeferredSync) {
                    externalModels.ensureGroupVisible(scene, lazyGroup, true, quality = preset)
                }
            }
            for (lazyGroup in envEntities.externalDetailLazyGroups) {
                if (!cfg.showDetail) {
                    externalModels.setGroupVisible(scene, lazyGroup.group, false)
                } else if (lazyGroup.group != null) {
                    externalModels.setGroupVisible(scene, lazyGroup.group, true)
                } else if (materializeDeferredSync) {
                    externalModels.ensureGroupVisible(scene, lazyGroup, true, quality = preset)
                }
            }
            externalModels.updateDistanceCulling(
                scene = scene,
                camX = camX,
                camZ = camZ,
                maxMidDistSq = cfg.midPropCullDistSq,
                maxDetailDistSq = cfg.detailPropCullDistSq
            )
        }
    }
}

class FramePacingMonitor {
    private var frameCount = 0
    private var accumNs = 0L
    private var lastReportFps = 0
    private var lastReportMs = 16.6f

    fun recordFrame(dtNs: Long): Pair<Int, Float>? {
        frameCount++
        accumNs += dtNs
        if (accumNs >= 500_000_000L) { // Update UI every 0.5s to avoid unnecessary churn
            val avgNs = accumNs.toDouble() / frameCount.toDouble()
            lastReportMs = (avgNs / 1_000_000.0).toFloat()
            lastReportFps = (1_000_000_000.0 / avgNs).toInt().coerceIn(1, 120)
            frameCount = 0
            accumNs = 0L
            return lastReportFps to lastReportMs
        }
        return null
    }
}
