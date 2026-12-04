package com.example.performance

import com.example.environment.EnvironmentEntities
import com.example.environment.ExternalModelManager
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.View

enum class GraphicsQuality(val label: String) {
    HIGH("HIGH"),
    MEDIUM("MED"),
    LOW("LOW")
}

data class PerformanceTelemetry(
    val fps: Int = 60,
    val frameTimeMs: Float = 16.6f,
    val quality: GraphicsQuality = GraphicsQuality.MEDIUM
)

/**
 * Configures Filament rendering quality presets tailored for Snapdragon 680 / Redmi 10C
 * (4GB RAM, Adreno 610) up through higher-end GPUs, balancing visual fidelity and 60 FPS pacing.
 */
object GraphicsQualityManager {

    fun applyQuality(
        preset: GraphicsQuality,
        view: View,
        scene: Scene,
        sunEntity: Int,
        lightManager: LightManager,
        envEntities: EnvironmentEntities?,
        externalModels: ExternalModelManager? = null
    ) {
        when (preset) {
            GraphicsQuality.HIGH -> {
                view.antiAliasing = View.AntiAliasing.FXAA
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.HIGH
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.HIGH
                    minScale = 0.85f
                    maxScale = 1.0f
                    sharpness = 0.7f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = true
                    radius = 0.35f
                    power = 0.9f
                    quality = View.QualityLevel.LOW
                }
                setSunShadows(sunEntity, lightManager, enabled = true)
                setFoliageVisibility(scene, envEntities, externalModels, showMid = true, showDetail = true)
            }

            GraphicsQuality.MEDIUM -> {
                view.antiAliasing = View.AntiAliasing.FXAA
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
                setSunShadows(sunEntity, lightManager, enabled = true)
                setFoliageVisibility(scene, envEntities, externalModels, showMid = true, showDetail = false)
            }

            GraphicsQuality.LOW -> {
                view.antiAliasing = View.AntiAliasing.NONE
                view.renderQuality = view.renderQuality.apply {
                    hdrColorBuffer = View.QualityLevel.LOW
                }
                view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                    enabled = true
                    quality = View.QualityLevel.LOW
                    minScale = 0.58f
                    maxScale = 0.85f
                    sharpness = 0.65f
                }
                view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
                    enabled = false
                }
                setSunShadows(sunEntity, lightManager, enabled = false)
                setFoliageVisibility(scene, envEntities, externalModels, showMid = false, showDetail = false)
            }
        }
    }

    private fun setSunShadows(sunEntity: Int, lightManager: LightManager, enabled: Boolean) {
        val inst = lightManager.getInstance(sunEntity)
        if (inst != 0) {
            lightManager.setShadowCaster(inst, enabled)
        }
    }

    private fun setFoliageVisibility(
        scene: Scene,
        envEntities: EnvironmentEntities?,
        externalModels: ExternalModelManager?,
        showMid: Boolean,
        showDetail: Boolean
    ) {
        envEntities ?: return
        for (entity in envEntities.midFoliageEntities) {
            if (showMid) scene.addEntity(entity) else scene.removeEntity(entity)
        }
        for (entity in envEntities.detailFoliageEntities) {
            if (showDetail) scene.addEntity(entity) else scene.removeEntity(entity)
        }
        if (externalModels != null) {
            for (group in envEntities.externalMidGroups) {
                externalModels.setGroupVisible(scene, group, showMid)
            }
            for (group in envEntities.externalDetailGroups) {
                externalModels.setGroupVisible(scene, group, showDetail)
            }
            for (lazyGroup in envEntities.externalMidLazyGroups) {
                externalModels.ensureGroupVisible(scene, lazyGroup, showMid)
            }
            for (lazyGroup in envEntities.externalDetailLazyGroups) {
                externalModels.ensureGroupVisible(scene, lazyGroup, showDetail)
            }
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
