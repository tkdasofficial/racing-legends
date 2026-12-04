package com.example.environment

import com.example.map.CircuitMap
import com.example.performance.GraphicsQuality
import com.example.rendering.FilamentResourceTracker
import com.example.rendering.MeshBuilder
import com.example.rendering.PbrMaterials
import com.example.terrain.AlpineTerrain
import com.example.track.Vec3
import com.google.android.filament.Engine
import com.google.android.filament.Scene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ForestSectorEntities(
    val entities: List<Int>,
    val centerX: Float,
    val centerZ: Float,
    val radiusMargin: Float,
    var inScene: Boolean
)

data class EnvironmentEntities(
    val permanentEntities: List<Int>,
    val lowForestSectors: List<ForestSectorEntities> = emptyList(),
    val midForestSectors: List<ForestSectorEntities> = emptyList(),
    val detailForestSectors: List<ForestSectorEntities> = emptyList(),
    val externalDetailGroups: MutableList<ExternalModelManager.InstancedGroup> = mutableListOf(),
    val externalMidGroups: MutableList<ExternalModelManager.InstancedGroup> = mutableListOf(),
    val externalDetailLazyGroups: List<ExternalModelManager.LazyInstancedGroup> = emptyList(),
    val externalMidLazyGroups: List<ExternalModelManager.LazyInstancedGroup> = emptyList()
) {
    /**
     * Zero-allocation incremental spatial + view-cone culling for procedural Pine & Fir forest sectors.
     */
    fun updateForestCulling(
        scene: Scene,
        camX: Float,
        camZ: Float,
        showMid: Boolean,
        showDetail: Boolean,
        maxDist: Float,
        camFwdX: Float = 0f,
        camFwdZ: Float = 0f
    ) {
        cullSectorList(scene, lowForestSectors, camX, camZ, tierEnabled = true, maxDist = maxDist, camFwdX = camFwdX, camFwdZ = camFwdZ)
        cullSectorList(scene, midForestSectors, camX, camZ, tierEnabled = showMid, maxDist = maxDist, camFwdX = camFwdX, camFwdZ = camFwdZ)
        cullSectorList(scene, detailForestSectors, camX, camZ, tierEnabled = showDetail, maxDist = maxDist, camFwdX = camFwdX, camFwdZ = camFwdZ)
    }

    private fun cullSectorList(
        scene: Scene,
        sectors: List<ForestSectorEntities>,
        camX: Float,
        camZ: Float,
        tierEnabled: Boolean,
        maxDist: Float,
        camFwdX: Float,
        camFwdZ: Float
    ) {
        val useConeCull = (camFwdX * camFwdX + camFwdZ * camFwdZ) > 0.5f
        val rearGuardSq = (maxDist * 0.42f) * (maxDist * 0.42f)
        for (i in sectors.indices) {
            val s = sectors[i]
            val shouldShow = if (!tierEnabled) {
                false
            } else {
                val limit = maxDist + s.radiusMargin
                val dx = s.centerX - camX
                val dz = s.centerZ - camZ
                val distSq = dx * dx + dz * dz
                if (distSq > limit * limit) {
                    false
                } else if (useConeCull && distSq > rearGuardSq) {
                    val dist = kotlin.math.sqrt(distSq)
                    val dot = (dx * camFwdX + dz * camFwdZ) / dist
                    dot > -0.45f
                } else {
                    true
                }
            }
            if (shouldShow != s.inScene) {
                val ents = s.entities
                for (e in ents.indices) {
                    if (shouldShow) scene.addEntity(ents[e]) else scene.removeEntity(ents[e])
                }
                s.inScene = shouldShow
            }
        }
    }
}

/**
 * Builds the photorealistic Alpine racing environment:
 * - Normal-mapped asphalt circuit with racing groove, FIA curbs, drainage edge, and checkered grid
 * - 25 multi-biome valley terrain chunks + ridged Alpine mountain ring
 * - Corrugated galvanized W-beam guardrails + retro-reflective roadside delineator bollards
 * - External CC0 Poly Haven 3D GLB assets (instanced via gltfio + runtime LOD optimized)
 * - Multi-species organic Pine & Fir trees with real scanned bark & alpha-cutout needle boughs
 *   rendered across all quality tiers (LOW, MEDIUM, HIGH) with sector-based distance culling
 */
object EnvironmentBuilder {

    class PrecomputedValleyGrid(
        val heightGrid: FloatArray,
        val distRoadGrid: FloatArray
    )

    enum class ProceduralMaterialKey {
        ROAD, TERRAIN, METAL, FOLIAGE_UNTEXTURED, SIGN, START_LIGHT,
        PINE_BARK, PINE_NEEDLES, FIR_BARK, FIR_NEEDLES
    }

    enum class ForestTier { LOW, MID, DETAIL }

    class PreparedProceduralMesh(
        val mesh: MeshBuilder.PreparedMesh,
        val materialKey: ProceduralMaterialKey,
        val castShadows: Boolean,
        val receiveShadows: Boolean
    )

    class PreparedForestSector(
        val tier: ForestTier,
        val centerX: Float,
        val centerZ: Float,
        val radiusMargin: Float,
        val meshes: List<PreparedProceduralMesh>
    )

    class PreparedGlbSpec(
        val assetPath: String,
        val placements: List<InstancePlacement>,
        val category: ExternalModelManager.CullCategory,
        val castShadows: Boolean,
        val receiveShadows: Boolean
    )

    class PreparedWorldData(
        val permanentMeshes: List<PreparedProceduralMesh>,
        val forestSectors: List<PreparedForestSector>,
        val coreGlbSpecs: List<PreparedGlbSpec>,
        val midGlbSpecs: List<PreparedGlbSpec>,
        val detailGlbSpecs: List<PreparedGlbSpec>
    )

    fun precomputeValleyGrid(cacheManager: AssetCacheManager? = null): PrecomputedValleyGrid {
        val totalDivs = AlpineTerrain.VALLEY_GRID_DIVISIONS
        val gridSide = totalDivs + 1
        val specSignature = "${CircuitMap.geometrySignature()}|${AlpineTerrain.terrainSignature()}"

        val computeGrid = {
            val extent = AlpineTerrain.VALLEY_HALF_EXTENT
            val cellSize = (extent * 2f) / totalDivs

            val heightGrid = FloatArray(gridSide * gridSide)
            val distRoadGrid = FloatArray(gridSide * gridSide)
            var rowHint: Int? = null
            for (gz in 0 until gridSide) {
                val worldZ = -extent + gz * cellSize
                var colHint = rowHint
                for (gx in 0 until gridSide) {
                    val worldX = -extent + gx * cellSize
                    val closest = CircuitMap.spline.closestPoint(worldX, worldZ, colHint)
                    colHint = closest.index
                    if (gx == 0) rowHint = closest.index
                    val idx = gz * gridSide + gx
                    heightGrid[idx] = AlpineTerrain.sampleValleyHeight(worldX, worldZ, closest)
                    distRoadGrid[idx] = closest.distanceToCenterline
                }
            }
            PrecomputedValleyGrid(heightGrid, distRoadGrid)
        }

        return cacheManager?.loadOrComputeValleyGrid(specSignature, gridSide, computeGrid)
            ?: computeGrid()
    }

