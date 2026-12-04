package com.example.rendering

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceView
import com.example.camera.ChaseCameraController
import com.example.environment.AssetCacheManager
import com.example.environment.AssetTextureLoader
import com.example.environment.EnvironmentBuilder
import com.example.environment.EnvironmentEntities
import com.example.environment.ExternalModelManager
import com.example.environment.ProceduralTextures
import com.example.performance.FramePacingMonitor
import com.example.performance.GraphicsQuality
import com.example.performance.GraphicsQualityManager
import com.example.performance.PerformanceTelemetry
import com.example.physics.DrivingInput
import com.example.physics.Phase1VehicleController
import com.example.physics.VehiclePhysicsController
import com.example.vehicle.GlbVehicleAttachment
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
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.utils.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Filament 3D rendering pipeline host.
 * Coordinates SurfaceView + UiHelper, SwapChain, PBR environment, vehicle attachment,
 * chase camera, physics stepping, and frame-paced Choreographer rendering.
 */
class RacingEngineHost(context: Context) {

    companion object {
        init {
            Filament.init()
            Utils.init()
            Gltfio.init()
        }
    }

    val surfaceView: SurfaceView = SurfaceView(context)

    private val assetManager: AssetManager = context.assets
    private val assetCacheManager = AssetCacheManager(context.cacheDir)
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

    private var swapChain: SwapChain? = null
    private var colorGrading: ColorGrading? = null
    private var skybox: Skybox? = null
    private var indirectLight: IndirectLight? = null
    private var sunEntity: Int = 0
    private var envEntities: EnvironmentEntities? = null

    private val physics: VehiclePhysicsController = Phase1VehicleController()
    private val chaseCamera = ChaseCameraController()
    private var vehicleAttachment: VehicleAttachment? = null
    private val frameMonitor = FramePacingMonitor()

    private val latestInput = AtomicReference(DrivingInput())
    private var currentQuality = GraphicsQuality.MEDIUM
    private var viewportAspect = 16.0 / 9.0
    private var isRunning = false
    private var isInitialized = false
    private var isDestroyed = false
    private var lastFrameNs = 0L

    private val _vehicleState = MutableStateFlow(physics.currentState)
    val vehicleState: StateFlow<VehicleState> = _vehicleState.asStateFlow()

