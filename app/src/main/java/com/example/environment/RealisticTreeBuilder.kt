package com.example.environment

import com.example.rendering.MeshBuilder
import com.example.track.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Generates organic multi-limb Alpine Pine and European Fir trees mapped with
 * Poly Haven CC0 scanned bark PBR textures and alpha-masked photographic needle twig cards.
 * Eliminates all cartoonish cone/pyramid geometry.
 */
object RealisticTreeBuilder {

    enum class Species { PINE, FIR }
    enum class TreeDetailLevel { COMPACT, FULL }

    fun appendTree(
        barkMesh: MeshBuilder,
        foliageMesh: MeshBuilder,
        species: Species,
        base: Vec3,
        scale: Float,
        yaw: Float,
        leanAmount: Float,
        detailLevel: TreeDetailLevel = TreeDetailLevel.FULL
    ) {
        val height = when (species) {
            Species.PINE -> 12.2f * scale
            Species.FIR -> 10.8f * scale
        }
        val baseRadius = when (species) {
            Species.PINE -> 0.30f * scale
            Species.FIR -> 0.27f * scale
        }

        // 1. Curved organic tapered trunk
        val segs = if (detailLevel == TreeDetailLevel.COMPACT) 3 else 4
        val sides = if (detailLevel == TreeDetailLevel.COMPACT) 5 else 6
        val leanDirX = cos(yaw + 1.1f) * leanAmount
        val leanDirZ = sin(yaw + 1.1f) * leanAmount

        val ringCenters = Array(segs + 1) { s ->
            val t = s.toFloat() / segs.toFloat()
            Vec3(
                base.x + leanDirX * t * t * 0.9f * scale,
                base.y + height * t,
                base.z + leanDirZ * t * t * 0.9f * scale
            )
        }

        val ringVerts = Array(segs + 1) { s ->
            val t = s.toFloat() / segs.toFloat()
            val rad = baseRadius * (1f - t * 0.86f)
            val aoShade = 0.58f + t * 0.40f
            IntArray(sides) { i ->
                val a = yaw + (i.toFloat() / sides.toFloat()) * (2f * PI.toFloat())
                val ca = cos(a)
                val sa = sin(a)
                val pos = ringCenters[s] + Vec3(ca * rad, 0f, sa * rad)
                val normal = Vec3(ca, 0.1f, sa).normalized()
                val tang = Vec3(-sa, 0f, ca)
                barkMesh.addVertex(
                    pos = pos,
                    normal = normal,
                    tangent = tang,
                    u = (i.toFloat() / sides.toFloat()) * 2f,
                    v = t * 5f,
                    r = aoShade,
                    g = aoShade,
                    b = aoShade
                )
            }
        }

        for (s in 0 until segs) {
            for (i in 0 until sides) {
                val next = (i + 1) % sides
                barkMesh.addQuad(
                    ringVerts[s][i],
                    ringVerts[s][next],
                    ringVerts[s + 1][next],
                    ringVerts[s + 1][i]
                )
            }
        }

        // 2. Angled woody limbs + crossed-bough photographic needle twig clusters
        val tiers = when {
            detailLevel == TreeDetailLevel.COMPACT -> 5
            species == Species.PINE -> 7
            else -> 8
        }
        val startFrac = if (species == Species.PINE) 0.36f else 0.18f

        for (tier in 0 until tiers) {
            val tierFrac = tier.toFloat() / (tiers - 1).toFloat()
            val hFrac = startFrac + tierFrac * (0.96f - startFrac)
            val spinePos = Vec3(
                base.x + leanDirX * hFrac * hFrac * 0.9f * scale,
                base.y + height * hFrac,
                base.z + leanDirZ * hFrac * hFrac * 0.9f * scale
            )

            // Taper canopy envelope naturally (broader lower/mid, tapering toward crown)
            val canopyRadius = when (species) {
                Species.PINE -> (1f - tierFrac * 0.68f) * 3.1f * scale
                Species.FIR -> (1f - tierFrac * 0.82f) * 2.85f * scale
            }
            val boughsInTier = when {
                detailLevel == TreeDetailLevel.COMPACT && tier == tiers - 1 -> 2
                detailLevel == TreeDetailLevel.COMPACT -> 3
                tier == tiers - 1 -> 3
                tierFrac > 0.65f -> 4
                else -> 5
            }

            for (b in 0 until boughsInTier) {
                val bAngle = yaw + tier * 0.92f + (b.toFloat() / boughsInTier.toFloat()) * (2f * PI.toFloat())
                val dirX = cos(bAngle)
                val dirZ = sin(bAngle)
                val outward = Vec3(dirX, 0f, dirZ)
                val sideAxis = Vec3(-dirZ, 0f, dirX)

                // Droop slightly lower down, angle upward near crown
                val pitch = -0.22f + tierFrac * 0.55f
                val boughDir = (outward + Vec3(0f, pitch, 0f)).normalized()
                val boughLen = canopyRadius * (0.85f + 0.25f * ((b + tier) % 2))
                val boughWidth = boughLen * 0.68f

                // Small woody limb for lower/mid branches
                if (detailLevel == TreeDetailLevel.FULL && tier < tiers - 2 && b % 2 == 0) {
                    val limbEnd = spinePos + boughDir * (boughLen * 0.55f)
                    appendThinBranch(barkMesh, spinePos, limbEnd, baseRadius * 0.22f, sideAxis)
                }

                // Crossed 3D bough card (2 intersecting angled planes so silhouette looks full from every angle)
                val rootPos = spinePos + outward * (baseRadius * 0.35f)
                val midPos = rootPos + boughDir * (boughLen * 0.52f) + Vec3(0f, 0.14f * scale, 0f)
                val tipPos = rootPos + boughDir * boughLen - Vec3(0f, 0.18f * scale, 0f)

                // Inner bough slightly shaded (ambient occlusion), outer tips sunlit
                val innerShade = 0.66f + tierFrac * 0.16f
                val tipShade = 0.92f + tierFrac * 0.08f

                // Horizontal-ish foliage frond
                val nUp = sideAxis.cross(boughDir).normalized()
                appendBentBoughQuad(
                    mesh = foliageMesh,
                    root = rootPos,
                    mid = midPos,
                    tip = tipPos,
                    halfWidth = boughWidth,
                    lateralAxis = sideAxis,
                    normal = nUp,
                    innerShade = innerShade,
                    tipShade = tipShade
                )

                // Tilted vertical/diagonal crossing frond for 3D volumetric density (every other bough on COMPACT)
                if (detailLevel == TreeDetailLevel.FULL || (b + tier) % 2 == 0) {
                    val diagAxis = (sideAxis * 0.55f + nUp * 0.83f).normalized()
                    val diagNormal = diagAxis.cross(boughDir).normalized()
                    appendBentBoughQuad(
                        mesh = foliageMesh,
                        root = rootPos,
                        mid = midPos,
                        tip = tipPos,
                        halfWidth = boughWidth * 0.72f,
                        lateralAxis = diagAxis,
                        normal = diagNormal,
                        innerShade = innerShade * 0.92f,
                        tipShade = tipShade * 0.96f
                    )
                }
            }
        }

        // Crown leader spire
        val crownBase = ringCenters[segs] - Vec3(0f, 0.8f * scale, 0f)
        val crownTip = ringCenters[segs] + Vec3(0f, 1.5f * scale, 0f)
        for (c in 0 until 2) {
            val a = yaw + c * (PI.toFloat() * 0.5f)
            val lat = Vec3(cos(a), 0f, sin(a))
            val norm = Vec3(-sin(a), 0f, cos(a))
            appendBentBoughQuad(
                mesh = foliageMesh,
                root = crownBase,
                mid = crownBase.lerp(crownTip, 0.5f),
                tip = crownTip,
                halfWidth = 0.78f * scale,
                lateralAxis = lat,
                normal = norm,
                innerShade = 0.84f,
                tipShade = 1.0f
            )
        }
    }

