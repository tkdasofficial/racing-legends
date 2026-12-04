package com.example.rendering

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceView
import com.example.audio.VehicleAudioEngine
import com.example.camera.ChaseCameraController
import com.example.environment.AssetCacheManager
import com.example.environment.AssetTextureLoader
import com.example.environment.EnvironmentBuilder
import com.example.environment.EnvironmentEntities
import com.example.environment.ExternalModelManager
import com.example.performance.DeviceCapabilityDetector
import com.example.performance.FramePacingMonitor
import com.example.performance.GraphicsQuality
import com.example.performance.GraphicsQualityManager
import com.example.performance.PerformanceTelemetry
import com.example.performance.TargetFpsMode
import com.example.physics.DrivingInput
import com.example.physics.Phase1VehicleController
import com.example.physics.VehiclePhysicsController
import com.example.vehicle.GlbVehicleAttachment
import com.example.vehicle.PlaceholderVehicleAttachment
import com.example.vehicle.VehicleAttachment
import com.example.vehicle.VehicleState
import com.google.android.filament.Camera
import com.google.android.filament.ColorGrading
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.SwapChain
import com.google.android.filament.ToneMapper
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.utils.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Native Filament 3D rendering pipeline host.
 *
 * Key optimizations:
 * - Zero main-thread startup blocking: spline/terrain prep, shader compilation, texture decoding,
 *   procedural mesh building, and GLB LOD optimization run concurrently on background dispatchers,
 *   followed by tiny frame-budgeted GPU uploads with `yield()` checkpoints.
 * - Hardware-detected initial [GraphicsQuality] and [TargetFpsMode] (30 / 60 / AUTO).
 * - Fixed 60 Hz physics timestep accumulator with max 4 substeps per frame.
 * - Incremental spatial distance culling throttled by frame count / camera travel distance.
 * - Background progressive streaming for secondary GLB prop groups without gameplay hiccups.
 */
class RacingEngineHost(context: Context) {

    companion object {
        private const val TAG = "RacingEngineHost"
        private const val FIXED_PHYSICS_DT = 1f / 60f
        private const val MAX_FRAME_DT = 0.05f
        private const val MAX_SUBSTEPS = 4
        private const val CULL_INTERVAL_FRAMES = 4
        private const val CULL_MOVE_THRESHOLD_SQ = 36f // 6 meters

        init {
            Filament.init()
            Utils.init()
            Gltfio.init()
        }
    }

    val surfaceView: SurfaceView = SurfaceView(context)

    private val assetManager: AssetManager = context.assets
    private val assetCacheManager = AssetCacheManager(context.cacheDir)
    private val hardwareProfile = DeviceCapabilityDetector.detect(context)

