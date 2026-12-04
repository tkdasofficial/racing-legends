package com.example.environment

import com.example.map.CircuitMap
import com.example.rendering.MeshBuilder
import com.example.terrain.AlpineTerrain
import com.example.track.TrackSample
import com.example.track.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Code-first procedural 3D racing infrastructure builder.
 *
 * Generates realistic multi-part motorsport geometry with proper normals, UV mapping,
 * ambient occlusion vertex shading, and chunked spatial batching so draw-call overhead
 * stays low even on budget GPUs while preserving essential circuit infrastructure on LOW:
 * - Stacked red/white & vulcanized rubber tire barriers with profiled sidewalls & tread bands
 * - Steel FIA catch-fencing stanchions with cantilevered catch-arms & tension cables
 * - Elevated marshal observation posts with safety railings & weather canopies
 * - Trackside storm drainage concrete aprons & grates along straights/braking zones
 * - Trackside fictional motorsport sponsor hoardings & corner marker boards
 */
object ProceduralCircuitAssets {

    /**
     * Generates all procedural circuit infrastructure grouped into PreparedProceduralMesh entries
     * ready for chunked GPU upload. Note: essential barriers, tire walls, and signs are included
     * across ALL quality tiers so LOW never looks empty.
     */
    fun buildCircuitInfrastructure(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val out = ArrayList<EnvironmentBuilder.PreparedProceduralMesh>(20)
        out.addAll(prepareTireBarriers())
        out.addAll(prepareCatchFencing())
        out.addAll(prepareMarshalPosts())
        out.addAll(prepareDrainageGrates())
        out.addAll(prepareSponsorHoardings())
        return out
    }

    /**
     * Builds stacked rubber tire walls along outer curve runoffs and the hairpin barrier.
     * Each tire uses a profiled 10-segment octagonal torus with recessed rim inner ring
     * and alternating FIA red / white / dark rubber finish.
     */
    private fun prepareTireBarriers(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val samples = CircuitMap.spline.samples
        val chunkCount = 6
        val perChunk = samples.size / chunkCount
        val out = ArrayList<EnvironmentBuilder.PreparedProceduralMesh>(chunkCount)

        for (c in 0 until chunkCount) {
            val start = c * perChunk
            val end = if (c == chunkCount - 1) samples.size else (c + 1) * perChunk
            val tireMesh = MeshBuilder(1600)

            var idx = start
            while (idx < end) {
                val s = samples[idx]
                if (abs(s.curvature) > 0.0085f) {
                    val outerSide = if (s.curvature > 0f) -1f else 1f
                    // Place 4 adjacent stacked tire columns along the outside barrier
                    for (stack in 0 until 3) {
                        val alongIdx = (idx + stack * 1) % samples.size
                        val ts = samples[alongIdx]
                        val base = ts.position + ts.right * (outerSide * (CircuitMap.BARRIER_HALF_WIDTH - 0.65f))
                        val isRed = ((idx / 9 + stack) % 2 == 0)
                        val (rCol, gCol, bCol) = if (isRed) {
                            Triple(0.76f, 0.14f, 0.13f)
                        } else {
                            Triple(0.84f, 0.85f, 0.87f)
                        }
                        // Bottom rubber tire + top painted tire
                        appendTireTorus(
                            mesh = tireMesh,
                            center = base + Vec3(0f, 0.21f, 0f),
                            outerRadius = 0.38f,
                            innerRadius = 0.19f,
                            halfHeight = 0.20f,
                            r = 0.11f, g = 0.11f, b = 0.12f
                        )
                        appendTireTorus(
                            mesh = tireMesh,
                            center = base + Vec3(0f, 0.61f, 0f),
                            outerRadius = 0.37f,
                            innerRadius = 0.19f,
                            halfHeight = 0.19f,
                            r = rCol, g = gCol, b = bCol
                        )
                        if (abs(ts.curvature) > 0.015f) {
                            // Triple stack on high-speed outer apex / hairpin
                            appendTireTorus(
                                mesh = tireMesh,
                                center = base + Vec3(0f, 0.99f, 0f),
                                outerRadius = 0.36f,
                                innerRadius = 0.19f,
                                halfHeight = 0.18f,
                                r = 0.12f, g = 0.12f, b = 0.13f
                            )
                        }
                    }
                    idx += 10
                } else {
                    idx += 4
                }
            }

            if (tireMesh.indexCount > 0) {
                out.add(
                    EnvironmentBuilder.PreparedProceduralMesh(
                        mesh = tireMesh.prepareMesh(),
                        materialKey = EnvironmentBuilder.ProceduralMaterialKey.FOLIAGE_UNTEXTURED,
                        castShadows = false,
                        receiveShadows = true
                    )
                )
            }
        }
        return out
    }