    private fun appendThinBranch(
        mesh: MeshBuilder,
        start: Vec3,
        end: Vec3,
        radius: Float,
        side: Vec3
    ) {
        val dir = (end - start).normalized()
        val up = side.cross(dir).normalized()
        val i0 = mesh.addVertex(start - side * radius, up, dir, 0f, 0f, 0.65f, 0.65f, 0.65f)
        val i1 = mesh.addVertex(start + side * radius, up, dir, 1f, 0f, 0.65f, 0.65f, 0.65f)
        val i2 = mesh.addVertex(end + side * (radius * 0.3f), up, dir, 1f, 2f, 0.80f, 0.80f, 0.80f)
        val i3 = mesh.addVertex(end - side * (radius * 0.3f), up, dir, 0f, 2f, 0.80f, 0.80f, 0.80f)
        mesh.addQuad(i0, i1, i2, i3)
    }

    private fun appendBentBoughQuad(
        mesh: MeshBuilder,
        root: Vec3,
        mid: Vec3,
        tip: Vec3,
        halfWidth: Float,
        lateralAxis: Vec3,
        normal: Vec3,
        innerShade: Float,
        tipShade: Float
    ) {
        val tang = lateralAxis.normalized()
        val midShade = (innerShade + tipShade) * 0.5f
        val rL = mesh.addVertex(root - tang * (halfWidth * 0.55f), normal, tang, 0.15f, 1.0f, innerShade, innerShade, innerShade)
        val rR = mesh.addVertex(root + tang * (halfWidth * 0.55f), normal, tang, 0.85f, 1.0f, innerShade, innerShade, innerShade)
        val mL = mesh.addVertex(mid - tang * halfWidth, normal, tang, 0.0f, 0.5f, midShade, midShade, midShade)
        val mR = mesh.addVertex(mid + tang * halfWidth, normal, tang, 1.0f, 0.5f, midShade, midShade, midShade)
        val tL = mesh.addVertex(tip - tang * (halfWidth * 0.35f), normal, tang, 0.25f, 0.0f, tipShade, tipShade, tipShade)
        val tR = mesh.addVertex(tip + tang * (halfWidth * 0.35f), normal, tang, 0.75f, 0.0f, tipShade, tipShade, tipShade)

        mesh.addQuad(rL, rR, mR, mL)
        mesh.addQuad(mL, mR, tR, tL)
    }
}
