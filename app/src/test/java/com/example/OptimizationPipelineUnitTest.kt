package com.example

import com.example.audio.SynthAudioState
import com.example.audio.VehicleAudioEngine
import com.example.camera.ChaseCameraController
import com.example.environment.AssetCacheManager
import com.example.environment.AssetCredits
import com.example.environment.EnvironmentBuilder
import com.example.environment.GlbRuntimeOptimizer
import com.example.environment.ProceduralCircuitAssets
import com.example.map.CircuitMap
import com.example.performance.DeviceCapabilityDetector
import com.example.performance.GraphicsQuality
import com.example.performance.GraphicsQualityManager
import com.example.performance.TargetFpsMode
import com.example.physics.AtomicDrivingInputState
import com.example.physics.DrivingInput
import com.example.physics.Phase1VehicleController
import com.example.terrain.AlpineTerrain
import com.example.track.TrackSpline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class OptimizationPipelineUnitTest {

    private fun resolveAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("../app/src/main/assets")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Unable to locate app/src/main/assets from CWD=${File(".").absolutePath}")
    }

    @Test
    fun `all present 3D GLB models and textures validate cleanly and match AssetCredits`() {
        val assetsDir = resolveAssetsDir()
        val modelsDir = File(assetsDir, "models")
        val texturesDir = File(assetsDir, "textures")

        val glbFiles = modelsDir.listFiles { f -> f.isFile && f.extension == "glb" }
            ?.sortedBy { it.name }
            .orEmpty()
        assertEquals("Expected 12 environment GLB models", 12, glbFiles.size)

        val texFiles = texturesDir.listFiles { f -> f.isFile }
            ?.sortedBy { it.name }
            .orEmpty()
        assertEquals("Expected 21 bundled texture/cubemap files", 21, texFiles.size)

        val creditedFiles = AssetCredits.entries.flatMap { it.bundledFiles }.toSet()

        var totalSrcBytes = 0L
        var totalTris = 0
        var totalVerts = 0

        for (file in glbFiles) {
            val relPath = "models/${file.name}"
            assertTrue("Missing AssetCredits attribution for $relPath", creditedFiles.contains(relPath))

            val bytes = file.readBytes()
            val report = GlbRuntimeOptimizer.validateGlb(relPath, bytes)
            assertTrue("GLB validation failed for $relPath: ${report.error}", report.isValid)
            assertTrue("Expected vertices > 0 in $relPath", report.totalVertices > 0)
            assertTrue("Expected triangles > 0 in $relPath", report.totalTriangles > 0)
            assertTrue("Expected valid normals in $relPath", report.hasNormals)
            assertTrue("Expected valid UVs in $relPath", report.hasUvs)

            totalSrcBytes += report.byteSize
            totalTris += report.totalTriangles
            totalVerts += report.totalVertices
            println(
                "[ASSET_AUDIT] $relPath size=${report.byteSize}B verts=${report.totalVertices} " +
                    "tris=${report.totalTriangles} mats=${report.materialCount} imgs=${report.imageCount}"
            )
        }

        val heroFile = File(assetsDir, "vehicles/lamborghini_sian_fkp37.glb")
        assertTrue("Missing hero Lamborghini GLB at vehicles/lamborghini_sian_fkp37.glb", heroFile.isFile)
        assertTrue("Missing AssetCredits attribution for vehicles/lamborghini_sian_fkp37.glb", creditedFiles.contains("vehicles/lamborghini_sian_fkp37.glb"))
        val heroBytes = heroFile.readBytes()
        val heroReport = GlbRuntimeOptimizer.validateGlb("vehicles/lamborghini_sian_fkp37.glb", heroBytes)
        assertTrue("Hero Lamborghini GLB validation failed: ${heroReport.error}", heroReport.isValid)
        assertTrue("Expected hero normals", heroReport.hasNormals)
        assertTrue("Expected hero UVs", heroReport.hasUvs)
        println(
            "[ASSET_AUDIT] vehicles/lamborghini_sian_fkp37.glb size=${heroReport.byteSize}B verts=${heroReport.totalVertices} " +
                "tris=${heroReport.totalTriangles} mats=${heroReport.materialCount} imgs=${heroReport.imageCount}"
        )

        for (tex in texFiles) {
            val relPath = "textures/${tex.name}"
            assertTrue("Missing AssetCredits attribution for $relPath", creditedFiles.contains(relPath))
            assertTrue("Texture file empty: $relPath", tex.length() > 100L)
        }

        val cubemap = File(texturesDir, "alpine_sky_128.bin")
        assertEquals("Expected 8B header + 128x128x6 RGBA8 cubemap exact byte length", 8L + 128L * 128L * 6L * 4L, cubemap.length())
        println("[ASSET_AUDIT_TOTAL] glbs=${glbFiles.size + 1} totalBytes=${totalSrcBytes + heroReport.byteSize} totalVerts=${totalVerts + heroReport.totalVertices} totalTris=${totalTris + heroReport.totalTriangles}")
    }

    @Test
    fun `runtime GLB LOD decimation reduces heavy static meshes cleanly and caches outputs`() {
        val assetsDir = resolveAssetsDir()
        val tempRoot = File(System.getProperty("java.io.tmpdir"), "rl_opt_test_${System.nanoTime()}")
        try {
            val cache = AssetCacheManager(tempRoot)

            // ULTRA & HIGH tiers must return null profile (preserving 100% original mesh/texture fidelity)
            assertNull(GlbRuntimeOptimizer.profileFor("models/mountainside.glb", GraphicsQuality.ULTRA))
            assertNull(GlbRuntimeOptimizer.profileFor("vehicles/lamborghini_sian_fkp37.glb", GraphicsQuality.ULTRA))
            assertNull(GlbRuntimeOptimizer.profileFor("models/mountainside.glb", GraphicsQuality.HIGH))
            assertNull(GlbRuntimeOptimizer.profileFor("vehicles/lamborghini_sian_fkp37.glb", GraphicsQuality.HIGH))

            val targets = listOf(
                "models/mountainside.glb" to 0.30,
                "models/concrete_road_barrier.glb" to 0.35,
                "models/boulder_01.glb" to 0.35,
                "models/modular_chainlink_fence.glb" to 0.65,
                "vehicles/lamborghini_sian_fkp37.glb" to 0.55
            )

            val expectedHeroNodes = listOf(
                "\"Front Left Wheel\"",
                "\"Front Right Wheel\"",
                "\"Rear Left Wheel\"",
                "\"Rear Right Wheel\"",
                "\"Front Left Brake Caliper\"",
                "\"Front Right Brake Caliper\"",
                "\"Rear Autospoiler\"",
                "\"Steering Wheel\"",
                "\"Brake_Lights\"",
                "\"Reverse_Lights\""
            )

            for ((relPath, maxLowTriRatio) in targets) {
                val srcFile = File(assetsDir, relPath)
                val srcBytes = srcFile.readBytes()
                val srcReport = GlbRuntimeOptimizer.validateGlb(relPath, srcBytes)
                assertTrue(srcReport.isValid)

                val medProfile = GlbRuntimeOptimizer.profileFor(relPath, GraphicsQuality.MEDIUM)
                val lowProfile = GlbRuntimeOptimizer.profileFor(relPath, GraphicsQuality.LOW)
                assertNotNull(medProfile)
                assertNotNull(lowProfile)

                val medBytes = cache.loadOrOptimizeGlb(relPath, srcBytes, medProfile!!)
                val lowBytes = cache.loadOrOptimizeGlb(relPath, srcBytes, lowProfile!!)

                val medReport = GlbRuntimeOptimizer.validateGlb("$relPath#MED", medBytes)
                val lowReport = GlbRuntimeOptimizer.validateGlb("$relPath#LOW", lowBytes)

                assertTrue("MEDIUM LOD failed re-validation for $relPath: ${medReport.error}", medReport.isValid)
                assertTrue("LOW LOD failed re-validation for $relPath: ${lowReport.error}", lowReport.isValid)
                assertTrue(
                    "Expected MEDIUM triangles < source for $relPath (${medReport.totalTriangles} vs ${srcReport.totalTriangles})",
                    medReport.totalTriangles < srcReport.totalTriangles
                )
                assertTrue(
                    "Expected LOW triangles <= ${maxLowTriRatio * 100}% of source for $relPath " +
                        "(${lowReport.totalTriangles} vs ${srcReport.totalTriangles})",
                    lowReport.totalTriangles <= (srcReport.totalTriangles * maxLowTriRatio).toInt().coerceAtLeast(100)
                )
                if (relPath.contains("lamborghini")) {
                    val lowJsonLen = java.nio.ByteBuffer.wrap(lowBytes, 12, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                    val lowJsonText = String(lowBytes, 20, lowJsonLen, Charsets.UTF_8)
                    for (nodeName in expectedHeroNodes) {
                        assertTrue("Optimized LOW hero GLB missing $nodeName", lowJsonText.contains(nodeName))
                    }
                    assertTrue("Optimized LOW hero GLB missing TANGENT", lowJsonText.contains("\"TANGENT\""))
                    assertTrue("Optimized LOW hero GLB missing TEXCOORD_1", lowJsonText.contains("\"TEXCOORD_1\""))
                }
                println(
                    "[GLB_LOD] $relPath srcTris=${srcReport.totalTriangles} -> " +
                        "MED=${medReport.totalTriangles} (${medReport.byteSize}B), " +
                        "LOW=${lowReport.totalTriangles} (${lowReport.byteSize}B)"
                )
            }

            // Verify disk cache hits across fresh AssetCacheManager instance
            val (_, writesAfterFirstPass) = cache.glbLodCacheMetrics()
            assertEquals("Expected 10 LOD cache writes for 5 models x 2 tiers", 10, writesAfterFirstPass)

            val warmCache = AssetCacheManager(tempRoot)
            val mountainFile = File(assetsDir, "models/mountainside.glb")
            val mountainBytes = mountainFile.readBytes()
            val lowProf = GlbRuntimeOptimizer.profileFor("models/mountainside.glb", GraphicsQuality.LOW)!!
            warmCache.loadOrOptimizeGlb("models/mountainside.glb", mountainBytes, lowProf)
            val (warmHits, warmWrites) = warmCache.glbLodCacheMetrics()
            assertEquals("Expected warm cache hit on second AssetCacheManager instance", 1, warmHits)
            assertEquals("Expected 0 cache rewrites on cache hit", 0, warmWrites)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `device capability classifier assigns appropriate tiers and FPS targets`() {
        val lowBudget = DeviceCapabilityDetector.classifyDevice(
            totalRamMb = 3800L,
            isLowRam = false,
            cpuCores = 8,
            memoryClassMb = 192,
            sdkInt = 31
        )
        assertEquals(GraphicsQuality.LOW, lowBudget.recommendedQuality)
        assertEquals(TargetFpsMode.FPS_30, lowBudget.recommendedFpsMode)

        val midRange = DeviceCapabilityDetector.classifyDevice(
            totalRamMb = 6000L,
            isLowRam = false,
            cpuCores = 8,
            memoryClassMb = 256,
            sdkInt = 33
        )
        assertEquals(GraphicsQuality.MEDIUM, midRange.recommendedQuality)
        assertEquals(TargetFpsMode.AUTO, midRange.recommendedFpsMode)

        val flagship = DeviceCapabilityDetector.classifyDevice(
            totalRamMb = 12000L,
            isLowRam = false,
            cpuCores = 8,
            memoryClassMb = 512,
            sdkInt = 35
        )
        assertEquals(GraphicsQuality.HIGH, flagship.recommendedQuality)
        assertEquals(TargetFpsMode.FPS_60, flagship.recommendedFpsMode)

        // Verify TargetFpsMode HUD cycle order
        assertEquals(TargetFpsMode.FPS_60, GraphicsQualityManager.nextFpsMode(TargetFpsMode.AUTO))
        assertEquals(TargetFpsMode.FPS_30, GraphicsQualityManager.nextFpsMode(TargetFpsMode.FPS_60))
        assertEquals(TargetFpsMode.AUTO, GraphicsQualityManager.nextFpsMode(TargetFpsMode.FPS_30))
    }

    @Test
    fun `zero-allocation track and terrain queries match allocating queries and step deterministically`() {
        val spline = CircuitMap.spline
        val outClosest = TrackSpline.MutableClosestTrackResult()
        val outSurface = CircuitMap.MutableSurfaceQueryResult()

        // Compare closestPointInto + querySurfaceInto against allocating counterparts across 200 track slices
        for (i in spline.samples.indices step (spline.samples.size / 200).coerceAtLeast(1)) {
            val s = spline.samples[i]
            val testX = s.position.x + s.right.x * 2.75f
            val testZ = s.position.z + s.right.z * 2.75f

            val allocClosest = spline.closestPoint(testX, testZ, i)
            spline.closestPointInto(testX, testZ, i, outClosest)
            assertEquals(allocClosest.index, outClosest.index)
            assertEquals(allocClosest.signedLateralOffset, outClosest.signedLateralOffset, 1e-4f)
            assertEquals(allocClosest.distanceToCenterline, outClosest.distanceToCenterline, 1e-4f)

            val allocSurf = CircuitMap.querySurface(testX, testZ, i, AlpineTerrain::sampleValleyHeight)
            CircuitMap.querySurfaceInto(testX, testZ, i, outSurface)
            assertEquals(allocSurf.groundY, outSurface.groundY, 1e-4f)
            assertEquals(allocSurf.isOnAsphalt, outSurface.isOnAsphalt)
            assertEquals(allocSurf.isOnCurb, outSurface.isOnCurb)
            assertEquals(allocSurf.isInRunoff, outSurface.isInRunoff)

            val offX = s.position.x + s.right.x * 8.1f
            val offZ = s.position.z + s.right.z * 8.1f
            assertEquals(
                CircuitMap.queryGroundY(offX, offZ, i),
                CircuitMap.queryGroundYInto(offX, offZ, i, outClosest),
                1e-4f
            )

            val allocValleyY = AlpineTerrain.sampleValleyHeight(testX, testZ, allocClosest)
            val zeroAllocValleyY = AlpineTerrain.sampleValleyHeight(testX, testZ, outSurface.closest)
            assertEquals(allocValleyY, zeroAllocValleyY, 1e-4f)
        }

        // Verify fixed-timestep simulation is bit-for-bit reproducible across runs
        fun runSequence(): Pair<Float, Float> {
            val ctrl = Phase1VehicleController()
            val cam = ChaseCameraController()
            repeat(300) { idx ->
                val input = DrivingInput(
                    steering = if (idx in 90..180) 0.45f else 0f,
                    accelerate = idx < 240,
                    frontBrake = idx >= 240
                )
                val st = ctrl.step(1f / 60f, input)
                cam.update(1f / 60f, st, st.position)
            }
            return ctrl.currentState.trackDistance to ctrl.currentState.speedMetersPerSecond
        }

        val runA = runSequence()
        val runB = runSequence()
        assertEquals(runA.first, runB.first, 1e-6f)
        assertEquals(runA.second, runB.second, 1e-6f)

        // Benchmark physics step + ChaseCamera update throughput
        val benchCtrl = Phase1VehicleController()
        val benchCam = ChaseCameraController()
        val benchInput = DrivingInput(steering = 0.25f, accelerate = true)
        val startNs = System.nanoTime()
        repeat(6000) {
            val st = benchCtrl.step(1f / 60f, benchInput)
            benchCam.update(1f / 60f, st, st.position)
        }
        val elapsedUsPerFrame = (System.nanoTime() - startNs) / 1000.0 / 6000.0
        assertTrue("Physics + camera step unexpectedly slow: $elapsedUsPerFrame us", elapsedUsPerFrame < 500.0)

        // Benchmark ValleyGrid disk cache cold compute vs warm binary load
        val tempGridRoot = File(System.getProperty("java.io.tmpdir"), "rl_grid_test_${System.nanoTime()}")
        try {
            val gridCache = AssetCacheManager(tempGridRoot)
            val t0 = System.nanoTime()
            val coldGrid = EnvironmentBuilder.precomputeValleyGrid(gridCache)
            val coldMs = (System.nanoTime() - t0) / 1_000_000.0

            val t1 = System.nanoTime()
            val warmGrid = EnvironmentBuilder.precomputeValleyGrid(AssetCacheManager(tempGridRoot))
            val warmMs = (System.nanoTime() - t1) / 1_000_000.0

            assertEquals(coldGrid.heightGrid.size, warmGrid.heightGrid.size)
            assertEquals(coldGrid.heightGrid[100], warmGrid.heightGrid[100], 1e-5f)
            assertEquals(coldGrid.distRoadGrid[100], warmGrid.distRoadGrid[100], 1e-5f)
            println(
                "[BENCHMARK] physics+cam=%.2fus/step valleyGridCold=%.1fms valleyGridWarm=%.1fms"
                    .format(elapsedUsPerFrame, coldMs, warmMs)
            )
        } finally {
            tempGridRoot.deleteRecursively()
        }
    }

    @Test
    fun `atomic multi-touch input state prevents lost updates under concurrent gestures`() {
        val state = AtomicDrivingInputState()
        val latch = CountDownLatch(1)
        val workers = mutableListOf<Thread>()

        // Thread 1 drives steering continuously and ends at +0.75f
        workers += Thread {
            latch.await()
            for (i in 0..500) {
                state.setSteering(((i % 20) - 10) / 10f)
            }
            state.setSteering(0.75f)
        }
        // Thread 2 holds accelerate ON
        workers += Thread {
            latch.await()
            for (i in 0..500) {
                state.setAccelerate(i % 2 == 0)
            }
            state.setAccelerate(true)
        }
        // Thread 3 pulses rear brake and releases
        workers += Thread {
            latch.await()
            for (i in 0..500) {
                state.setRearBrake(i % 3 == 0)
            }
            state.setRearBrake(false)
        }
        // Thread 4 toggles front brake ON
        workers += Thread {
            latch.await()
            for (i in 0..500) {
                state.setFrontBrake(i % 2 == 1)
            }
            state.setFrontBrake(true)
        }

        workers.forEach { it.start() }
        latch.countDown()
        workers.forEach { it.join(5000) }

        val snap = state.snapshot()
        assertEquals(0.75f, snap.steering, 1e-5f)
        assertTrue(snap.accelerate)
        assertFalse(snap.rearBrake)
        assertTrue(snap.frontBrake)
        assertFalse(snap.reverse)

        val reset = state.resetAll()
        assertEquals(0f, reset.steering, 1e-6f)
        assertFalse(reset.accelerate)
        assertFalse(reset.reverse)
        assertFalse(reset.frontBrake)
        assertFalse(reset.rearBrake)
        assertTrue(abs(reset.steering) < 1e-6f)
    }

    @Test
    fun `four-tier quality presets, procedural circuit assets, and V12 synth kernel behave deterministically`() {
        val ultra = GraphicsQualityManager.configFor(GraphicsQuality.ULTRA)
        val high = GraphicsQualityManager.configFor(GraphicsQuality.HIGH)
        val med = GraphicsQualityManager.configFor(GraphicsQuality.MEDIUM)
        val low = GraphicsQualityManager.configFor(GraphicsQuality.LOW)

        assertTrue(ultra.forestCullDist > high.forestCullDist)
        assertTrue(high.forestCullDist > med.forestCullDist)
        assertTrue(med.forestCullDist > low.forestCullDist)
        assertTrue(ultra.shadowCascades >= high.shadowCascades)
        assertTrue(high.shadowCastEnabled && med.shadowCastEnabled && !low.shadowCastEnabled)

        val infra = ProceduralCircuitAssets.buildCircuitInfrastructure()
        assertTrue("Expected batched procedural circuit infrastructure groups (got ${infra.size})", infra.size >= 8)
        for (item in infra) {
            assertTrue("Empty mesh vertex buffer in ${item.materialKey}", item.mesh.vertexCount > 0)
            assertTrue("Empty mesh index buffer in ${item.materialKey}", item.mesh.indexCount > 0)
        }

        val synth = VehicleAudioEngine.ProceduralSynthKernel()
        val buf = ShortArray(735)

        // Muted / zero-volume check
        synth.renderBlock(buf, buf.size, SynthAudioState(), volume = 0f)
        assertTrue("Muted PCM buffer must be completely silent", buf.all { it.toInt() == 0 })

        // Active V12 synthesis with ignition crank, slip, shift pop, and impact
        synth.renderBlock(
            out = buf,
            count = buf.size,
            state = SynthAudioState(
                rpmNormalized = 0.78f,
                throttle = 1f,
                speedMetersPerSecond = 48f,
                lateralSlip = 0.45f,
                isOnAsphalt = true
            ),
            volume = 0.85f,
            ignitionRemainingSamples = 20_000,
            shiftTriggered = true,
            impactImpulse = 0.6f
        )
        val peak = buf.maxOf { abs(it.toInt()) }
        assertTrue("Active synth buffer should contain strong audible waveform (peak=$peak)", peak > 800)

        // Off-road gravel synthesis
        synth.renderBlock(
            out = buf,
            count = buf.size,
            state = SynthAudioState(
                rpmNormalized = 0.4f,
                throttle = 0.5f,
                speedMetersPerSecond = 18f,
                isOnAsphalt = false,
                isReversing = true
            ),
            volume = 0.8f
        )
        val gravelPeak = buf.maxOf { abs(it.toInt()) }
        assertTrue("Off-road reverse gravel synthesis should produce non-zero waveform", gravelPeak > 300)
    }
}