    /**
     * Generates all procedural road, terrain, guardrail, signage, forest, and GLB placement buffers
     * concurrently on `Dispatchers.Default`, keeping zero work on the Main thread.
     */
    suspend fun prepareCpuWorldAsync(
        valleyGrid: PrecomputedValleyGrid,
        quality: GraphicsQuality
    ): PreparedWorldData = coroutineScope {
        val roadJob = async(Dispatchers.Default) { prepareTrackRoadChunks() }
        val valleyJob = async(Dispatchers.Default) { prepareValleyTerrainChunks(valleyGrid) }
        val mountainJob = async(Dispatchers.Default) { prepareMountainRing() }
        val railJob = async(Dispatchers.Default) {
            prepareGuardrailsAndReflectors() + prepareStartFinishGantry() + prepareTrackSignage()
        }
        val infraJob = async(Dispatchers.Default) {
            ProceduralCircuitAssets.buildCircuitInfrastructure()
        }
        val forestJob = async(Dispatchers.Default) { prepareForestSectors(quality) }
        val glbSpecJob = async(Dispatchers.Default) { computeGlbPlacementSpecs(quality) }

        val permanent = ArrayList<PreparedProceduralMesh>(96).apply {
            addAll(roadJob.await())
            addAll(valleyJob.await())
            addAll(mountainJob.await())
            addAll(railJob.await())
            addAll(infraJob.await())
        }
        val (coreGlbs, midGlbs, detailGlbs) = glbSpecJob.await()
        PreparedWorldData(
            permanentMeshes = permanent,
            forestSectors = forestJob.await(),
            coreGlbSpecs = coreGlbs,
            midGlbSpecs = midGlbs,
            detailGlbSpecs = detailGlbs
        )
    }

    /**
     * Uploads prepared procedural meshes and forest sectors to Filament in time-budgeted batches
     * (~5ms per frame slice) separated by `yield()` checkpoints so startup stays smooth with zero ANR.
     */
    suspend fun uploadPreparedProceduralChunked(
        engine: Engine,
        scene: Scene,
        tracker: FilamentResourceTracker,
        materials: PbrMaterials,
        prepared: PreparedWorldData,
        quality: GraphicsQuality,
        camX: Float,
        camZ: Float,
        isAborted: () -> Boolean,
        onBatchUploaded: (uploadedMeshes: Int, totalMeshes: Int) -> Unit = { _, _ -> }
    ): EnvironmentEntities? {
        val permanent = ArrayList<Int>(prepared.permanentMeshes.size)
        val totalToUpload = prepared.permanentMeshes.size +
            prepared.forestSectors.sumOf { it.meshes.size }
        var done = 0
        var batchStartNs = System.nanoTime()
        val budgetNs = 5_000_000L

        for (i in prepared.permanentMeshes.indices) {
            if (isAborted()) return null
            val item = prepared.permanentMeshes[i]
            val entity = item.mesh.upload(
                engine = engine,
                tracker = tracker,
                materialInstance = resolveMaterial(materials, item.materialKey),
                castShadows = item.castShadows,
                receiveShadows = item.receiveShadows
            )
            scene.addEntity(entity)
            permanent.add(entity)
            done++
            if (System.nanoTime() - batchStartNs >= budgetNs || done % 6 == 0) {
                onBatchUploaded(done, totalToUpload)
                yield()
                batchStartNs = System.nanoTime()
            }
        }

        val lowSectors = mutableListOf<ForestSectorEntities>()
        val midSectors = mutableListOf<ForestSectorEntities>()
        val detailSectors = mutableListOf<ForestSectorEntities>()

        val tierCfg = com.example.performance.GraphicsQualityManager.configFor(quality)
        val showMid = tierCfg.showMid
        val showDetail = tierCfg.showDetail
        val cullDist = tierCfg.forestCullDist

        for (sIdx in prepared.forestSectors.indices) {
            if (isAborted()) return null
            val sector = prepared.forestSectors[sIdx]
            val entities = ArrayList<Int>(sector.meshes.size)
            val tierActive = when (sector.tier) {
                ForestTier.LOW -> true
                ForestTier.MID -> showMid
                ForestTier.DETAIL -> showDetail
            }
            val limit = cullDist + sector.radiusMargin
            val dx = sector.centerX - camX
            val dz = sector.centerZ - camZ
            val initiallyVisible = tierActive && (dx * dx + dz * dz <= limit * limit)

            for (mIdx in sector.meshes.indices) {
                val item = sector.meshes[mIdx]
                val entity = item.mesh.upload(
                    engine = engine,
                    tracker = tracker,
                    materialInstance = resolveMaterial(materials, item.materialKey),
                    castShadows = item.castShadows,
                    receiveShadows = item.receiveShadows
                )
                if (initiallyVisible) {
                    scene.addEntity(entity)
                }
                entities.add(entity)
                done++
            }

            val runtimeSector = ForestSectorEntities(
                entities = entities,
                centerX = sector.centerX,
                centerZ = sector.centerZ,
                radiusMargin = sector.radiusMargin,
                inScene = initiallyVisible
            )
            when (sector.tier) {
                ForestTier.LOW -> lowSectors.add(runtimeSector)
                ForestTier.MID -> midSectors.add(runtimeSector)
                ForestTier.DETAIL -> detailSectors.add(runtimeSector)
            }
            if (System.nanoTime() - batchStartNs >= budgetNs || sIdx % 3 == 0) {
                onBatchUploaded(done, totalToUpload)
                yield()
                batchStartNs = System.nanoTime()
            }
        }

        onBatchUploaded(totalToUpload, totalToUpload)
        return EnvironmentEntities(
            permanentEntities = permanent,
            lowForestSectors = lowSectors,
            midForestSectors = midSectors,
            detailForestSectors = detailSectors
        )
    }

