package com.example.performance

import android.app.ActivityManager
import android.content.Context
import android.os.Build

enum class TargetFpsMode(val label: String, val targetFps: Int) {
    AUTO("AUTO", 60),
    FPS_60("60", 60),
    FPS_30("30", 30)
}

data class DeviceCapabilityProfile(
    val totalRamMb: Long,
    val isLowRamDevice: Boolean,
    val cpuCores: Int,
    val memoryClassMb: Int,
    val recommendedQuality: GraphicsQuality,
    val recommendedFpsMode: TargetFpsMode
)

/**
 * Automatically inspects Android hardware capabilities (RAM, CPU cores, low-RAM flags, heap class)
 * to recommend an optimal initial [GraphicsQuality] preset and target frame-rate mode.
 */
object DeviceCapabilityDetector {

    fun detect(context: Context): DeviceCapabilityProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
        val isLowRam = am?.isLowRamDevice == true
        val memoryClassMb = am?.memoryClass ?: 128
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

        return classifyDevice(
            totalRamMb = totalRamMb,
            isLowRam = isLowRam,
            cpuCores = cores,
            memoryClassMb = memoryClassMb,
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    /**
     * Pure-JVM hardware classification logic for deterministic unit testing and runtime detection.
     */
    fun classifyDevice(
        totalRamMb: Long,
        isLowRam: Boolean,
        cpuCores: Int,
        memoryClassMb: Int,
        sdkInt: Int = 34
    ): DeviceCapabilityProfile {
        val quality = when {
            isLowRam || totalRamMb <= 4200L || memoryClassMb <= 192 || cpuCores <= 4 -> GraphicsQuality.LOW
            totalRamMb >= 7500L && cpuCores >= 8 && memoryClassMb >= 384 && sdkInt >= 29 -> GraphicsQuality.HIGH
            else -> GraphicsQuality.MEDIUM
        }

        val fpsMode = when (quality) {
            GraphicsQuality.LOW -> TargetFpsMode.FPS_30
            GraphicsQuality.MEDIUM -> TargetFpsMode.AUTO
            GraphicsQuality.HIGH, GraphicsQuality.ULTRA -> TargetFpsMode.FPS_60
        }

        return DeviceCapabilityProfile(
            totalRamMb = totalRamMb,
            isLowRamDevice = isLowRam,
            cpuCores = cpuCores,
            memoryClassMb = memoryClassMb,
            recommendedQuality = quality,
            recommendedFpsMode = fpsMode
        )
    }
}