    /**
     * Builds galvanized steel FIA safety catch-fencing stanchions, angled top arms,
     * and horizontal tension cables outside major straights and outer fast sweepers.
     */
    private fun prepareCatchFencing(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val samples = CircuitMap.spline.samples
        val mesh = MeshBuilder(2800)

        for (i in samples.indices step 14) {
            val s = samples[i]
            val outerCurv = abs(s.curvature) > 0.009f
            val onMainStraight = s.distance in 20f..360f
            if (!outerCurv && !onMainStraight) continue

            val side = when {
                outerCurv && s.curvature > 0f -> -1f
                outerCurv -> 1f
                else -> -1f
            }
            val nextS = samples[(i + 14) % samples.size]
            val p0 = s.position + s.right * (side * (CircuitMap.BARRIER_HALF_WIDTH + 0.55f))
            val p1 = nextS.position + nextS.right * (side * (CircuitMap.BARRIER_HALF_WIDTH + 0.55f))
            val segDir = (p1 - p0).normalized()
            val inward = (-s.right * side).normalized()

            // Vertical steel H-post (0.85m..3.3m)
            mesh.addBox(
                center = p0 + Vec3(0f, 1.85f, 0f),
                halfExtents = Vec3(0.055f, 1.45f, 0.055f),
                forward = segDir,
                r = 0.50f, g = 0.54f, b = 0.58f
            )
            // Cantilevered inward catch-arm at top
            val armForward = (inward + Vec3(0f, 0.45f, 0f)).normalized()
            mesh.addBox(
                center = p0 + Vec3(0f, 3.38f, 0f) + inward * 0.28f,
                halfExtents = Vec3(0.045f, 0.045f, 0.34f),
                forward = armForward,
                r = 0.54f, g = 0.58f, b = 0.62f
            )

            // 3 horizontal steel tension cables spanning to next stanchion
            if (i + 14 < samples.size) {
                for (hCable in floatArrayOf(1.45f, 2.25f, 3.05f)) {
                    val c0 = p0 + Vec3(0f, hCable, 0f) + inward * 0.05f
                    val c1 = p1 + Vec3(0f, hCable, 0f) + inward * 0.05f
                    val mid = c0.lerp(c1, 0.5f)
                    val len = c0.distanceTo(c1)
                    if (len in 1f..22f) {
                        mesh.addBox(
                            center = mid,
                            halfExtents = Vec3(0.018f, 0.018f, len * 0.5f),
                            forward = (c1 - c0).normalized(),
                            r = 0.62f, g = 0.66f, b = 0.70f
                        )
                    }
                }
            }
        }

        return if (mesh.indexCount > 0) {
            listOf(
                EnvironmentBuilder.PreparedProceduralMesh(
                    mesh = mesh.prepareMesh(),
                    materialKey = EnvironmentBuilder.ProceduralMaterialKey.METAL,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        } else {
            emptyList()
        }
    }

    /**
     * Generates 6 elevated trackside marshal observation stands with safety handrails,
     * stepped concrete plinths, steel support pillars, and painted safety canopies.
     */
    private fun prepareMarshalPosts(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val metalMesh = MeshBuilder(900)
        val trimMesh = MeshBuilder(900)
        val totalLen = CircuitMap.spline.totalLength
        val postDistances = floatArrayOf(
            CircuitMap.START_LINE_DISTANCE + 45f,
            totalLen * 0.24f,
            totalLen * 0.42f,
            totalLen * 0.61f,
            totalLen * 0.78f,
            totalLen * 0.92f
        )

        for ((idx, dist) in postDistances.withIndex()) {
            val s = CircuitMap.spline.sampleAtDistance(dist)
            val side = if (s.curvature > 0.002f) -1f else 1f
            val base = s.position + s.right * (side * (CircuitMap.BARRIER_HALF_WIDTH + 1.85f))
            val closest = CircuitMap.spline.closestPoint(base.x, base.z)
            val groundY = AlpineTerrain.sampleValleyHeight(base.x, base.z, closest)
            val origin = Vec3(base.x, groundY, base.z)
            val fwd = s.tangent

            // Concrete plinth base
            trimMesh.addBox(
                center = origin + Vec3(0f, 0.35f, 0f),
                halfExtents = Vec3(1.15f, 0.40f, 1.35f),
                forward = fwd,
                r = 0.56f, g = 0.57f, b = 0.58f
            )
            // Deck floor + orange safety kickboard
            trimMesh.addBox(
                center = origin + Vec3(0f, 0.86f, 0f),
                halfExtents = Vec3(1.10f, 0.10f, 1.30f),
                forward = fwd,
                r = 0.90f, g = 0.42f, b = 0.12f
            )
            // Four steel roof support pillars
            for (lx in floatArrayOf(-0.95f, 0.95f)) {
                for (lz in floatArrayOf(-1.15f, 1.15f)) {
                    val pillarPos = origin + s.right * lx + fwd * lz + Vec3(0f, 2.05f, 0f)
                    metalMesh.addBox(
                        center = pillarPos,
                        halfExtents = Vec3(0.06f, 1.15f, 0.06f),
                        forward = fwd,
                        r = 0.38f, g = 0.41f, b = 0.46f
                    )
                }
            }
            // Waist-high safety guardrail around stand
            metalMesh.addBox(
                center = origin + Vec3(0f, 1.70f, 0f) - s.right * (side * 0.98f),
                halfExtents = Vec3(0.05f, 0.05f, 1.18f),
                forward = fwd,
                r = 0.85f, g = 0.88f, b = 0.90f
            )
            // Pitched alpine sun/weather canopy
            val roofColor = if (idx % 2 == 0) Triple(0.14f, 0.42f, 0.72f) else Triple(0.75f, 0.18f, 0.16f)
            trimMesh.addBox(
                center = origin + Vec3(0f, 3.22f, 0f),
                halfExtents = Vec3(1.28f, 0.08f, 1.48f),
                forward = fwd,
                r = roofColor.first, g = roofColor.second, b = roofColor.third
            )
        }

        val out = ArrayList<EnvironmentBuilder.PreparedProceduralMesh>(2)
        if (metalMesh.indexCount > 0) {
            out.add(
                EnvironmentBuilder.PreparedProceduralMesh(
                    metalMesh.prepareMesh(),
                    EnvironmentBuilder.ProceduralMaterialKey.METAL,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        }
        if (trimMesh.indexCount > 0) {
            out.add(
                EnvironmentBuilder.PreparedProceduralMesh(
                    trimMesh.prepareMesh(),
                    EnvironmentBuilder.ProceduralMaterialKey.FOLIAGE_UNTEXTURED,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        }
        return out
    }

    /**
     * Generates recessed concrete storm drainage channels & cast-iron grates along straights
     * and corner braking zones just outside the curb line.
     */
    private fun prepareDrainageGrates(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val samples = CircuitMap.spline.samples
        val drainMesh = MeshBuilder(640)

        for (i in samples.indices step 22) {
            val s = samples[i]
            val side = if (s.curvature >= 0f) 1f else -1f
            val drainPos = s.position + s.right * (side * (CircuitMap.CURB_OUTER_HALF_WIDTH + 0.52f)) + s.normal * 0.01f
            // Concrete apron surround
            drainMesh.addBox(
                center = drainPos,
                halfExtents = Vec3(0.40f, 0.04f, 0.75f),
                forward = s.tangent,
                up = s.normal,
                r = 0.44f, g = 0.46f, b = 0.48f
            )
            // Slotted dark cast-iron grate bars
            drainMesh.addBox(
                center = drainPos + s.normal * 0.025f,
                halfExtents = Vec3(0.26f, 0.025f, 0.56f),
                forward = s.tangent,
                up = s.normal,
                r = 0.16f, g = 0.18f, b = 0.21f
            )
        }

        return if (drainMesh.indexCount > 0) {
            listOf(
                EnvironmentBuilder.PreparedProceduralMesh(
                    drainMesh.prepareMesh(),
                    EnvironmentBuilder.ProceduralMaterialKey.METAL,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        } else {
            emptyList()
        }
    }

    /**
     * Generates original fictional motorsport sponsor hoarding boards ("APEX GT", "KRONOS", "VELOCE")
     * along key straights and sweeping curves using the procedural signage texture atlas.
     */
    private fun prepareSponsorHoardings(): List<EnvironmentBuilder.PreparedProceduralMesh> {
        val frameMesh = MeshBuilder(420)
        val boardMesh = MeshBuilder(420)
        val samples = CircuitMap.spline.samples

        // Place 14 sponsor hoardings at strategic trackside straights and corner exits
        val step = samples.size / 14
        for (hIdx in 0 until 14) {
            val sIdx = (hIdx * step + 18) % samples.size
            val s = samples[sIdx]
            val side = if (hIdx % 2 == 0) 1f else -1f
            val base = s.position + s.right * (side * (CircuitMap.BARRIER_HALF_WIDTH + 0.85f))
            val halfW = 2.9f
            val halfH = 0.68f
            val boardCenter = base + Vec3(0f, 1.05f, 0f)

            // Steel A-frame rear legs
            for (endOff in floatArrayOf(-2.2f, 2.2f)) {
                frameMesh.addBox(
                    center = base + s.tangent * endOff + s.right * (side * 0.22f) + Vec3(0f, 0.82f, 0f),
                    halfExtents = Vec3(0.06f, 0.82f, 0.06f),
                    forward = s.tangent,
                    r = 0.28f, g = 0.31f, b = 0.36f
                )
            }

            // Pick one of the 3 sponsor UV slots on the 1024x512 atlas bottom/middle bands
            // UV layout in ProceduralTextures.prepareSignAtlasData():
            // Top-Left (0..0.33, 0..0.5): 150
            // Top-Mid  (0.33..0.66, 0..0.5): 100
            // Top-Right(0.66..1.0, 0..0.5): 50
            // Bot-Left (0..0.25, 0.5..1.0): Chevron
            // Bot-Mid1 (0.25..0.50, 0.5..1.0): RACING LEGENDS banner
            // Bot-Mid2 (0.50..0.75, 0.5..1.0): APEX MOTORSPORT
            // Bot-Right(0.75..1.0, 0.5..1.0): VELOCE / KRONOS GP
            val (u0, u1) = when (hIdx % 3) {
                0 -> 0.505f to 0.745f
                1 -> 0.755f to 0.995f
                else -> 0.255f to 0.495f
            }
            val inwardNormal = -s.right * side
            val tangentAlong = if (side > 0f) s.tangent else -s.tangent

            val v0 = boardMesh.addVertex(
                boardCenter - tangentAlong * halfW - Vec3(0f, halfH, 0f),
                inwardNormal, tangentAlong, u0, 1.0f
            )
            val v1 = boardMesh.addVertex(
                boardCenter + tangentAlong * halfW - Vec3(0f, halfH, 0f),
                inwardNormal, tangentAlong, u1, 1.0f
            )
            val v2 = boardMesh.addVertex(
                boardCenter + tangentAlong * halfW + Vec3(0f, halfH, 0f),
                inwardNormal, tangentAlong, u1, 0.52f
            )
            val v3 = boardMesh.addVertex(
                boardCenter - tangentAlong * halfW + Vec3(0f, halfH, 0f),
                inwardNormal, tangentAlong, u0, 0.52f
            )
            boardMesh.addQuad(v0, v1, v2, v3)
        }

        val out = ArrayList<EnvironmentBuilder.PreparedProceduralMesh>(2)
        if (frameMesh.indexCount > 0) {
            out.add(
                EnvironmentBuilder.PreparedProceduralMesh(
                    frameMesh.prepareMesh(),
                    EnvironmentBuilder.ProceduralMaterialKey.METAL,
                    castShadows = false,
                    receiveShadows = true
                )
            )
        }
        if (boardMesh.indexCount > 0) {
            out.add(
                EnvironmentBuilder.PreparedProceduralMesh(
                    boardMesh.prepareMesh(),
                    EnvironmentBuilder.ProceduralMaterialKey.SIGN,
                    castShadows = false,
                    receiveShadows = false
                )
            )
        }
        return out
    }

    /**
     * Generates a closed octagonal/profiled rubber tire mesh centered at [center] standing upright
     * horizontally (flat stackable racing tire barrier ring).
     */
    private fun appendTireTorus(
        mesh: MeshBuilder,
        center: Vec3,
        outerRadius: Float,
        innerRadius: Float,
        halfHeight: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        val segs = 10
        // 4 profile rings per tire stackable block: top-inner, top-outer, bot-outer, bot-inner
        val profileR = floatArrayOf(innerRadius, outerRadius * 0.94f, outerRadius, outerRadius, outerRadius * 0.94f, innerRadius)
        val profileY = floatArrayOf(halfHeight, halfHeight, halfHeight * 0.55f, -halfHeight * 0.55f, -halfHeight, -halfHeight)
        val shade = floatArrayOf(0.86f, 1.0f, 0.94f, 0.80f, 0.65f, 0.58f)

        val ringVerts = Array(profileR.size) { p ->
            IntArray(segs) { s ->
                val ang = (s.toFloat() / segs.toFloat()) * (2f * PI.toFloat())
                val ca = cos(ang)
                val sa = sin(ang)
                val pos = Vec3(
                    center.x + ca * profileR[p],
                    center.y + profileY[p],
                    center.z + sa * profileR[p]
                )
                val norm = when (p) {
                    0, 1 -> Vec3(ca * 0.25f, 0.97f, sa * 0.25f).normalized()
                    4, 5 -> Vec3(ca * 0.25f, -0.97f, sa * 0.25f).normalized()
                    else -> Vec3(ca, 0f, sa)
                }
                val tang = Vec3(-sa, 0f, ca)
                val sh = shade[p]
                mesh.addVertex(
                    pos = pos,
                    normal = norm,
                    tangent = tang,
                    u = s.toFloat() / segs.toFloat(),
                    v = p.toFloat() / (profileR.size - 1).toFloat(),
                    r = r * sh,
                    g = g * sh,
                    b = b * sh
                )
            }
        }

        for (p in 0 until profileR.size - 1) {
            for (s in 0 until segs) {
                val next = (s + 1) % segs
                mesh.addQuad(
                    ringVerts[p][s],
                    ringVerts[p][next],
                    ringVerts[p + 1][next],
                    ringVerts[p + 1][s]
                )
            }
        }
    }
}