    /**
     * Legacy synchronous entrypoint retained for compatibility with direct callers/tests.
     */
    fun build(
        engine: Engine,
        scene: Scene,
        tracker: FilamentResourceTracker,
        materials: PbrMaterials,
        externalModels: ExternalModelManager,
        valleyGrid: PrecomputedValleyGrid = precomputeValleyGrid(),
        initialQuality: GraphicsQuality = GraphicsQuality.MEDIUM,
        cacheManager: AssetCacheManager? = null
    ): EnvironmentEntities {
        val permanent = mutableListOf<Int>()
        for (item in prepareTrackRoadChunks() + prepareValleyTerrainChunks(valleyGrid) +
            prepareMountainRing() + prepareGuardrailsAndReflectors() +
            prepareStartFinishGantry() + prepareTrackSignage() +
            ProceduralCircuitAssets.buildCircuitInfrastructure()
        ) {
            val e = item.mesh.upload(
                engine = engine,
                tracker = tracker,
                materialInstance = resolveMaterial(materials, item.materialKey),
                castShadows = item.castShadows,
                receiveShadows = item.receiveShadows
            )
            scene.addEntity(e)
            permanent.add(e)
        }

        val lowSectors = mutableListOf<ForestSectorEntities>()
        val midSectors = mutableListOf<ForestSectorEntities>()
        val detailSectors = mutableListOf<ForestSectorEntities>()
        val showMid = initialQuality != GraphicsQuality.LOW
        val showDetail = initialQuality == GraphicsQuality.HIGH || initialQuality == GraphicsQuality.ULTRA

        for (sector in prepareForestSectors(initialQuality)) {
            val ents = sector.meshes.map { item ->
                val e = item.mesh.upload(
                    engine, tracker, resolveMaterial(materials, item.materialKey),
                    castShadows = item.castShadows, receiveShadows = item.receiveShadows
                )
                val vis = when (sector.tier) {
                    ForestTier.LOW -> true
                    ForestTier.MID -> showMid
                    ForestTier.DETAIL -> showDetail
                }
                if (vis) scene.addEntity(e)
                e
            }
            val rs = ForestSectorEntities(ents, sector.centerX, sector.centerZ, sector.radiusMargin,
                inScene = (sector.tier == ForestTier.LOW || (sector.tier == ForestTier.MID && showMid) || (sector.tier == ForestTier.DETAIL && showDetail)))
            when (sector.tier) {
                ForestTier.LOW -> lowSectors.add(rs)
                ForestTier.MID -> midSectors.add(rs)
                ForestTier.DETAIL -> detailSectors.add(rs)
            }
        }

        val (coreSpecs, midSpecs, detailSpecs) = computeGlbPlacementSpecs(initialQuality)
        for (spec in coreSpecs) {
            externalModels.loadInstancedGlb(
                spec.assetPath, spec.placements, scene, addToSceneInitially = true,
                cacheManager = cacheManager, quality = initialQuality,
                category = spec.category, castShadows = spec.castShadows, receiveShadows = spec.receiveShadows
            )
        }

        val externalMidLazy = mutableListOf<ExternalModelManager.LazyInstancedGroup>()
        val externalMidLoaded = mutableListOf<ExternalModelManager.InstancedGroup>()
        for (spec in midSpecs) {
            if (showMid) {
                val grp = externalModels.loadInstancedGlb(
                    spec.assetPath, spec.placements, scene, addToSceneInitially = true,
                    cacheManager = cacheManager, quality = initialQuality,
                    category = spec.category, castShadows = spec.castShadows, receiveShadows = spec.receiveShadows
                )
                if (grp != null) {
                    externalMidLoaded.add(grp)
                    externalMidLazy.add(ExternalModelManager.LazyInstancedGroup(spec.assetPath, spec.placements, 0L, spec.category, spec.castShadows, spec.receiveShadows, grp))
                }
            } else {
                externalModels.registerDeferredGroup(spec.assetPath, spec.placements, spec.category, spec.castShadows, spec.receiveShadows)
                    ?.let { externalMidLazy.add(it) }
            }
        }

        val externalDetailLazy = mutableListOf<ExternalModelManager.LazyInstancedGroup>()
        val externalDetailLoaded = mutableListOf<ExternalModelManager.InstancedGroup>()
        for (spec in detailSpecs) {
            if (showDetail) {
                val grp = externalModels.loadInstancedGlb(
                    spec.assetPath, spec.placements, scene, addToSceneInitially = true,
                    cacheManager = cacheManager, quality = initialQuality,
                    category = spec.category, castShadows = spec.castShadows, receiveShadows = spec.receiveShadows
                )
                if (grp != null) {
                    externalDetailLoaded.add(grp)
                    externalDetailLazy.add(ExternalModelManager.LazyInstancedGroup(spec.assetPath, spec.placements, 0L, spec.category, spec.castShadows, spec.receiveShadows, grp))
                }
            } else {
                externalModels.registerDeferredGroup(spec.assetPath, spec.placements, spec.category, spec.castShadows, spec.receiveShadows)
                    ?.let { externalDetailLazy.add(it) }
            }
        }

        return EnvironmentEntities(
            permanentEntities = permanent,
            lowForestSectors = lowSectors,
            midForestSectors = midSectors,
            detailForestSectors = detailSectors,
            externalDetailGroups = externalDetailLoaded,
            externalMidGroups = externalMidLoaded,
            externalDetailLazyGroups = externalDetailLazy,
            externalMidLazyGroups = externalMidLazy
        )
    }

    private fun resolveMaterial(materials: PbrMaterials, key: ProceduralMaterialKey) = when (key) {
        ProceduralMaterialKey.ROAD -> materials.roadInstance
        ProceduralMaterialKey.TERRAIN -> materials.terrainInstance
        ProceduralMaterialKey.METAL -> materials.metalInstance
        ProceduralMaterialKey.FOLIAGE_UNTEXTURED -> materials.foliageInstance
        ProceduralMaterialKey.SIGN -> materials.signInstance
        ProceduralMaterialKey.START_LIGHT -> materials.startLightRedInstance
        ProceduralMaterialKey.PINE_BARK -> materials.pineBarkInstance
        ProceduralMaterialKey.PINE_NEEDLES -> materials.pineFoliageInstance
        ProceduralMaterialKey.FIR_BARK -> materials.firBarkInstance
        ProceduralMaterialKey.FIR_NEEDLES -> materials.firFoliageInstance
    }

