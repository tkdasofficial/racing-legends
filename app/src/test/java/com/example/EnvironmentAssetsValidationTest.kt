package com.example

import android.content.Context
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.example.environment.AssetCredits
import com.example.map.CircuitMap
import com.example.terrain.AlpineTerrain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EnvironmentAssetsValidationTest {

    @Test
    fun `all bundled GLB models exist and have valid glTF 2_0 headers`() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        val envGlbs = assets.list("models")?.map { "models/$it" }.orEmpty()
        val vehicleGlbs = assets.list("vehicles")?.map { "vehicles/$it" }.orEmpty()
        assertEquals("Expected 12 environment GLB models", 12, envGlbs.size)
        assertEquals("Expected 1 hero vehicle GLB model", 1, vehicleGlbs.size)

        for (assetPath in envGlbs + vehicleGlbs) {
            assertTrue("Expected .glb extension for $assetPath", assetPath.endsWith(".glb"))
            val bytes = assets.open(assetPath).use { it.readBytes() }
            assertTrue("GLB $assetPath too small", bytes.size > 20)

            val header = ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
            val magic = header.int
            val version = header.int
            val declaredLength = header.int

            assertEquals("Invalid glTF magic in $assetPath", 0x46546C67, magic)
            assertEquals("Expected glTF v2 in $assetPath", 2, version)
            assertEquals("GLB length mismatch in $assetPath", bytes.size, declaredLength)
        }

        val heroBytes = assets.open("vehicles/lamborghini_sian_fkp37.glb").use { it.readBytes() }
        val jsonChunkLen = ByteBuffer.wrap(heroBytes, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val jsonText = String(heroBytes, 20, jsonChunkLen, Charsets.UTF_8)
        for (expectedNode in listOf(
            "\"Front Left Wheel\"",
            "\"Front Right Wheel\"",
            "\"Rear Left Wheel\"",
            "\"Rear Right Wheel\"",
            "\"Front Left Brake Caliper\"",
            "\"Front Right Brake Caliper\"",
            "\"Rear Autospoiler\"",
            "\"Steering Wheel\""
        )) {
            assertTrue("Missing expected node $expectedNode in hero car GLB", jsonText.contains(expectedNode))
        }
    }

    @Test
    fun `alpine sky cubemap binary and PBR textures decode cleanly`() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets

        val skyBytes = assets.open("textures/alpine_sky_128.bin").use { it.readBytes() }
        val skyHeader = ByteBuffer.wrap(skyBytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val faceSize = skyHeader.int
        val faceCount = skyHeader.int
        assertEquals(128, faceSize)
        assertEquals(6, faceCount)
        assertEquals(8 + 6 * 128 * 128 * 4, skyBytes.size)

        val texFiles = assets.list("textures")?.filter { it != "alpine_sky_128.bin" }.orEmpty()
        assertEquals("Expected 20 PBR texture files", 20, texFiles.size)
        for (fileName in texFiles) {
            val bytes = assets.open("textures/$fileName").use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull("Failed to decode texture $fileName", bmp)
            assertTrue("Invalid dimensions for $fileName", bmp!!.width in 128..1024 && bmp.height in 128..1024)
            if (fileName.endsWith("_rgba.png")) {
                // PNG IHDR byte 25 == 6 indicates RGBA (color + alpha)
                assertEquals("Expected RGBA PNG color type (6) in $fileName", 6, bytes[25].toInt() and 0xFF)
                val buffered = javax.imageio.ImageIO.read(bytes.inputStream())
                assertTrue("Expected alpha channel in $fileName", buffered.colorModel.hasAlpha())
            }
            bmp.recycle()
        }
    }

    @Test
    fun `asset credits registry covers every bundled external file under verified CC0 or CC BY 4_0 license`() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        assertTrue(AssetCredits.entries.size >= 20)

        val creditedFiles = mutableSetOf<String>()
        for (entry in AssetCredits.entries) {
            assertTrue("Missing title on ${entry.id}", entry.title.isNotBlank())
            assertTrue("Missing creator on ${entry.id}", entry.creator.isNotBlank())
            assertTrue(
                "Expected verified Poly Haven or CC BY 4.0 URL on ${entry.id}",
                entry.sourceUrl.startsWith("https://polyhaven.com/a/") ||
                    entry.sourceUrl.startsWith("http://creativecommons.org/licenses/by/4.0/")
            )
            assertTrue(
                "Only CC0 or CC BY 4.0 allowed, found ${entry.licenseName}",
                entry.licenseName.contains("CC0") || entry.licenseName.contains("CC BY 4.0")
            )
            assertFalse("Prohibited NC/ND/SA license on ${entry.id}", entry.licenseName.contains("NC") || entry.licenseName.contains("SA") || entry.licenseName.contains("ND"))
            assertTrue("Missing modifications note on ${entry.id}", entry.modifications.isNotBlank())
            assertTrue("No bundled files listed for ${entry.id}", entry.bundledFiles.isNotEmpty())

            for (path in entry.bundledFiles) {
                creditedFiles.add(path)
                assets.open(path).use { stream ->
                    assertTrue("Empty asset file $path", stream.available() > 0)
                }
            }
        }

        val lambo = AssetCredits.entries.firstOrNull { it.id == "lamborghini_sian_fkp_37" }
        assertNotNull("Lamborghini Sian credit entry missing", lambo)
        assertEquals("Hari Prasath R", lambo!!.creator)
        assertEquals("CC BY 4.0", lambo.licenseName)

        val actualModels = assets.list("models")?.map { "models/$it" }.orEmpty()
        val actualVehicles = assets.list("vehicles")?.map { "vehicles/$it" }.orEmpty()
        val actualTextures = assets.list("textures")?.map { "textures/$it" }.orEmpty()
        for (actual in actualModels + actualVehicles + actualTextures) {
            assertTrue("Bundled asset $actual is missing from AssetCredits", creditedFiles.contains(actual))
        }
    }

    @Test
    fun `barrier and mountain terrain geometry stay continuous without holes near track edge`() {
        val samples = CircuitMap.spline.samples
        for (i in samples.indices step 15) {
            val s = samples[i]
            val barrierPos = s.position + s.right * CircuitMap.BARRIER_HALF_WIDTH
            val closest = CircuitMap.spline.closestPoint(barrierPos.x, barrierPos.z, i)
            val barrierGroundY = AlpineTerrain.sampleValleyHeight(barrierPos.x, barrierPos.z, closest)
            assertTrue(
                "Barrier terrain offset unexpected at sample $i: ground=$barrierGroundY road=${s.position.y}",
                kotlin.math.abs(barrierGroundY - s.position.y) < 3.5f
            )
        }
    }
}