    private val engine: Engine = Engine.create()
    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val cameraEntity: Int = EntityManager.get().create()
    private val camera: Camera = engine.createCamera(cameraEntity)
    private val tracker = FilamentResourceTracker()
    private val externalModels = ExternalModelManager(engine, assetManager)
    private val displayHelper = DisplayHelper(context)
    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)

    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var streamingJob: Job? = null

    private var swapChain: SwapChain? = null
    private var colorGrading: ColorGrading? = null
    private var skybox: Skybox? = null
    private var indirectLight: IndirectLight? = null
    private var sunEntity: Int = 0
    private var pbrMaterials: PbrMaterials? = null
    private var envEntities: EnvironmentEntities? = null
    private var tireEffects: TireEffectsManager? = null

    private val physics: VehiclePhysicsController = Phase1VehicleController()
    private val chaseCamera = ChaseCameraController()
    private var vehicleAttachment: VehicleAttachment? = null
    private val frameMonitor = FramePacingMonitor()
    private val audioEngine = VehicleAudioEngine()

    private val latestInput = AtomicReference(DrivingInput())
    private var currentQuality = hardwareProfile.recommendedQuality
    private var currentFpsMode = hardwareProfile.recommendedFpsMode
    private var viewportAspect = 16.0 / 9.0
    private var viewportWidth = 0
    private var viewportHeight = 0

    private var isRunning = false
    private var isInitialized = false
    @Volatile private var isDestroyed = false

    private var lastCallbackNs = 0L
    private var lastRenderNs = 0L
    private var physicsAccumulator = 0f
    private var cullFrameCounter = 0
    private var lastCullX = Float.NaN
    private var lastCullZ = Float.NaN
    private var lastCamFwdX = 0f
    private var lastCamFwdZ = 1f

    private val _vehicleState = MutableStateFlow(physics.currentState)
    val vehicleState: StateFlow<VehicleState> = _vehicleState.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _audioVolume = MutableStateFlow(0.85f)
    val audioVolume: StateFlow<Float> = _audioVolume.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _performance = MutableStateFlow(
        PerformanceTelemetry(
            fps = currentFpsMode.targetFps,
            frameTimeMs = 1000f / currentFpsMode.targetFps,
            quality = currentQuality,
            fpsMode = currentFpsMode
        )
    )
    val performance: StateFlow<PerformanceTelemetry> = _performance.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _loadingProgress = MutableStateFlow(0f)
    val loadingProgress: StateFlow<Float> = _loadingProgress.asStateFlow()

    private val _loadingStatus = MutableStateFlow("INITIALIZING ENGINE…")
    val loadingStatus: StateFlow<String> = _loadingStatus.asStateFlow()

    private val choreographer = Choreographer.getInstance()
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRunning || isDestroyed) return
            choreographer.postFrameCallback(this)

            // Software frame-rate pacing for 30 FPS / thermal savings mode
            if (currentFpsMode == TargetFpsMode.FPS_30 && lastCallbackNs != 0L) {
                val elapsedNs = frameTimeNanos - lastCallbackNs
                if (elapsedNs < 29_000_000L) { // Skip intermediate 60Hz+ vsyncs (~33.3ms target)
                    return
                }
            }
            lastCallbackNs = frameTimeNanos
            renderFrame(frameTimeNanos)
        }
    }

    init {
        view.scene = scene
        view.camera = camera
        setupSurface()
    }

    suspend fun initializeScene() {
        if (isInitialized || isDestroyed) return
        isInitialized = true

        // Phase 1: Spline & Valley Elevation Grid off Main thread
        _loadingProgress.value = 0.08f
        _loadingStatus.value = "PREPARING ALPINE CIRCUIT…"
        val valleyGrid = withContext(Dispatchers.Default) {
            com.example.map.CircuitMap.spline
            com.example.map.CircuitMap.brakingSigns
            EnvironmentBuilder.precomputeValleyGrid(assetCacheManager)
        }
        if (isDestroyed) return

        // Phase 2: Parallel CPU + I/O preparation (Shaders, Textures, Skybox, Hero Car GLB, World Meshes, Core GLBs)
        _loadingProgress.value = 0.22f
        _loadingStatus.value = "OPTIMIZING SHADERS & ASSETS…"
        val initialQualitySnapshot = currentQuality
        val resolvedHeroPath = externalModels.resolveHeroAssetPath(GlbVehicleAttachment.HERO_ASSET_PATH)

        val (preparedPbr, preparedSky, preparedWorld, preparedCoreAndHero) = coroutineScope {
            val pbrJob = async {
                PbrMaterials.prepareAsync(assetManager, assetCacheManager, initialQualitySnapshot)
            }
            val skyJob = async(Dispatchers.IO) {
                AssetTextureLoader.decodeAlpineSkyCubemap(assetManager)
            }
            val worldJob = async(Dispatchers.Default) {
                EnvironmentBuilder.prepareCpuWorldAsync(valleyGrid, initialQualitySnapshot)
            }
            val heroJob = async(Dispatchers.IO) {
                resolvedHeroPath?.let {
                    externalModels.prepareHeroAsset(it, assetCacheManager, initialQualitySnapshot)
                }
            }
            val pbr = pbrJob.await()
            val sky = skyJob.await()
            val world = worldJob.await()
            val coreGlbs = world.coreGlbSpecs.map { spec ->
                async {
                    externalModels.prepareInstancedGlb(
                        assetPath = spec.assetPath,
                        placements = spec.placements,
                        cacheManager = assetCacheManager,
                        quality = initialQualitySnapshot,
                        category = spec.category,
                        castShadows = spec.castShadows,
                        receiveShadows = spec.receiveShadows
                    )
                }
            }.mapNotNull { it.await() }
            val hero = heroJob.await()
            Quad(pbr, sky, world, coreGlbs to hero)
        }
        val (preparedCoreGlbs, preparedHeroBuffer) = preparedCoreAndHero
        if (isDestroyed) return

        // Phase 3: View Lighting, Skybox/IBL & Chunked Material Uploads
        _loadingProgress.value = 0.56f
        _loadingStatus.value = "CONFIGURING LIGHTING & PBR…"
        setupViewAndLighting(preparedSky)
        yield()
        if (isDestroyed) return

        val materials = PbrMaterials.uploadChunked(
            engine = engine,
            tracker = tracker,
            prepared = preparedPbr,
            quality = initialQualitySnapshot,
            isAborted = { isDestroyed }
        ) ?: return
        pbrMaterials = materials

        tireEffects = TireEffectsManager(engine, scene, tracker).also {
            it.setEffectsEnabled(initialQualitySnapshot != GraphicsQuality.LOW)
        }
        yield()
        if (isDestroyed) return

        // Phase 4: Chunked Procedural World + Core GLBs + Vehicle Attachment
        _loadingProgress.value = 0.72f
        _loadingStatus.value = "BUILDING CIRCUIT & PROPS…"
        val initialState = physics.currentState
        val builtEnv = EnvironmentBuilder.uploadPreparedProceduralChunked(
            engine = engine,
            scene = scene,
            tracker = tracker,
            materials = materials,
            prepared = preparedWorld,
            quality = initialQualitySnapshot,
            camX = initialState.position.x,
            camZ = initialState.position.z,
            isAborted = { isDestroyed },
            onBatchUploaded = { done, total ->
                if (total > 0) {
                    _loadingProgress.value = 0.72f + 0.16f * (done.toFloat() / total.toFloat())
                }
            }
        ) ?: return

        for (coreBuf in preparedCoreGlbs) {
            if (isDestroyed) return
            externalModels.uploadPreparedGroup(coreBuf, scene, addToSceneInitially = true)
            yield()
        }

        val midLazy = preparedWorld.midGlbSpecs.mapNotNull { spec ->
            externalModels.registerDeferredGroup(
                assetPath = spec.assetPath,
                placements = spec.placements,
                category = spec.category,
                castShadows = spec.castShadows,
                receiveShadows = spec.receiveShadows
            )
        }
        val detailLazy = preparedWorld.detailGlbSpecs.mapNotNull { spec ->
            externalModels.registerDeferredGroup(
                assetPath = spec.assetPath,
                placements = spec.placements,
                category = spec.category,
                castShadows = spec.castShadows,
                receiveShadows = spec.receiveShadows
            )
        }

        val finalEnv = builtEnv.copy(
            externalMidLazyGroups = midLazy,
            externalDetailLazyGroups = detailLazy
        )
        envEntities = finalEnv

        // Attach Hero Vehicle: use pre-loaded Lamborghini GLB if present, else sculpted fallback chassis
        _loadingProgress.value = 0.92f
        _loadingStatus.value = "PREPARING VEHICLE…"
        val attachment: VehicleAttachment = if (resolvedHeroPath != null) {
            GlbVehicleAttachment(externalModels, resolvedHeroPath, preparedHeroBuffer)
        } else {
            Log.w(TAG, "Hero vehicle GLB not found at ${GlbVehicleAttachment.HERO_ASSET_PATH}; using fallback chassis.")
            PlaceholderVehicleAttachment(tracker, materials)
        }
        attachment.attachToScene(engine, scene)
        vehicleAttachment = attachment

        attachment.updateFromTelemetry(engine, initialState, FIXED_PHYSICS_DT)
        val camTarget = attachment.getCameraTargetPosition(initialState)
        chaseCamera.reset(camTarget, initialState.yawRadians)
        val resetPose = chaseCamera.update(FIXED_PHYSICS_DT, initialState, camTarget)
        updateCamForward(camTarget.x - resetPose.eye.x, camTarget.z - resetPose.eye.z)
        lastCullX = resetPose.eye.x
        lastCullZ = resetPose.eye.z

        // Phase 5: Apply detected hardware quality preset & expose ready HUD
        GraphicsQualityManager.applyQuality(
            preset = currentQuality,
            view = view,
            scene = scene,
            sunEntity = sunEntity,
            lightManager = engine.lightManager,
            envEntities = finalEnv,
            externalModels = externalModels,
            camX = resetPose.eye.x,
            camZ = resetPose.eye.z,
            materializeDeferredSync = false,
            engine = null,
            pbrMaterials = materials
        )

        val cacheStats = assetCacheManager.snapshotStats()
        val lodStats = assetCacheManager.glbLodCacheMetrics()
        Log.i(
            TAG,
            "ready device=${hardwareProfile.totalRamMb}MB cores=${hardwareProfile.cpuCores} " +
                "quality=$currentQuality fpsMode=$currentFpsMode " +
                "shaderHits=${cacheStats.shaderCacheHits}/${cacheStats.shaderCacheHits + cacheStats.shaderCacheMisses} " +
                "valleyHit=${cacheStats.valleyGridCacheHit} lodCacheHits=${lodStats.first} writes=${lodStats.second} " +
                "glbBytesLoaded=${externalModels.bytesLoadedNow}"
        )

        _loadingProgress.value = 1f
        _isReady.value = true
        audioEngine.triggerIgnition()
        if (isRunning && !_isPaused.value) {
            audioEngine.start()
            audioEngine.resume()
        }

        // Phase 6: Progressively stream non-essential prop GLBs in background frames
        scheduleBackgroundPropStreaming(currentQuality)
    }

    private fun scheduleBackgroundPropStreaming(targetQuality: GraphicsQuality) {
        streamingJob?.cancel()
        val env = envEntities ?: return
        val cfg = GraphicsQualityManager.configFor(targetQuality)
        if (!cfg.showMid && !cfg.showDetail) return

        streamingJob = hostScope.launch {
            if (cfg.showMid) {
                for (lazyGroup in env.externalMidLazyGroups) {
                    if (isDestroyed || currentQuality == GraphicsQuality.LOW) return@launch
                    if (!lazyGroup.isLoaded) {
                        val grp = externalModels.materializeLazyGroupAsync(
                            scene = scene,
                            lazyGroup = lazyGroup,
                            cacheManager = assetCacheManager,
                            quality = targetQuality,
                            visibleAfterLoad = currentQuality != GraphicsQuality.LOW,
                            isAborted = { isDestroyed }
                        )
                        if (grp != null && !env.externalMidGroups.contains(grp)) {
                            env.externalMidGroups.add(grp)
                        }
                        runCullUpdate(force = true)
                        yield()
                    }
                }
            }
            if (cfg.showDetail) {
                for (lazyGroup in env.externalDetailLazyGroups) {
                    val allowsDetail = currentQuality == GraphicsQuality.HIGH || currentQuality == GraphicsQuality.ULTRA
                    if (isDestroyed || !allowsDetail) return@launch
                    if (!lazyGroup.isLoaded) {
                        val grp = externalModels.materializeLazyGroupAsync(
                            scene = scene,
                            lazyGroup = lazyGroup,
                            cacheManager = assetCacheManager,
                            quality = targetQuality,
                            visibleAfterLoad = currentQuality == GraphicsQuality.HIGH || currentQuality == GraphicsQuality.ULTRA,
                            isAborted = { isDestroyed }
                        )
                        if (grp != null && !env.externalDetailGroups.contains(grp)) {
                            env.externalDetailGroups.add(grp)
                        }
                        runCullUpdate(force = true)
                        yield()
                    }
                }
            }
        }
    }

    private fun setupViewAndLighting(skyData: AssetTextureLoader.DecodedCubemapData) {
        colorGrading = ColorGrading.Builder()
            .toneMapper(ToneMapper.ACESLegacy())
            .build(engine)
        view.colorGrading = colorGrading

        view.bloomOptions = view.bloomOptions.apply {
            enabled = false
        }

        view.fogOptions = view.fogOptions.apply {
            enabled = true
            distance = 95f
            density = 0.0014f
            maximumOpacity = 0.68f
            fogColorFromIbl = true
            color = floatArrayOf(0.76f, 0.85f, 0.94f)
        }

        val sunCfg = GraphicsQualityManager.configFor(currentQuality)
        val sunDir = floatArrayOf(-0.48f, -0.72f, 0.50f)
        sunEntity = EntityManager.get().create()
        tracker.trackEntity(sunEntity)
        LightManager.Builder(LightManager.Type.SUN)
            .color(1.0f, 0.96f, 0.90f)
            .intensity(98_000f)
            .direction(sunDir[0], sunDir[1], sunDir[2])
            .castShadows(sunCfg.shadowCastEnabled)
            .shadowOptions(
                LightManager.ShadowOptions().apply {
                    mapSize = sunCfg.shadowMapSize
                    shadowCascades = sunCfg.shadowCascades
                    shadowFar = sunCfg.shadowFar
                }
            )
            .build(engine, sunEntity)
        scene.addEntity(sunEntity)

        val skyAndIbl = AssetTextureLoader.uploadAlpineSkyAndIbl(
            engine = engine,
            tracker = tracker,
            decoded = skyData
        )
        skybox = skyAndIbl.skybox
        indirectLight = skyAndIbl.indirectLight
        scene.skybox = skybox
        scene.indirectLight = indirectLight
    }

    private fun setupSurface() {
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                if (isDestroyed) return
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface)
                surfaceView.display?.let { displayHelper.attach(renderer, it) }
            }

            override fun onDetachedFromSurface() {
                displayHelper.detach()
                swapChain?.let {
                    if (!isDestroyed) engine.destroySwapChain(it)
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                if (isDestroyed || width <= 0 || height <= 0) return
                viewportWidth = width
                viewportHeight = height
                view.viewport = Viewport(0, 0, width, height)
                viewportAspect = width.toDouble() / height.toDouble()
                camera.setProjection(55.0, viewportAspect, 0.35, 2200.0, Camera.Fov.VERTICAL)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    fun updateInput(input: DrivingInput) {
        if (_isPaused.value) {
            latestInput.set(DrivingInput())
        } else {
            latestInput.set(input)
        }
    }

    fun setPaused(paused: Boolean) {
        if (isDestroyed || _isPaused.value == paused) return
        _isPaused.value = paused
        if (paused) {
            latestInput.set(DrivingInput())
            audioEngine.pause()
        } else if (isRunning && _isReady.value) {
            audioEngine.start()
            audioEngine.resume()
        }
    }

    fun setAudioVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        _audioVolume.value = clamped
        audioEngine.masterVolume = clamped
    }

    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
        audioEngine.isMuted = muted
    }

    fun setQuality(quality: GraphicsQuality) {
        if (currentQuality == quality || isDestroyed) return
        currentQuality = quality
        tireEffects?.setEffectsEnabled(quality != GraphicsQuality.LOW)
        if (_isReady.value) {
            val camX = if (lastCullX.isNaN()) physics.currentState.position.x else lastCullX
            val camZ = if (lastCullZ.isNaN()) physics.currentState.position.z else lastCullZ
            GraphicsQualityManager.applyQuality(
                preset = quality,
                view = view,
                scene = scene,
                sunEntity = sunEntity,
                lightManager = engine.lightManager,
                envEntities = envEntities,
                externalModels = externalModels,
                camX = camX,
                camZ = camZ,
                materializeDeferredSync = false,
                engine = engine,
                pbrMaterials = pbrMaterials
            )
            runCullUpdate(force = true, camX = camX, camZ = camZ, camFwdX = lastCamFwdX, camFwdZ = lastCamFwdZ)
            scheduleBackgroundPropStreaming(quality)
        }
        _performance.value = _performance.value.copy(quality = quality)
    }

    fun cycleFpsMode() {
        setFpsMode(GraphicsQualityManager.nextFpsMode(currentFpsMode))
    }

    fun setFpsMode(mode: TargetFpsMode) {
        if (currentFpsMode == mode || isDestroyed) return
        currentFpsMode = mode
        _performance.value = _performance.value.copy(fpsMode = mode)
    }

    fun onTrimMemory(level: Int) {
        if (isDestroyed || !_isReady.value) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            when (currentQuality) {
                GraphicsQuality.ULTRA -> setQuality(GraphicsQuality.HIGH)
                GraphicsQuality.HIGH -> setQuality(GraphicsQuality.MEDIUM)
                else -> Unit
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCullUpdate(force = true)
        }
    }

    fun resetVehicleToGrid() {
        if (isDestroyed) return
        physics.resetToStartingGrid()
        physicsAccumulator = 0f
        tireEffects?.reset()
        audioEngine.triggerIgnition()
        val s = physics.currentState
        val attachment = vehicleAttachment
        if (attachment != null) {
            attachment.updateFromTelemetry(engine, s, FIXED_PHYSICS_DT)
            val targetPos = attachment.getCameraTargetPosition(s)
            chaseCamera.reset(targetPos, s.yawRadians)
            val resetPose = chaseCamera.update(FIXED_PHYSICS_DT, s, targetPos)
            updateCamForward(targetPos.x - resetPose.eye.x, targetPos.z - resetPose.eye.z)
        }
        _vehicleState.value = s
        runCullUpdate(force = true)
    }

    fun start() {
        if (isRunning || isDestroyed) return
        isRunning = true
        lastCallbackNs = 0L
        lastRenderNs = 0L
        physicsAccumulator = 0f
        if (_isReady.value && !_isPaused.value) {
            audioEngine.start()
            audioEngine.resume()
        }
        choreographer.postFrameCallback(frameCallback)
    }

    fun stop() {
        isRunning = false
        audioEngine.pause()
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun renderFrame(frameTimeNanos: Long) {
        if (isDestroyed || !uiHelper.isReadyToRender || viewportWidth <= 0 || viewportHeight <= 0) return
        val sc = swapChain ?: return

        val dtNs = if (lastRenderNs == 0L) 16_666_667L else (frameTimeNanos - lastRenderNs)
        lastRenderNs = frameTimeNanos
        val rawDtSec = (dtNs / 1_000_000_000.0).toFloat().coerceIn(0.001f, MAX_FRAME_DT)

        val attachment = vehicleAttachment
        if (_isReady.value && attachment != null && !_isPaused.value) {
            // 1. Fixed-timestep vehicle physics accumulator (consistent handling at 30/60/120 Hz)
            val input = latestInput.get()
            physicsAccumulator += rawDtSec
            var substeps = 0
            var state = physics.currentState
            while (physicsAccumulator >= FIXED_PHYSICS_DT && substeps < MAX_SUBSTEPS) {
                state = physics.step(FIXED_PHYSICS_DT, input)
                physicsAccumulator -= FIXED_PHYSICS_DT
                substeps++
            }
            if (physicsAccumulator > FIXED_PHYSICS_DT) {
                physicsAccumulator = 0f
            }
            _vehicleState.value = state

            // 2. Update VehicleAttachment with frame-synced dt
            attachment.updateFromTelemetry(engine, state, rawDtSec)
            val camTarget = attachment.getCameraTargetPosition(state)

            // 3. Update chase camera
            val camPose = chaseCamera.update(rawDtSec, state, camTarget)
            camera.setProjection(camPose.fovDegrees, viewportAspect, 0.35, 2200.0, Camera.Fov.VERTICAL)
            camera.lookAt(
                camPose.eye.x.toDouble(), camPose.eye.y.toDouble(), camPose.eye.z.toDouble(),
                camPose.target.x.toDouble(), camPose.target.y.toDouble(), camPose.target.z.toDouble(),
                camPose.up.x.toDouble(), camPose.up.y.toDouble(), camPose.up.z.toDouble()
            )
            updateCamForward(camPose.target.x - camPose.eye.x, camPose.target.z - camPose.eye.z)

            // 4. Update procedural tire skid marks, smoke/dust puffs & real-time audio synth
            tireEffects?.update(rawDtSec, state, camPose.eye)
            audioEngine.updateTelemetry(state)

            // 5. Periodic zero-allocation spatial + forward-cone culling
            cullFrameCounter++
            val moveDx = if (lastCullX.isNaN()) Float.MAX_VALUE else camPose.eye.x - lastCullX
            val moveDz = if (lastCullZ.isNaN()) Float.MAX_VALUE else camPose.eye.z - lastCullZ
            if (cullFrameCounter >= CULL_INTERVAL_FRAMES ||
                (moveDx * moveDx + moveDz * moveDz) >= CULL_MOVE_THRESHOLD_SQ
            ) {
                runCullUpdate(
                    force = false,
                    camX = camPose.eye.x,
                    camZ = camPose.eye.z,
                    camFwdX = lastCamFwdX,
                    camFwdZ = lastCamFwdZ
                )
            }
        }

        // 6. Record frame pacing metrics
        frameMonitor.recordFrame(dtNs)?.let { (fps, ms) ->
            _performance.value = PerformanceTelemetry(
                fps = fps,
                frameTimeMs = ms,
                quality = currentQuality,
                fpsMode = currentFpsMode
            )
        }

        // 7. Render Filament frame once scene & materials are ready
        if (_isReady.value && renderer.beginFrame(sc, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
        }
    }

    private fun updateCamForward(dx: Float, dz: Float) {
        val len = sqrt(dx * dx + dz * dz)
        if (len > 1e-4f) {
            lastCamFwdX = dx / len
            lastCamFwdZ = dz / len
        }
    }

    private fun runCullUpdate(
        force: Boolean,
        camX: Float = physics.currentState.position.x,
        camZ: Float = physics.currentState.position.z,
        camFwdX: Float = lastCamFwdX,
        camFwdZ: Float = lastCamFwdZ
    ) {
        if (!force && cullFrameCounter < CULL_INTERVAL_FRAMES && !lastCullX.isNaN()) return
        cullFrameCounter = 0
        lastCullX = camX
        lastCullZ = camZ
        val cfg = GraphicsQualityManager.configFor(currentQuality)
        envEntities?.updateForestCulling(
            scene = scene,
            camX = camX,
            camZ = camZ,
            showMid = cfg.showMid,
            showDetail = cfg.showDetail,
            maxDist = cfg.forestCullDist,
            camFwdX = camFwdX,
            camFwdZ = camFwdZ
        )
        externalModels.updateDistanceCulling(
            scene = scene,
            camX = camX,
            camZ = camZ,
            maxMidDistSq = cfg.midPropCullDistSq,
            maxDetailDistSq = cfg.detailPropCullDistSq,
            camFwdX = camFwdX,
            camFwdZ = camFwdZ
        )
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        stop()
        audioEngine.release()
        streamingJob?.cancel()
        hostScope.cancel()

        uiHelper.detach()
        displayHelper.detach()

        vehicleAttachment?.detachFromScene(engine, scene)
        externalModels.destroy(scene)
        tracker.destroyAll(engine, scene)

        colorGrading?.let { engine.destroyColorGrading(it) }
        skybox?.let { engine.destroySkybox(it) }
        indirectLight?.let { engine.destroyIndirectLight(it) }

        swapChain?.let { engine.destroySwapChain(it) }
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyRenderer(renderer)
        engine.destroyCameraComponent(cameraEntity)
        EntityManager.get().destroy(cameraEntity)
        engine.destroy()
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}