    private val _performance = MutableStateFlow(PerformanceTelemetry(quality = currentQuality))
    val performance: StateFlow<PerformanceTelemetry> = _performance.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val choreographer = Choreographer.getInstance()
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRunning || isDestroyed) return
            choreographer.postFrameCallback(this)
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
        // Pre-initialize spline LUT, brake signage, and valley height grid off main thread
        val valleyGrid = withContext(Dispatchers.Default) {
            com.example.map.CircuitMap.spline
            com.example.map.CircuitMap.brakingSigns
            EnvironmentBuilder.precomputeValleyGrid(assetCacheManager)
        }
        if (isDestroyed) return
        setupViewAndLighting()
        buildWorldAndVehicle(valleyGrid)
    }

    private fun setupViewAndLighting() {

        // Balanced filmic ACES color grading without excessive bloom or saturation
        colorGrading = ColorGrading.Builder()
            .toneMapping(ColorGrading.ToneMapping.ACES_LEGACY)
            .build(engine)
        view.colorGrading = colorGrading

        view.bloomOptions = view.bloomOptions.apply {
            enabled = false
        }

        // Subtle Alpine atmospheric distance haze for mountain depth without washing out nearby road
        view.fogOptions = view.fogOptions.apply {
            enabled = true
            distance = 95f
            density = 0.0014f
            maximumOpacity = 0.68f
            fogColorFromIbl = true
            color = floatArrayOf(0.76f, 0.85f, 0.94f)
        }

        // Natural mid-morning Alpine sun aligned with Kloofendal HDRI sunlight
        val sunDir = floatArrayOf(-0.48f, -0.72f, 0.50f)
        sunEntity = EntityManager.get().create()
        tracker.trackEntity(sunEntity)
        LightManager.Builder(LightManager.Type.SUN)
            .color(1.0f, 0.96f, 0.90f)
            .intensity(98_000f)
            .direction(sunDir[0], sunDir[1], sunDir[2])
            .castShadows(true)
            .shadowOptions(
                LightManager.ShadowOptions().apply {
                    mapSize = 1024
                    shadowCascades = 2
                    shadowFar = 160f
                }
            )
            .build(engine, sunEntity)
        scene.addEntity(sunEntity)

        // Bundled CC0 Poly Haven Kloofendal Alpine skybox & IBL
        val skyAndIbl = AssetTextureLoader.loadAlpineSkyAndIbl(
            assets = assetManager,
            engine = engine,
            tracker = tracker
        )
        skybox = skyAndIbl.skybox
        indirectLight = skyAndIbl.indirectLight
        scene.skybox = skybox
        scene.indirectLight = indirectLight
    }

    private fun buildWorldAndVehicle(valleyGrid: EnvironmentBuilder.PrecomputedValleyGrid) {
        val signAtlasTex = ProceduralTextures.createSignAtlasTexture(engine, tracker)

        val materials = PbrMaterials(
            engine = engine,
            assets = assetManager,
            tracker = tracker,
            signAtlasTexture = signAtlasTex,
            cacheManager = assetCacheManager
        )

        envEntities = EnvironmentBuilder.build(
            engine = engine,
            scene = scene,
            tracker = tracker,
            materials = materials,
            externalModels = externalModels,
            valleyGrid = valleyGrid,
            initialQuality = currentQuality
        )

        val heroVehicle = GlbVehicleAttachment(externalModels)
        heroVehicle.attachToScene(engine, scene)
        vehicleAttachment = heroVehicle

        val initialState = physics.currentState
        heroVehicle.updateFromTelemetry(engine, initialState)
        chaseCamera.reset(heroVehicle.getCameraTargetPosition(initialState), initialState.yawRadians)

        GraphicsQualityManager.applyQuality(
            preset = currentQuality,
            view = view,
            scene = scene,
            sunEntity = sunEntity,
            lightManager = engine.lightManager,
            envEntities = envEntities,
            externalModels = externalModels
        )
        val cacheStats = assetCacheManager.snapshotStats()
        Log.i(
            "RacingAssetCache",
            "startup quality=$currentQuality shaderHits=${cacheStats.shaderCacheHits}/${cacheStats.shaderCacheHits + cacheStats.shaderCacheMisses} " +
                "valleyGridHit=${cacheStats.valleyGridCacheHit} glbLoadedBytes=${externalModels.bytesLoadedNow} " +
                "glbDeferredBytes=${externalModels.bytesDeferredAtStartup}"
        )
        _isReady.value = true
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
                    engine.destroySwapChain(it)
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                if (isDestroyed || width <= 0 || height <= 0) return
                view.viewport = Viewport(0, 0, width, height)
                viewportAspect = width.toDouble() / height.toDouble()
                camera.setProjection(55.0, viewportAspect, 0.35, 2200.0, Camera.Fov.VERTICAL)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    fun updateInput(input: DrivingInput) {
        latestInput.set(input)
    }

    fun setQuality(quality: GraphicsQuality) {
        if (currentQuality == quality || isDestroyed) return
        currentQuality = quality
        if (_isReady.value) {
            GraphicsQualityManager.applyQuality(
                preset = quality,
                view = view,
                scene = scene,
                sunEntity = sunEntity,
                lightManager = engine.lightManager,
                envEntities = envEntities,
                externalModels = externalModels
            )
        }
        _performance.value = _performance.value.copy(quality = quality)
    }

    fun resetVehicleToGrid() {
        physics.resetToStartingGrid()
        val s = physics.currentState
        val attachment = vehicleAttachment
        if (attachment != null) {
            attachment.updateFromTelemetry(engine, s)
            chaseCamera.reset(attachment.getCameraTargetPosition(s), s.yawRadians)
        }
        _vehicleState.value = s
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        lastFrameNs = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    fun stop() {
        isRunning = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun renderFrame(frameTimeNanos: Long) {
        if (isDestroyed) return
        val sc = swapChain ?: return

        val dtNs = if (lastFrameNs == 0L) 16_666_667L else (frameTimeNanos - lastFrameNs)
        lastFrameNs = frameTimeNanos
        val dtSec = (dtNs / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)

        val attachment = vehicleAttachment
        if (_isReady.value && attachment != null) {
            // 1. Step modular vehicle physics
            val state = physics.step(dtSec, latestInput.get())
            _vehicleState.value = state

            // 2. Update VehicleAttachment (Phase 1 placeholder or Phase 2 GLB)
            attachment.updateFromTelemetry(engine, state)
            val camTarget = attachment.getCameraTargetPosition(state)

            // 3. Update independent chase camera
            val camPose = chaseCamera.update(dtSec, state, camTarget)
            camera.setProjection(camPose.fovDegrees, viewportAspect, 0.35, 2200.0, Camera.Fov.VERTICAL)
            camera.lookAt(
                camPose.eye.x.toDouble(), camPose.eye.y.toDouble(), camPose.eye.z.toDouble(),
                camPose.target.x.toDouble(), camPose.target.y.toDouble(), camPose.target.z.toDouble(),
                camPose.up.x.toDouble(), camPose.up.y.toDouble(), camPose.up.z.toDouble()
            )
        }

        // 4. Record frame pacing metrics
        frameMonitor.recordFrame(dtNs)?.let { (fps, ms) ->
            _performance.value = PerformanceTelemetry(
                fps = fps,
                frameTimeMs = ms,
                quality = currentQuality
            )
        }

        // 5. Render Filament frame once scene & materials are ready
        if (_isReady.value && renderer.beginFrame(sc, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
        }
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        stop()
        uiHelper.detach()
        displayHelper.detach()

        vehicleAttachment?.detachFromScene(engine, scene)
        externalModels.destroy(scene)
        tracker.destroyAll(engine)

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
}
