package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.environment.AssetCacheManager
import com.example.environment.AssetCredits
import com.example.environment.AssetDependencyManifest
import com.example.environment.EnvironmentBuilder
import com.example.map.CircuitMap
import com.example.rendering.PbrMaterials
import com.example.terrain.AlpineTerrain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AssetCachingAndLazyLoadingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `manifest and credits verify all 34 bundled assets remain intact with exact byte totals`() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        val digests = AssetDependencyManifest.verifyAllAndDigest(assets)

        assertEquals("Expected all 34 bundled assets in manifest", 34, digests.size)

        val creditedFiles = AssetCredits.entries.flatMap { it.bundledFiles }.toSet()
        for (digest in digests) {
            assertTrue("Missing asset ${digest.assetPath} from AssetCredits", creditedFiles.contains(digest.assetPath))
            assertEquals("Expected 64-char SHA-256 hex digest", 64, digest.sha256.length)
            assertTrue("Expected non-zero bytes for ${digest.assetPath}", digest.byteSize > 0L)
        }

        val detailTier = digests.filter { it.tier == AssetDependencyManifest.LoadTier.DETAIL_QUALITY_GLB }
        val midTier = digests.filter { it.tier == AssetDependencyManifest.LoadTier.MID_QUALITY_GLB }
        val coreEnvTier = digests.filter { it.tier == AssetDependencyManifest.LoadTier.CORE_ENVIRONMENT_GLB }
        val heroTier = digests.filter { it.tier == AssetDependencyManifest.LoadTier.CORE_VEHICLE }

        assertEquals(5, detailTier.size)
        assertEquals(2_685_336L, detailTier.sumOf { it.byteSize })
        assertEquals(5, midTier.size)
        assertEquals(9_922_108L, midTier.sumOf { it.byteSize })
        assertEquals(2, coreEnvTier.size)
        assertEquals(6_104_520L, coreEnvTier.sumOf { it.byteSize })
        assertEquals(1, heroTier.size)
        assertEquals(21_259_004L, heroTier.sumOf { it.byteSize })

        assertEquals(42_646_654L, digests.sumOf { it.byteSize })
    }

    @Test
    fun `valley grid cache reuses persisted binary across restarts and invalidates when track hash changes`() {
        val cacheRoot = tempFolder.newFolder("valley_cache")
        val firstSessionCache = AssetCacheManager(cacheRoot)

        val t0 = System.nanoTime()
        val coldGrid = EnvironmentBuilder.precomputeValleyGrid(firstSessionCache)
        val coldMs = (System.nanoTime() - t0) / 1_000_000.0

        val coldStats = firstSessionCache.snapshotStats()
        assertFalse("Cold run must be a cache miss", coldStats.valleyGridCacheHit)
        assertEquals(1, coldStats.valleyGridCacheWrites)

        val worldDir = File(cacheRoot, "racing_asset_cache/world")
        val cacheFilesAfterCold = worldDir.listFiles()?.toList().orEmpty()
        assertEquals(1, cacheFilesAfterCold.size)
        val initialCacheFileName = cacheFilesAfterCold.first().name

        // Second session with a fresh AssetCacheManager instance (simulates process restart)
        val secondSessionCache = AssetCacheManager(cacheRoot)
        val t1 = System.nanoTime()
        val warmGrid = EnvironmentBuilder.precomputeValleyGrid(secondSessionCache)
        val warmMs = (System.nanoTime() - t1) / 1_000_000.0

        val warmStats = secondSessionCache.snapshotStats()
        assertTrue("Warm run must hit valley grid cache", warmStats.valleyGridCacheHit)
        assertEquals(0, warmStats.valleyGridCacheWrites)
        assertArrayEquals(coldGrid.heightGrid, warmGrid.heightGrid, 0f)
        assertArrayEquals(coldGrid.distRoadGrid, warmGrid.distRoadGrid, 0f)
        assertTrue("Expected measurable valley cache metrics coldMs=$coldMs warmMs=$warmMs", coldMs >= 0.0 && warmMs >= 0.0)

        // Modified track/terrain signature must invalidate old cache file & recompute cleanly
        val expectedSide = AlpineTerrain.VALLEY_GRID_DIVISIONS + 1
        var recomputeCount = 0
        val modifiedSpec = "${CircuitMap.geometrySignature()}|${AlpineTerrain.terrainSignature()}|modified=true"
        val updatedGrid = secondSessionCache.loadOrComputeValleyGrid(modifiedSpec, expectedSide) {
            recomputeCount++
            coldGrid
        }
        assertEquals(1, recomputeCount)
        assertArrayEquals(coldGrid.heightGrid, updatedGrid.heightGrid, 0f)

        val cacheFilesAfterInvalidation = worldDir.listFiles()?.map { it.name }.orEmpty()
        assertEquals("Old stale valley cache file should be replaced", 1, cacheFilesAfterInvalidation.size)
        assertFalse(cacheFilesAfterInvalidation.contains(initialCacheFileName))
    }

    @Test
    fun `shader payload cache reuses compiled binaries when unchanged and invalidates only modified shaders`() {
        val cacheRoot = tempFolder.newFolder("shader_cache")
        val shaderNames = listOf(
            "PhotorealAsphaltPBR",
            "AlpineMultiBiomeTerrainPBR",
            "AlpineBarkPBR",
            "AlpineNeedleFoliageMaskedPBR",
            "SimpleVertexLitPBR",
            "MotorsportMetalPBR",
            "CircuitSignPBR",
            "StartLightEmissive"
        )

        val coldCache = AssetCacheManager(cacheRoot)
        var compileCalls = 0
        for (name in shaderNames) {
            val (payload, hit) = PbrMaterials.resolveOrCompileShaderPayload(
                materialName = name,
                specSignature = "filamat-v1|$name|glsl-v1",
                cacheManager = coldCache
            ) {
                compileCalls++
                "FILAMAT_$name".toByteArray()
            }
            assertFalse("Cold launch should compile $name", hit)
            assertTrue(payload.isNotEmpty())
        }
        assertEquals(8, compileCalls)

        // Warm restart: zero shader compilations
        val warmCache = AssetCacheManager(cacheRoot)
        compileCalls = 0
        for (name in shaderNames) {
            val (payload, hit) = PbrMaterials.resolveOrCompileShaderPayload(
                materialName = name,
                specSignature = "filamat-v1|$name|glsl-v1",
                cacheManager = warmCache
            ) {
                compileCalls++
                error("Should not recompile cached shader $name")
            }
            assertTrue("Warm launch must reuse cached shader $name", hit)
            assertEquals("FILAMAT_$name", String(payload))
        }
        assertEquals(0, compileCalls)
        assertEquals(8, warmCache.snapshotStats().shaderCacheHits)

        // Change GLSL spec on 1 material -> only that 1 material recompiles & deletes stale .filamat
        val shaderDir = File(cacheRoot, "racing_asset_cache/shaders")
        val oldRoadFile = shaderDir.listFiles()!!.first { it.name.startsWith("PhotorealAsphaltPBR_") }.name

        val updateCache = AssetCacheManager(cacheRoot)
        compileCalls = 0
        for (name in shaderNames) {
            val sig = if (name == "PhotorealAsphaltPBR") "filamat-v1|$name|glsl-v2" else "filamat-v1|$name|glsl-v1"
            val (payload, hit) = PbrMaterials.resolveOrCompileShaderPayload(
                materialName = name,
                specSignature = sig,
                cacheManager = updateCache
            ) {
                compileCalls++
                "FILAMAT_${name}_v2".toByteArray()
            }
            if (name == "PhotorealAsphaltPBR") {
                assertFalse("Modified shader must invalidate cache", hit)
                assertEquals("FILAMAT_PhotorealAsphaltPBR_v2", String(payload))
            } else {
                assertTrue("Unmodified shader $name must still hit cache", hit)
            }
        }
        assertEquals(1, compileCalls)
        val roadFiles = shaderDir.listFiles()!!.filter { it.name.startsWith("PhotorealAsphaltPBR_") }
        assertEquals("Old stale .filamat entry must be removed", 1, roadFiles.size)
        assertFalse(roadFiles.first().name == oldRoadFile)
    }

    @Test
    fun `external url cache reuses verified bytes on matching hash or 304 and invalidates on remote update`() {
        val cacheRoot = tempFolder.newFolder("external_cache")
        val v1Bytes = "GLB_MOCK_PAYLOAD_V1".toByteArray()
        val v1Hash = AssetCacheManager.sha256Hex(v1Bytes)
        val v2Bytes = "GLB_MOCK_PAYLOAD_V2_UPDATED".toByteArray()
        val v2Hash = AssetCacheManager.sha256Hex(v2Bytes)

        var serverVersion = 1
        var httpRequests = 0
        val fakeFetcher = object : AssetCacheManager.ExternalHttpFetcher {
            override fun fetch(
                url: String,
                ifNoneMatch: String?,
                ifModifiedSince: String?
            ): AssetCacheManager.ExternalHttpFetcher.FetchResult {
                httpRequests++
                return if (serverVersion == 1) {
                    if (ifNoneMatch == "\"etag-v1\"") {
                        AssetCacheManager.ExternalHttpFetcher.FetchResult(
                            statusCode = HttpURLConnection.HTTP_NOT_MODIFIED,
                            bytes = null,
                            eTag = "\"etag-v1\""
                        )
                    } else {
                        AssetCacheManager.ExternalHttpFetcher.FetchResult(
                            statusCode = HttpURLConnection.HTTP_OK,
                            bytes = v1Bytes,
                            eTag = "\"etag-v1\""
                        )
                    }
                } else {
                    AssetCacheManager.ExternalHttpFetcher.FetchResult(
                        statusCode = HttpURLConnection.HTTP_OK,
                        bytes = v2Bytes,
                        eTag = "\"etag-v2\""
                    )
                }
            }
        }

        val url = "https://cdn.example.invalid/assets/track_prop.glb"
        val cacheSession1 = AssetCacheManager(cacheRoot, fakeFetcher)
        val fetched1 = cacheSession1.fetchExternalAssetWithCache(url)
        assertArrayEquals(v1Bytes, fetched1)
        assertEquals(1, httpRequests)

        // Repeat with known expectedSha256 across restart: zero HTTP requests!
        val cacheSession2 = AssetCacheManager(cacheRoot, fakeFetcher)
        val fetchedHashHit = cacheSession2.fetchExternalAssetWithCache(url, expectedSha256 = v1Hash)
        assertArrayEquals(v1Bytes, fetchedHashHit)
        assertEquals("Matching SHA-256 cache hit must skip HTTP fetch entirely", 1, httpRequests)

        // Repeat without expectedSha256: conditional request gets HTTP 304 and reuses cached bytes
        val fetched304 = cacheSession2.fetchExternalAssetWithCache(url, expectedSha256 = null)
        assertArrayEquals(v1Bytes, fetched304)
        assertEquals(2, httpRequests)
        assertEquals(2, cacheSession2.snapshotStats().externalCacheHits)

        // Remote asset changes to v2 -> conditional request receives 200 OK and replaces cache entry
        serverVersion = 2
        val fetchedUpdated = cacheSession2.fetchExternalAssetWithCache(url, expectedSha256 = null)
        assertArrayEquals(v2Bytes, fetchedUpdated)
        assertEquals(3, httpRequests)

        val fetchedV2HashHit = cacheSession2.fetchExternalAssetWithCache(url, expectedSha256 = v2Hash)
        assertArrayEquals(v2Bytes, fetchedV2HashHit)
        assertEquals("New SHA-256 must hit updated cache with zero HTTP fetches", 3, httpRequests)
    }
}