    private fun prepareTrackRoadChunks(): List<PreparedProceduralMesh> {
        val out = ArrayList<PreparedProceduralMesh>(25)
        val samples = CircuitMap.spline.samples
        val total = samples.size
        val chunkCount = 24
        val stepPerChunk = total / chunkCount
        val crossCols = 7

        for (c in 0 until chunkCount) {
            val startIdx = c * stepPerChunk
            val endIdx = if (c == chunkCount - 1) total else (c + 1) * stepPerChunk
            val ringCount = (endIdx - startIdx) + 1
            val mesh = MeshBuilder(ringCount * crossCols)

            for (r in 0 until ringCount) {
                val sampleIdx = (startIdx + r) % total
                val s = samples[sampleIdx]
                val vCoord = (startIdx + r) * 0.75f / 7.5f

                val absCurv = abs(s.curvature)
                val isCorner = absCurv > 0.0055f
                val curbPhase = ((startIdx + r) / 3) % 2 == 0

                val nextCurv = abs(samples[(sampleIdx + 45) % total].curvature)
                val brakingDarken = if (nextCurv > 0.011f && absCurv < 0.006f) 0.86f else 1.0f

                val offsets = floatArrayOf(
                    -8.0f,
                    -CircuitMap.CURB_OUTER_HALF_WIDTH,
                    -CircuitMap.ASPHALT_HALF_WIDTH,
                    0f,
                    CircuitMap.ASPHALT_HALF_WIDTH,
                    CircuitMap.CURB_OUTER_HALF_WIDTH,
                    8.0f
                )
                val kerbLiftLeft = if ((s.curvature < -0.0055f || absCurv > 0.0085f) && curbPhase) 0.048f else 0.024f
                val kerbLiftRight = if ((s.curvature > 0.0055f || absCurv > 0.0085f) && curbPhase) 0.048f else 0.024f
                val yOffsets = floatArrayOf(-0.32f, kerbLiftLeft, 0.0f, 0.025f, 0.0f, kerbLiftRight, -0.32f)
                val uCoords = floatArrayOf(0.02f, 0.02f, 0.0f, 0.5f, 1.0f, 0.98f, 0.98f)

                for (col in 0 until crossCols) {
                    val pos = s.position + s.right * offsets[col] + s.normal * yOffsets[col]
                    val (cr, cg, cb, zoneAlpha) = when (col) {
                        0, 6 -> QuadColor(0.55f, 0.54f, 0.48f, 0.15f)
                        1, 5 -> {
                            val activeSide = (col == 1 && s.curvature < -0.0055f) ||
                                (col == 5 && s.curvature > 0.0055f) ||
                                (isCorner && absCurv > 0.0085f)
                            if (activeSide) {
                                if (curbPhase) QuadColor(0.78f, 0.13f, 0.12f, 0.60f)
                                else QuadColor(0.88f, 0.89f, 0.90f, 0.60f)
                            } else {
                                QuadColor(0.40f, 0.42f, 0.44f, 0.60f)
                            }
                        }
                        else -> QuadColor(brakingDarken, brakingDarken, brakingDarken, 1.0f)
                    }

                    mesh.addVertex(
                        pos = pos,
                        normal = s.normal,
                        tangent = s.tangent,
                        u = uCoords[col],
                        v = vCoord,
                        r = cr,
                        g = cg,
                        b = cb,
                        a = zoneAlpha
                    )
                }
            }

            for (r in 0 until ringCount - 1) {
                val row0 = r * crossCols
                val row1 = (r + 1) * crossCols
                for (col in 0 until crossCols - 1) {
                    mesh.addQuad(row0 + col, row0 + col + 1, row1 + col + 1, row1 + col)
                }
            }

            out.add(
                PreparedProceduralMesh(
                    mesh = mesh.prepareMesh(),
                    materialKey = ProceduralMaterialKey.ROAD,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        }

        // Start/Finish Checkered Line & Starting Grid Box:
        // Lift +0.042m above nominal surface (cleanly clearing the 0.025m centerline camber crown to prevent Z-fighting)
        val startMesh = MeshBuilder(128)
        val checkerCols = 14
        val checkerRows = 2
        val rowLen = 0.82f
        val colWidth = (CircuitMap.ASPHALT_WIDTH_METERS - 1.0f) / checkerCols
        for (row in 0 until checkerRows) {
            val sCenter = CircuitMap.START_LINE_DISTANCE + (row - 0.5f) * rowLen
            val ts = CircuitMap.spline.sampleAtDistance(sCenter)
            for (col in 0 until checkerCols) {
                val x0 = -CircuitMap.ASPHALT_HALF_WIDTH + 0.5f + col * colWidth
                val x1 = x0 + colWidth
                val vCol = if ((row + col) % 2 == 0) 0.88f else 0.10f
                val lift = ts.normal * 0.042f
                val p0 = ts.position + ts.right * x0 - ts.tangent * (rowLen * 0.5f) + lift
                val p1 = ts.position + ts.right * x1 - ts.tangent * (rowLen * 0.5f) + lift
                val p2 = ts.position + ts.right * x1 + ts.tangent * (rowLen * 0.5f) + lift
                val p3 = ts.position + ts.right * x0 + ts.tangent * (rowLen * 0.5f) + lift
                val i0 = startMesh.addVertex(p0, ts.normal, ts.tangent, 0.5f, 0.5f, vCol, vCol, vCol)
                val i1 = startMesh.addVertex(p1, ts.normal, ts.tangent, 0.5f, 0.5f, vCol, vCol, vCol)
                val i2 = startMesh.addVertex(p2, ts.normal, ts.tangent, 0.5f, 0.5f, vCol, vCol, vCol)
                val i3 = startMesh.addVertex(p3, ts.normal, ts.tangent, 0.5f, 0.5f, vCol, vCol, vCol)
                startMesh.addQuad(i0, i1, i2, i3)
            }
        }
        val gridS = CircuitMap.spline.sampleAtDistance(CircuitMap.START_LINE_DISTANCE - 4.5f)
        val gridLift = gridS.normal * 0.041f
        val gx0 = startMesh.addVertex(gridS.position - gridS.right * 1.15f + gridS.tangent * 0.15f + gridLift, gridS.normal, gridS.tangent, 0.5f, 0.5f, 0.88f, 0.88f, 0.88f)
        val gx1 = startMesh.addVertex(gridS.position + gridS.right * 1.15f + gridS.tangent * 0.15f + gridLift, gridS.normal, gridS.tangent, 0.5f, 0.5f, 0.88f, 0.88f, 0.88f)
        val gx2 = startMesh.addVertex(gridS.position + gridS.right * 1.15f + gridS.tangent * 0.35f + gridLift, gridS.normal, gridS.tangent, 0.5f, 0.5f, 0.88f, 0.88f, 0.88f)
        val gx3 = startMesh.addVertex(gridS.position - gridS.right * 1.15f + gridS.tangent * 0.35f + gridLift, gridS.normal, gridS.tangent, 0.5f, 0.5f, 0.88f, 0.88f, 0.88f)
        startMesh.addQuad(gx0, gx1, gx2, gx3)

        out.add(
            PreparedProceduralMesh(
                mesh = startMesh.prepareMesh(),
                materialKey = ProceduralMaterialKey.FOLIAGE_UNTEXTURED,
                castShadows = false,
                receiveShadows = true
            )
        )
        return out
    }

    private fun prepareValleyTerrainChunks(valleyGrid: PrecomputedValleyGrid): List<PreparedProceduralMesh> {
        val out = ArrayList<PreparedProceduralMesh>(25)
        val totalDivs = AlpineTerrain.VALLEY_GRID_DIVISIONS
        val gridSide = totalDivs + 1
        val chunksPerAxis = 5
        val divsPerChunk = totalDivs / chunksPerAxis
        val extent = AlpineTerrain.VALLEY_HALF_EXTENT
        val cellSize = (extent * 2f) / totalDivs

        val heightGrid = valleyGrid.heightGrid
        val distRoadGrid = valleyGrid.distRoadGrid
        val twoCell = 2f * cellSize

        for (cz in 0 until chunksPerAxis) {
            for (cx in 0 until chunksPerAxis) {
                val vertsPerSide = divsPerChunk + 1
                val mesh = MeshBuilder(vertsPerSide * vertsPerSide)
                val xStartIdx = cx * divsPerChunk
                val zStartIdx = cz * divsPerChunk

                for (iz in 0..divsPerChunk) {
                    val gz = zStartIdx + iz
                    val worldZ = -extent + gz * cellSize
                    val gzPrev = (gz - 1).coerceAtLeast(0)
                    val gzNext = (gz + 1).coerceAtMost(totalDivs)
                    for (ix in 0..divsPerChunk) {
                        val gx = xStartIdx + ix
                        val worldX = -extent + gx * cellSize
                        val gxPrev = (gx - 1).coerceAtLeast(0)
                        val gxNext = (gx + 1).coerceAtMost(totalDivs)

                        val idx = gz * gridSide + gx
                        val y = heightGrid[idx]
                        val hL = heightGrid[gz * gridSide + gxPrev]
                        val hR = heightGrid[gz * gridSide + gxNext]
                        val hD = heightGrid[gzPrev * gridSide + gx]
                        val hU = heightGrid[gzNext * gridSide + gx]
                        val normal = Vec3(hL - hR, twoCell, hD - hU).normalized()

                        val distRoad = distRoadGrid[idx]
                        val slope = 1f - normal.y.coerceIn(0f, 1f)
                        val patchNoise = sin(worldX * 0.025f) * cos(worldZ * 0.023f) * 0.5f + 0.5f

                        val gravelW = (1f - ((distRoad - CircuitMap.CURB_OUTER_HALF_WIDTH) / 7.0f).coerceIn(0f, 1f))
                        val meadowW = patchNoise
                        val rockW = ((slope - 0.12f) * 4.5f).coerceIn(0f, 0.92f)

                        mesh.addVertex(
                            pos = Vec3(worldX, y, worldZ),
                            normal = normal,
                            tangent = Vec3(1f, 0f, 0f),
                            u = worldX / 9.5f,
                            v = worldZ / 9.5f,
                            r = gravelW,
                            g = meadowW,
                            b = rockW,
                            a = 0.0f
                        )
                    }
                }

                for (iz in 0 until divsPerChunk) {
                    for (ix in 0 until divsPerChunk) {
                        val i0 = iz * vertsPerSide + ix
                        val i1 = i0 + 1
                        val i2 = i0 + vertsPerSide + 1
                        val i3 = i0 + vertsPerSide
                        mesh.addQuad(i0, i3, i2, i1)
                    }
                }

                out.add(
                    PreparedProceduralMesh(
                        mesh = mesh.prepareMesh(),
                        materialKey = ProceduralMaterialKey.TERRAIN,
                        castShadows = false,
                        receiveShadows = true
                    )
                )
            }
        }
        return out
    }

    private fun prepareMountainRing(): List<PreparedProceduralMesh> {
        val rings = AlpineTerrain.MOUNTAIN_RADIAL_RINGS
        val segs = AlpineTerrain.MOUNTAIN_ANGULAR_SEGMENTS
        val mesh = MeshBuilder((rings + 1) * (segs + 1))

        for (ri in 0..rings) {
            val t = ri.toFloat() / rings.toFloat()
            val radius = AlpineTerrain.MOUNTAIN_INNER_RADIUS +
                t * (AlpineTerrain.MOUNTAIN_OUTER_RADIUS - AlpineTerrain.MOUNTAIN_INNER_RADIUS)
            for (si in 0..segs) {
                val angle = (si.toFloat() / segs.toFloat()) * (2.0 * PI).toFloat()
                val x = cos(angle) * radius
                val z = sin(angle) * radius
                val y = AlpineTerrain.sampleMountainHeight(x, z)

                val eps = 10f
                val hL = AlpineTerrain.sampleMountainHeight(x - eps, z)
                val hR = AlpineTerrain.sampleMountainHeight(x + eps, z)
                val hD = AlpineTerrain.sampleMountainHeight(x, z - eps)
                val hU = AlpineTerrain.sampleMountainHeight(x, z + eps)
                val normal = Vec3(hL - hR, 2f * eps, hD - hU).normalized()

                val slope = 1f - normal.y.coerceIn(0f, 1f)
                val rockW = (((y - 55f) / 60f) + slope * 1.1f).coerceIn(0f, 1f)
                val snowW = (((y - 175f) / 68f) * (1f - slope * 0.85f)).coerceIn(0f, 0.92f)

                mesh.addVertex(
                    pos = Vec3(x, y, z),
                    normal = normal,
                    tangent = Vec3(-sin(angle), 0f, cos(angle)),
                    u = x / 18f,
                    v = z / 18f,
                    r = 0.08f,
                    g = 0.45f,
                    b = rockW,
                    a = snowW
                )
            }
        }

        val stride = segs + 1
        for (ri in 0 until rings) {
            for (si in 0 until segs) {
                val i0 = ri * stride + si
                val i1 = i0 + 1
                val i2 = i0 + stride + 1
                val i3 = i0 + stride
                mesh.addQuad(i0, i1, i2, i3)
            }
        }

        return listOf(
            PreparedProceduralMesh(
                mesh = mesh.prepareMesh(),
                materialKey = ProceduralMaterialKey.TERRAIN,
                castShadows = false,
                receiveShadows = true
            )
        )
    }

    private fun prepareGuardrailsAndReflectors(): List<PreparedProceduralMesh> {
        val out = ArrayList<PreparedProceduralMesh>(13)
        val samples = CircuitMap.spline.samples
        val step = 5 // ~3.75m
        val chunkCount = 12
        val samplesPerChunk = samples.size / chunkCount
        val reflectorMesh = MeshBuilder(800)

        for (c in 0 until chunkCount) {
            val start = c * samplesPerChunk
            val end = if (c == chunkCount - 1) samples.size else (c + 1) * samplesPerChunk
            val mesh = MeshBuilder(2200)

            for (side in floatArrayOf(-1f, 1f)) {
                var idx = start
                while (idx < end) {
                    val nextIdx = (idx + step) % samples.size
                    val s0 = samples[idx]
                    val s1 = samples[nextIdx]

                    val p0 = s0.position + s0.right * (side * CircuitMap.BARRIER_HALF_WIDTH)
                    val p1 = s1.position + s1.right * (side * CircuitMap.BARRIER_HALF_WIDTH)
                    val segDir = (p1 - p0).normalized()
                    val inwardNormal = -s0.right * side

                    val wWaveOut = inwardNormal * 0.06f
                    val low0 = p0 + Vec3(0f, 0.42f, 0f)
                    val midIn0 = p0 + Vec3(0f, 0.56f, 0f) + wWaveOut
                    val midOut0 = p0 + Vec3(0f, 0.70f, 0f)
                    val high0 = p0 + Vec3(0f, 0.85f, 0f) + wWaveOut * 0.5f

                    val low1 = p1 + Vec3(0f, 0.42f, 0f)
                    val midIn1 = p1 + Vec3(0f, 0.56f, 0f) + wWaveOut
                    val midOut1 = p1 + Vec3(0f, 0.70f, 0f)
                    val high1 = p1 + Vec3(0f, 0.85f, 0f) + wWaveOut * 0.5f

                    fun strip(a0: Vec3, a1: Vec3, b0: Vec3, b1: Vec3, shade: Float) {
                        val v0 = mesh.addVertex(a0, inwardNormal, segDir, 0f, 0f, 0.72f * shade, 0.75f * shade, 0.78f * shade)
                        val v1 = mesh.addVertex(a1, inwardNormal, segDir, 1f, 0f, 0.72f * shade, 0.75f * shade, 0.78f * shade)
                        val v2 = mesh.addVertex(b1, inwardNormal, segDir, 1f, 1f, 0.84f * shade, 0.87f * shade, 0.90f * shade)
                        val v3 = mesh.addVertex(b0, inwardNormal, segDir, 0f, 1f, 0.84f * shade, 0.87f * shade, 0.90f * shade)
                        mesh.addQuad(v0, v1, v2, v3)
                    }

                    strip(low0, low1, midIn0, midIn1, 0.88f)
                    strip(midIn0, midIn1, midOut0, midOut1, 1.02f)
                    strip(midOut0, midOut1, high0, high1, 0.94f)

                    val backOff = s0.right * (side * 0.14f)
                    val b0 = mesh.addVertex(high0, Vec3.UP, segDir, 0f, 0f, 0.70f, 0.73f, 0.76f)
                    val b1 = mesh.addVertex(high1, Vec3.UP, segDir, 1f, 0f, 0.70f, 0.73f, 0.76f)
                    val b2 = mesh.addVertex(high1 + backOff, Vec3.UP, segDir, 1f, 1f, 0.70f, 0.73f, 0.76f)
                    val b3 = mesh.addVertex(high0 + backOff, Vec3.UP, segDir, 0f, 1f, 0.70f, 0.73f, 0.76f)
                    mesh.addQuad(b0, b1, b2, b3)

                    val o0 = mesh.addVertex(low1 + backOff, -inwardNormal, -segDir, 0f, 0f, 0.56f, 0.59f, 0.64f)
                    val o1 = mesh.addVertex(low0 + backOff, -inwardNormal, -segDir, 1f, 0f, 0.56f, 0.59f, 0.64f)
                    val o2 = mesh.addVertex(high0 + backOff, -inwardNormal, -segDir, 1f, 1f, 0.64f, 0.67f, 0.71f)
                    val o3 = mesh.addVertex(high1 + backOff, -inwardNormal, -segDir, 0f, 1f, 0.64f, 0.67f, 0.71f)
                    mesh.addQuad(o0, o1, o2, o3)

                    if ((idx / step) % 2 == 0) {
                        val postCenter = p0 + backOff * 1.15f + Vec3(0f, 0.45f, 0f)
                        mesh.addBox(
                            center = postCenter,
                            halfExtents = Vec3(0.075f, 0.48f, 0.075f),
                            forward = segDir,
                            r = 0.46f, g = 0.49f, b = 0.54f
                        )
                    }

                    if ((idx / step) % 6 == 0) {
                        val refPos = p0 + inwardNormal * 0.06f + Vec3(0f, 0.96f, 0f)
                        val isOuterTurn = (side < 0f && s0.curvature > 0.007f) || (side > 0f && s0.curvature < -0.007f)
                        val (rr, rg, rb) = if (isOuterTurn) Triple(0.95f, 0.25f, 0.12f) else Triple(0.92f, 0.94f, 0.96f)
                        reflectorMesh.addBox(
                            center = refPos,
                            halfExtents = Vec3(0.05f, 0.14f, 0.05f),
                            forward = segDir,
                            r = rr, g = rg, b = rb
                        )
                    }

                    idx += step
                }
            }

            if (mesh.indexCount > 0) {
                out.add(
                    PreparedProceduralMesh(
                        mesh = mesh.prepareMesh(),
                        materialKey = ProceduralMaterialKey.METAL,
                        castShadows = false, // Rails hug ground; skipping thin-rail shadow pass saves ~12 draw calls
                        receiveShadows = true
                    )
                )
            }
        }

        if (reflectorMesh.indexCount > 0) {
            out.add(
                PreparedProceduralMesh(
                    mesh = reflectorMesh.prepareMesh(),
                    materialKey = ProceduralMaterialKey.FOLIAGE_UNTEXTURED,
                    castShadows = false,
                    receiveShadows = false
                )
            )
        }
        return out
    }

    private fun prepareStartFinishGantry(): List<PreparedProceduralMesh> {
        val out = ArrayList<PreparedProceduralMesh>(3)
        val s = CircuitMap.startGridPose()
        val trussMesh = MeshBuilder(256)
        val pillarOffset = CircuitMap.ASPHALT_HALF_WIDTH + 2.3f

        for (side in floatArrayOf(-1f, 1f)) {
            trussMesh.addBox(
                center = s.position + s.right * (side * pillarOffset) + Vec3(0f, 3.1f, 0f),
                halfExtents = Vec3(0.34f, 3.1f, 0.42f),
                forward = s.tangent,
                r = 0.22f, g = 0.25f, b = 0.30f
            )
        }
        trussMesh.addBox(
            center = s.position + Vec3(0f, 5.75f, 0f),
            halfExtents = Vec3(pillarOffset + 0.4f, 0.55f, 0.50f),
            forward = s.tangent,
            r = 0.15f, g = 0.20f, b = 0.28f
        )
        out.add(PreparedProceduralMesh(trussMesh.prepareMesh(), ProceduralMaterialKey.METAL, castShadows = true, receiveShadows = true))

        val bannerMesh = MeshBuilder(32)
        val facePos = s.position - s.tangent * 0.52f + Vec3(0f, 5.75f, 0f)
        val bW = 4.2f
        val bH = 0.48f
        val v0 = bannerMesh.addVertex(facePos - s.right * bW - Vec3(0f, bH, 0f), -s.tangent, s.right, 0.255f, 0.99f)
        val v1 = bannerMesh.addVertex(facePos + s.right * bW - Vec3(0f, bH, 0f), -s.tangent, s.right, 0.495f, 0.99f)
        val v2 = bannerMesh.addVertex(facePos + s.right * bW + Vec3(0f, bH, 0f), -s.tangent, s.right, 0.495f, 0.51f)
        val v3 = bannerMesh.addVertex(facePos - s.right * bW + Vec3(0f, bH, 0f), -s.tangent, s.right, 0.255f, 0.51f)
        bannerMesh.addQuad(v0, v1, v2, v3)
        out.add(PreparedProceduralMesh(bannerMesh.prepareMesh(), ProceduralMaterialKey.SIGN, castShadows = false, receiveShadows = false))

        val podMesh = MeshBuilder(160)
        for (i in -2..2) {
            podMesh.addBox(
                center = s.position - s.tangent * 0.54f + s.right * (i * 0.9f) + Vec3(0f, 5.05f, 0f),
                halfExtents = Vec3(0.14f, 0.14f, 0.08f),
                forward = s.tangent
            )
        }
        out.add(PreparedProceduralMesh(podMesh.prepareMesh(), ProceduralMaterialKey.START_LIGHT, castShadows = false, receiveShadows = false))
        return out
    }

    private fun prepareTrackSignage(): List<PreparedProceduralMesh> {
        val out = ArrayList<PreparedProceduralMesh>(2)
        val signMesh = MeshBuilder(256)
        val postMesh = MeshBuilder(256)

        for (spec in CircuitMap.brakingSigns) {
            val s = CircuitMap.spline.sampleAtDistance(spec.trackDistance)
            val basePos = s.position + s.right * (spec.sideSign * (CircuitMap.BARRIER_HALF_WIDTH + 0.65f))
            val signCenter = basePos + Vec3(0f, 1.55f, 0f)
            postMesh.addBox(basePos + Vec3(0f, 0.85f, 0f), Vec3(0.07f, 0.85f, 0.07f), s.tangent, r = 0.42f, g = 0.45f, b = 0.50f)

            val (u0, v0, u1, v1) = when (spec.label) {
                "150" -> listOf(0.005f, 0.008f, 0.328f, 0.492f)
                "100" -> listOf(0.338f, 0.008f, 0.661f, 0.492f)
                else -> listOf(0.671f, 0.008f, 0.995f, 0.492f)
            }
            val w = 0.85f
            val h = 0.50f
            val facePos = signCenter - s.tangent * 0.08f
            val i0 = signMesh.addVertex(facePos - s.right * w - Vec3(0f, h, 0f), -s.tangent, s.right, u0, v1)
            val i1 = signMesh.addVertex(facePos + s.right * w - Vec3(0f, h, 0f), -s.tangent, s.right, u1, v1)
            val i2 = signMesh.addVertex(facePos + s.right * w + Vec3(0f, h, 0f), -s.tangent, s.right, u1, v0)
            val i3 = signMesh.addVertex(facePos - s.right * w + Vec3(0f, h, 0f), -s.tangent, s.right, u0, v0)
            signMesh.addQuad(i0, i1, i2, i3)
        }

        val samples = CircuitMap.spline.samples
        for (i in samples.indices step 28) {
            val s = samples[i]
            if (abs(s.curvature) > 0.011f) {
                val side = if (s.curvature > 0f) -1f else 1f
                val basePos = s.position + s.right * (side * (CircuitMap.BARRIER_HALF_WIDTH + 0.5f))
                val signCenter = basePos + Vec3(0f, 1.35f, 0f)
                postMesh.addBox(basePos + Vec3(0f, 0.7f, 0f), Vec3(0.06f, 0.7f, 0.06f), s.tangent, r = 0.40f, g = 0.43f, b = 0.48f)

                val w = 0.65f
                val h = 0.45f
                val i0 = signMesh.addVertex(signCenter - s.right * w - Vec3(0f, h, 0f), -s.tangent, s.right, 0.005f, 0.992f)
                val i1 = signMesh.addVertex(signCenter + s.right * w - Vec3(0f, h, 0f), -s.tangent, s.right, 0.245f, 0.992f)
                val i2 = signMesh.addVertex(signCenter + s.right * w + Vec3(0f, h, 0f), -s.tangent, s.right, 0.245f, 0.508f)
                val i3 = signMesh.addVertex(signCenter - s.right * w + Vec3(0f, h, 0f), -s.tangent, s.right, 0.005f, 0.508f)
                signMesh.addQuad(i0, i1, i2, i3)
            }
        }

        if (postMesh.indexCount > 0) {
            out.add(PreparedProceduralMesh(postMesh.prepareMesh(), ProceduralMaterialKey.METAL, castShadows = false, receiveShadows = true))
        }
        if (signMesh.indexCount > 0) {
            out.add(PreparedProceduralMesh(signMesh.prepareMesh(), ProceduralMaterialKey.SIGN, castShadows = false, receiveShadows = false))
        }
        return out
    }

    /**
     * Generates organic Pine & Fir forest sectors across a 6x6 spatial grid.
     * Distributes sectors across LOW (always active), MID (MEDIUM+HIGH), and DETAIL (HIGH) tiers
     * so every graphics preset preserves natural Alpine forest framing, with shadow casting limited
     * to HIGH foliage & MED trunks to avoid expensive alpha-tested shadow overdraw on mobile GPUs.
     */
    private fun prepareForestSectors(quality: GraphicsQuality): List<PreparedForestSector> {
        val out = ArrayList<PreparedForestSector>(36)
        val gridCount = 6
        val sectorSize = (AlpineTerrain.VALLEY_HALF_EXTENT * 2f) / gridCount
        val sectorHalfDiag = sectorSize * 0.75f

        val treeDetail = if (quality == GraphicsQuality.LOW) {
            RealisticTreeBuilder.TreeDetailLevel.COMPACT
        } else {
            RealisticTreeBuilder.TreeDetailLevel.FULL
        }

        for (gz in 0 until gridCount) {
            for (gx in 0 until gridCount) {
                val sectorMinX = -AlpineTerrain.VALLEY_HALF_EXTENT + gx * sectorSize
                val sectorMinZ = -AlpineTerrain.VALLEY_HALF_EXTENT + gz * sectorSize
                val centerX = sectorMinX + sectorSize * 0.5f
                val centerZ = sectorMinZ + sectorSize * 0.5f

                val tier = when ((gx + gz) % 3) {
                    0 -> ForestTier.LOW
                    1 -> ForestTier.MID
                    else -> ForestTier.DETAIL
                }
                val candidates = when (tier) {
                    ForestTier.LOW -> 12
                    ForestTier.MID -> 14
                    ForestTier.DETAIL -> 16
                }

                val pineBark = MeshBuilder(420)
                val pineNeedles = MeshBuilder(980)
                val firBark = MeshBuilder(420)
                val firNeedles = MeshBuilder(980)

                val groveCenter = Vec3(
                    sectorMinX + (0.25f + hashFloat(gx * 41, gz * 17) * 0.5f) * sectorSize,
                    0f,
                    sectorMinZ + (0.25f + hashFloat(gx * 23, gz * 59) * 0.5f) * sectorSize
                )

                var treeHint: Int? = null
                for (k in 0 until candidates) {
                    val h1 = hashFloat(gx * 97 + k * 13, gz * 53 + k * 29)
                    val h2 = hashFloat(gx * 31 + k * 41, gz * 89 + k * 17)
                    val h3 = hashFloat(gx * 61 + k * 7, gz * 71 + k * 23)

                    val wx = if (k % 3 == 0) {
                        sectorMinX + (0.06f + h1 * 0.88f) * sectorSize
                    } else {
                        groveCenter.x + (h1 - 0.5f) * sectorSize * 0.72f
                    }
                    val wz = if (k % 3 == 0) {
                        sectorMinZ + (0.06f + h2 * 0.88f) * sectorSize
                    } else {
                        groveCenter.z + (h2 - 0.5f) * sectorSize * 0.72f
                    }

                    val closest = CircuitMap.spline.closestPoint(wx, wz, treeHint)
                    treeHint = closest.index
                    if (closest.distanceToCenterline < CircuitMap.BARRIER_HALF_WIDTH + 9.0f) continue

                    val groundY = AlpineTerrain.sampleValleyHeight(wx, wz, closest)
                    val scale = 0.76f + hashFloat(k * 19 + gx, gz * 7 + k) * 0.62f
                    val yaw = h1 * (2f * PI.toFloat())
                    val lean = (h2 - 0.5f) * 0.45f

                    if (h3 < 0.52f) {
                        RealisticTreeBuilder.appendTree(
                            barkMesh = pineBark,
                            foliageMesh = pineNeedles,
                            species = RealisticTreeBuilder.Species.PINE,
                            base = Vec3(wx, groundY - 0.18f, wz),
                            scale = scale,
                            yaw = yaw,
                            leanAmount = lean,
                            detailLevel = treeDetail
                        )
                    } else {
                        RealisticTreeBuilder.appendTree(
                            barkMesh = firBark,
                            foliageMesh = firNeedles,
                            species = RealisticTreeBuilder.Species.FIR,
                            base = Vec3(wx, groundY - 0.18f, wz),
                            scale = scale,
                            yaw = yaw,
                            leanAmount = lean,
                            detailLevel = treeDetail
                        )
                    }
                }

                val castTrunkShadows = quality != GraphicsQuality.LOW
                val castNeedleShadows = quality == GraphicsQuality.HIGH || quality == GraphicsQuality.ULTRA
                val meshes = ArrayList<PreparedProceduralMesh>(4)
                if (pineBark.indexCount > 0) {
                    meshes.add(PreparedProceduralMesh(pineBark.prepareMesh(), ProceduralMaterialKey.PINE_BARK, castShadows = castTrunkShadows, receiveShadows = true))
                }
                if (pineNeedles.indexCount > 0) {
                    meshes.add(PreparedProceduralMesh(pineNeedles.prepareMesh(), ProceduralMaterialKey.PINE_NEEDLES, castShadows = castNeedleShadows, receiveShadows = true))
                }
                if (firBark.indexCount > 0) {
                    meshes.add(PreparedProceduralMesh(firBark.prepareMesh(), ProceduralMaterialKey.FIR_BARK, castShadows = castTrunkShadows, receiveShadows = true))
                }
                if (firNeedles.indexCount > 0) {
                    meshes.add(PreparedProceduralMesh(firNeedles.prepareMesh(), ProceduralMaterialKey.FIR_NEEDLES, castShadows = castNeedleShadows, receiveShadows = true))
                }
                if (meshes.isNotEmpty()) {
                    out.add(PreparedForestSector(tier, centerX, centerZ, sectorHalfDiag, meshes))
                }
            }
        }
        return out
    }

    private fun computeGlbPlacementSpecs(
        quality: GraphicsQuality
    ): Triple<List<PreparedGlbSpec>, List<PreparedGlbSpec>, List<PreparedGlbSpec>> {
        val samples = CircuitMap.spline.samples

        // 1. Mountainsides
        val mountainCount = if (quality == GraphicsQuality.LOW) 8 else 14
        val mountains = ArrayList<InstancePlacement>(mountainCount)
        for (i in 0 until mountainCount) {
            val angle = (i.toFloat() / mountainCount.toFloat()) * (2f * PI.toFloat()) + 0.18f
            val r = 455f + hashFloat(i * 19, 31) * 145f
            val wx = cos(angle) * r
            val wz = sin(angle) * r
            val groundY = AlpineTerrain.sampleMountainHeight(wx, wz) - 6f
            val inwardYaw = atan2(-wx, -wz) + (hashFloat(i, 7) - 0.5f) * 0.45f
            val scale = 14f + hashFloat(i * 13, 5) * 9f
            mountains.add(InstancePlacement(Vec3(wx, groundY, wz), inwardYaw, scale))
        }

        // 2. Concrete road barriers along chicane apexes & hairpin runoffs
        val barrierStep = if (quality == GraphicsQuality.LOW) 44 else 22
        val barrierPlacements = mutableListOf<InstancePlacement>()
        for (i in samples.indices step barrierStep) {
            val s = samples[i]
            if (abs(s.curvature) > 0.0115f) {
                val outerSide = if (s.curvature > 0f) -1f else 1f
                val pos = s.position + s.right * (outerSide * (CircuitMap.BARRIER_HALF_WIDTH + 0.55f))
                val closest = CircuitMap.spline.closestPoint(pos.x, pos.z, i)
                val y = AlpineTerrain.sampleValleyHeight(pos.x, pos.z, closest) - 0.02f
                val yaw = atan2(s.tangent.x, s.tangent.z) + (PI.toFloat() * 0.5f)
                barrierPlacements.add(InstancePlacement(Vec3(pos.x, y, pos.z), yaw, scale = 1.45f))
            }
        }

        val coreSpecs = listOf(
            PreparedGlbSpec(
                assetPath = "models/mountainside.glb",
                placements = mountains,
                category = ExternalModelManager.CullCategory.PERMANENT_HORIZON,
                castShadows = false,
                receiveShadows = true
            ),
            PreparedGlbSpec(
                assetPath = "models/concrete_road_barrier.glb",
                placements = barrierPlacements,
                category = ExternalModelManager.CullCategory.MID_PROP,
                castShadows = false,
                receiveShadows = true
            )
        )

        // 3. Modular chainlink fences & street lamps
        val fencePlacements = mutableListOf<InstancePlacement>()
        for (i in samples.indices step 20) {
            val s = samples[i]
            if (abs(s.curvature) > 0.010f) {
                val outerSide = if (s.curvature > 0f) -1f else 1f
                val pos = s.position + s.right * (outerSide * (CircuitMap.BARRIER_HALF_WIDTH + 1.45f))
                val closest = CircuitMap.spline.closestPoint(pos.x, pos.z, i)
                val scale = 1.05f
                val y = AlpineTerrain.sampleValleyHeight(pos.x, pos.z, closest) + 0.92f * scale
                val yaw = atan2(s.tangent.x, s.tangent.z) + (PI.toFloat() * 0.5f)
                fencePlacements.add(InstancePlacement(Vec3(pos.x, y, pos.z), yaw, scale = scale))
            }
        }

        val lampPlacements = mutableListOf<InstancePlacement>()
        for (dist in 30..360 step 42) {
            val s = CircuitMap.spline.sampleAtDistance(dist.toFloat())
            val pos = s.position - s.right * (CircuitMap.BARRIER_HALF_WIDTH + 1.35f)
            val closest = CircuitMap.spline.closestPoint(pos.x, pos.z)
            val y = AlpineTerrain.sampleValleyHeight(pos.x, pos.z, closest) - 0.04f
            val yaw = atan2(s.right.x, s.right.z)
            lampPlacements.add(InstancePlacement(Vec3(pos.x, y, pos.z), yaw, scale = 1.35f))
        }

        // 4. Rocks, boulders, shrubs, ferns, grass, tree stumps
        val mossRocks = mutableListOf<InstancePlacement>()
        val boulders = mutableListOf<InstancePlacement>()
        val smallRocks = mutableListOf<InstancePlacement>()
        val shrubsA = mutableListOf<InstancePlacement>()
        val shrubsB = mutableListOf<InstancePlacement>()
        val ferns = mutableListOf<InstancePlacement>()
        val grasses = mutableListOf<InstancePlacement>()
        val stumps = mutableListOf<InstancePlacement>()

        for (i in samples.indices step 14) {
            val s = samples[i]
            val side = if ((i / 14) % 2 == 0) 1f else -1f
            val h1 = hashFloat(i, 17)
            val h2 = hashFloat(i, 43)
            val h3 = hashFloat(i, 79)

            val lateralDist = CircuitMap.BARRIER_HALF_WIDTH + 2.8f + h1 * 18.0f
            val pos = s.position + s.right * (side * lateralDist)
            val closest = CircuitMap.spline.closestPoint(pos.x, pos.z, i)
            if (closest.distanceToCenterline < CircuitMap.BARRIER_HALF_WIDTH + 2.0f) continue

            val groundY = AlpineTerrain.sampleValleyHeight(pos.x, pos.z, closest)
            val yaw = h2 * (2f * PI.toFloat())

            when {
                h3 < 0.16f -> {
                    val sc = 0.85f + h1 * 0.7f
                    shrubsA.add(InstancePlacement(Vec3(pos.x, groundY + 0.18f * sc, pos.z), yaw, sc))
                }
                h3 < 0.34f -> {
                    val sc = 2.4f + h1 * 1.4f
                    shrubsB.add(InstancePlacement(Vec3(pos.x, groundY - 0.04f, pos.z), yaw, sc))
                }
                h3 < 0.54f -> {
                    val sc = 1.15f + h1 * 0.8f
                    ferns.add(InstancePlacement(Vec3(pos.x, groundY - 0.03f, pos.z), yaw, sc))
                }
                h3 < 0.74f -> {
                    val sc = 1.6f + h1 * 1.1f
                    grasses.add(InstancePlacement(Vec3(pos.x, groundY - 0.03f, pos.z), yaw, sc))
                }
                h3 < 0.85f -> {
                    val sc = 0.9f + h1 * 1.2f
                    mossRocks.add(InstancePlacement(Vec3(pos.x, groundY + 0.40f * sc, pos.z), yaw, sc))
                }
                h3 < 0.93f -> {
                    val sc = 1.1f + h1 * 1.4f
                    boulders.add(InstancePlacement(Vec3(pos.x, groundY - 0.04f, pos.z), yaw, sc))
                }
                else -> {
                    val sc = 6.5f + h1 * 5.0f
                    smallRocks.add(InstancePlacement(Vec3(pos.x, groundY - 0.06f, pos.z), yaw, sc))
                }
            }
        }

        for (k in 0 until 36) {
            val h1 = hashFloat(k * 29, 103)
            val h2 = hashFloat(k * 53, 211)
            val wx = (h1 - 0.5f) * 860f
            val wz = (h2 - 0.5f) * 860f
            val closest = CircuitMap.spline.closestPoint(wx, wz)
            if (closest.distanceToCenterline < CircuitMap.BARRIER_HALF_WIDTH + 12f) continue
            val groundY = AlpineTerrain.sampleValleyHeight(wx, wz, closest)
            val yaw = h1 * (2f * PI.toFloat())
            if (k % 3 == 0) {
                stumps.add(InstancePlacement(Vec3(wx, groundY + 0.10f, wz), yaw, 1.3f + h2 * 0.8f))
            } else if (k % 2 == 0) {
                val sc = 1.8f + h2 * 1.8f
                boulders.add(InstancePlacement(Vec3(wx, groundY - 0.10f, wz), yaw, sc))
            } else {
                val sc = 1.5f + h1 * 1.5f
                mossRocks.add(InstancePlacement(Vec3(wx, groundY + 0.35f * sc, wz), yaw, sc))
            }
        }

        val midSpecs = listOf(
            PreparedGlbSpec("models/street_lamp_01.glb", lampPlacements, ExternalModelManager.CullCategory.MID_PROP, castShadows = true, receiveShadows = true),
            PreparedGlbSpec("models/modular_chainlink_fence.glb", fencePlacements, ExternalModelManager.CullCategory.MID_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/rock_moss_set_01.glb", mossRocks, ExternalModelManager.CullCategory.MID_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/boulder_01.glb", boulders, ExternalModelManager.CullCategory.MID_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/shrub_02.glb", shrubsA, ExternalModelManager.CullCategory.MID_PROP, castShadows = false, receiveShadows = true)
        ).filter { it.placements.isNotEmpty() }

        val detailSpecs = listOf(
            PreparedGlbSpec("models/rock_07.glb", smallRocks, ExternalModelManager.CullCategory.DETAIL_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/shrub_03.glb", shrubsB, ExternalModelManager.CullCategory.DETAIL_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/fern_02.glb", ferns, ExternalModelManager.CullCategory.DETAIL_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/grass_medium_02.glb", grasses, ExternalModelManager.CullCategory.DETAIL_PROP, castShadows = false, receiveShadows = true),
            PreparedGlbSpec("models/tree_stump_01.glb", stumps, ExternalModelManager.CullCategory.DETAIL_PROP, castShadows = false, receiveShadows = true)
        ).filter { it.placements.isNotEmpty() }

        return Triple(coreSpecs, midSpecs, detailSpecs)
    }

    private data class QuadColor(val r: Float, val g: Float, val b: Float, val a: Float)

    private fun hashFloat(x: Int, z: Int): Float {
        var n = x * 374761393 + z * 668265263
        n = (n xor (n shr 13)) * 1274126177
        return ((n xor (n shr 16)) and 0x7fffffff) / 2147483647f
    }
}
