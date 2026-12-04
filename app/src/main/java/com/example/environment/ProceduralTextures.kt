package com.example.environment

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.example.rendering.FilamentResourceTracker
import com.google.android.filament.Engine
import com.google.android.filament.IndirectLight
import com.google.android.filament.Skybox
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Generates high-detail procedural PBR textures, circuit signage atlases,
 * and a physically balanced daytime Alpine skybox + IBL lighting environment.
 */
object ProceduralTextures {

    fun createAsphaltTexture(engine: Engine, tracker: FilamentResourceTracker): Texture {
        val size = 512
        val buf = ByteBuffer.allocateDirect(size * size * 4)

        for (y in 0 until size) {
            val v = y.toFloat() / size.toFloat()
            for (x in 0 until size) {
                val u = x.toFloat() / size.toFloat()

                // Deterministic high-frequency asphalt aggregate noise
                val h1 = hash2D(x, y)
                val h2 = hash2D(x / 2, y / 2)
                val h3 = hash2D(x / 4, y / 4)
                val grain = (h1 * 0.55f + h2 * 0.30f + h3 * 0.15f) - 0.5f

                // Subtle twin racing tire grooves around u = 0.34 and u = 0.66
                val grooveLeft = exp(-((u - 0.34f) * (u - 0.34f)) / (0.075f * 0.075f))
                val grooveRight = exp(-((u - 0.66f) * (u - 0.66f)) / (0.075f * 0.075f))
                val tireWear = max(grooveLeft, grooveRight)

                var r = 42f + grain * 18f - tireWear * 8f
                var g = 45f + grain * 18f - tireWear * 8f
                var b = 50f + grain * 19f - tireWear * 7f
                var rough = 0.85f + grain * 0.10f - tireWear * 0.16f

                // Crisp FIA white edge lines at u = 0.035..0.060 and 0.940..0.965
                val isEdgeLine = (u in 0.032f..0.058f) || (u in 0.942f..0.968f)
                // Dashed centerline at u = 0.493..0.507, v in 0.12..0.48
                val isCenterDash = (u in 0.493f..0.507f) && (v in 0.10f..0.48f)

                if (isEdgeLine || isCenterDash) {
                    val paintMix = 0.88f + grain * 0.12f
                    r = 232f * paintMix
                    g = 236f * paintMix
                    b = 240f * paintMix
                    rough = 0.58f
                }

                buf.put(r.roundToInt().coerceIn(0, 255).toByte())
                buf.put(g.roundToInt().coerceIn(0, 255).toByte())
                buf.put(b.roundToInt().coerceIn(0, 255).toByte())
                buf.put((rough.coerceIn(0f, 1f) * 255f).roundToInt().toByte())
            }
        }
        buf.flip()

        return uploadTexture2D(engine, tracker, size, size, buf, srgb = false)
    }

    fun createGrassDetailTexture(engine: Engine, tracker: FilamentResourceTracker): Texture {
        val size = 256
        val buf = ByteBuffer.allocateDirect(size * size * 4)

        for (y in 0 until size) {
            for (x in 0 until size) {
                val n1 = hash2D(x, y)
                val n2 = hash2D(x / 2, y / 2)
                val n3 = hash2D(x / 8, y / 8)
                val blade = sin(x * 0.45f + n2 * 3f) * cos(y * 0.45f - n3 * 2f) * 0.08f
                val lum = (0.92f + (n1 - 0.5f) * 0.18f + (n3 - 0.5f) * 0.14f + blade).coerceIn(0.68f, 1.12f)
                val r = (lum * 246f).roundToInt().coerceIn(0, 255)
                val g = (lum * 252f).roundToInt().coerceIn(0, 255)
                val b = (lum * 238f).roundToInt().coerceIn(0, 255)
                val rough = (0.86f + (n1 - 0.5f) * 0.15f).coerceIn(0.6f, 0.98f)

                buf.put(r.toByte())
                buf.put(g.toByte())
                buf.put(b.toByte())
                buf.put((rough * 255f).roundToInt().toByte())
            }
        }
        buf.flip()
        return uploadTexture2D(engine, tracker, size, size, buf, srgb = false)
    }

    /**
     * 1024x512 procedural motorsport signage atlas (zero external downloads):
     * - Top-Left  (0..0.33, 0..0.5): "150" brake board
     * - Top-Mid   (0.33..0.66, 0..0.5): "100" brake board
     * - Top-Right (0.66..1.0, 0..0.5): "50" brake board
     * - Bot-Slot0 (0.00..0.25, 0.5..1.0): High-vis Corner Chevron
     * - Bot-Slot1 (0.25..0.50, 0.5..1.0): "RACING LEGENDS // ALPINE CIRCUIT" banner
     * - Bot-Slot2 (0.50..0.75, 0.5..1.0): "APEX MOTORSPORT" fictional sponsor hoarding
     * - Bot-Slot3 (0.75..1.00, 0.5..1.0): "VELOCE TIRES • KRONOS OIL" fictional sponsor hoarding
     */
    fun prepareSignAtlasData(): AssetTextureLoader.DecodedTextureData {
        val w = 1024
        val h = 512
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun drawBrakeBoard(left: Float, top: Float, width: Float, label: String, accentColor: Int) {
            paint.color = Color.rgb(245, 247, 250)
            canvas.drawRect(left, top, left + width, top + 256f, paint)
            paint.color = accentColor
            canvas.drawRect(left, top, left + width, top + 26f, paint)
            canvas.drawRect(left, top + 230f, left + width, top + 256f, paint)
            paint.color = Color.rgb(18, 22, 30)
            paint.textSize = 132f
            paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, left + width * 0.5f, top + 174f, paint)
        }

        drawBrakeBoard(0f, 0f, 341f, "150", Color.rgb(20, 90, 180))
        drawBrakeBoard(341f, 0f, 341f, "100", Color.rgb(230, 120, 15))
        drawBrakeBoard(682f, 0f, 342f, "50", Color.rgb(215, 35, 35))

        // Slot 0 (x 0..256, y 256..512): Double high-vis chevron
        paint.color = Color.rgb(18, 22, 28)
        canvas.drawRect(0f, 256f, 256f, 512f, paint)
        paint.color = Color.rgb(250, 204, 21)
        for (offsetX in floatArrayOf(40f, 124f)) {
            val chev = Path().apply {
                moveTo(offsetX, 290f)
                lineTo(offsetX + 42f, 290f)
                lineTo(offsetX + 94f, 384f)
                lineTo(offsetX + 42f, 478f)
                lineTo(offsetX, 478f)
                lineTo(offsetX + 52f, 384f)
                close()
            }
            canvas.drawPath(chev, paint)
        }

        // Slot 1 (x 256..512, y 256..512): Start Gantry & Circuit Banner
        paint.color = Color.rgb(12, 22, 38)
        canvas.drawRect(256f, 256f, 512f, 512f, paint)
        paint.color = Color.rgb(56, 189, 248)
        canvas.drawRect(256f, 256f, 512f, 276f, paint)
        canvas.drawRect(256f, 492f, 512f, 512f, paint)
        paint.color = Color.WHITE
        paint.textSize = 40f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("RACING", 384f, 368f, paint)
        canvas.drawText("LEGENDS", 384f, 424f, paint)

        // Slot 2 (x 512..768, y 256..512): APEX MOTORSPORT hoarding
        paint.color = Color.rgb(15, 23, 42)
        canvas.drawRect(512f, 256f, 768f, 512f, paint)
        paint.color = Color.rgb(239, 68, 68)
        canvas.drawRect(512f, 256f, 540f, 512f, paint)
        canvas.drawRect(512f, 488f, 768f, 512f, paint)
        paint.color = Color.WHITE
        paint.textSize = 44f
        canvas.drawText("APEX GT", 648f, 376f, paint)
        paint.color = Color.rgb(56, 189, 248)
        paint.textSize = 24f
        canvas.drawText("ALPINE GP SERIES", 648f, 426f, paint)

        // Slot 3 (x 768..1024, y 256..512): VELOCE TIRES / KRONOS OIL hoarding
        paint.color = Color.rgb(20, 32, 26)
        canvas.drawRect(768f, 256f, 1024f, 512f, paint)
        paint.color = Color.rgb(245, 158, 11)
        canvas.drawRect(768f, 256f, 1024f, 278f, paint)
        canvas.drawRect(768f, 490f, 1024f, 512f, paint)
        paint.color = Color.rgb(248, 250, 252)
        paint.textSize = 42f
        canvas.drawText("VELOCE", 896f, 374f, paint)
        paint.color = Color.rgb(52, 211, 153)
        paint.textSize = 24f
        canvas.drawText("PRO GRIP TIRES", 896f, 424f, paint)

        val buf = ByteBuffer.allocateDirect(bmp.byteCount)
        bmp.copyPixelsToBuffer(buf)
        buf.flip()
        bmp.recycle()
        return AssetTextureLoader.DecodedTextureData(w, h, buf, srgb = false)
    }

    fun createSignAtlasTexture(engine: Engine, tracker: FilamentResourceTracker): Texture {
        val decoded = prepareSignAtlasData()
        return uploadTexture2D(engine, tracker, decoded.width, decoded.height, decoded.buffer, srgb = false)
    }

    data class SkyAndIbl(
        val skybox: Skybox,
        val indirectLight: IndirectLight,
        val cubemapTexture: Texture
    )

    /**
     * Builds a realistic daytime Alpine sky cubemap + IndirectLight (SH irradiance + reflections).
     */
    fun createAlpineSkyAndIbl(
        engine: Engine,
        tracker: FilamentResourceTracker,
        sunDirection: FloatArray
    ): SkyAndIbl {
        val faceSize = 96
        val tex = Texture.Builder()
            .width(faceSize)
            .height(faceSize)
            .levels(1)
            .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
            .format(Texture.InternalFormat.RGBA8)
            .usage(Texture.Usage.DEFAULT)
            .build(engine)
        tracker.track(tex)

        val sx = sunDirection[0]
        val sy = sunDirection[1]
        val sz = sunDirection[2]
        val sLen = sqrt(sx * sx + sy * sy + sz * sz).coerceAtLeast(1e-5f)
        val sunNx = sx / sLen
        val sunNy = sy / sLen
        val sunNz = sz / sLen

        val faceBuf = ByteBuffer.allocateDirect(faceSize * faceSize * 4)

        for (face in Texture.CubemapFace.entries) {
            faceBuf.clear()
            for (py in 0 until faceSize) {
                val v = 1f - 2f * ((py + 0.5f) / faceSize.toFloat())
                for (px in 0 until faceSize) {
                    val u = 2f * ((px + 0.5f) / faceSize.toFloat()) - 1f
                    val (dx, dy, dz) = cubemapDir(face, u, v)
                    val len = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-5f)
                    val nx = dx / len
                    val ny = dy / len
                    val nz = dz / len

                    val (r, g, b) = evaluateAlpineSkyColor(nx, ny, nz, sunNx, sunNy, sunNz)
                    faceBuf.put((r * 255f).roundToInt().coerceIn(0, 255).toByte())
                    faceBuf.put((g * 255f).roundToInt().coerceIn(0, 255).toByte())
                    faceBuf.put((b * 255f).roundToInt().coerceIn(0, 255).toByte())
                    faceBuf.put(0xFF.toByte())
                }
            }
            faceBuf.flip()
            val pbd = Texture.PixelBufferDescriptor(
                faceBuf,
                Texture.Format.RGBA,
                Texture.Type.UBYTE
            )
            tex.setImage(engine, 0, 0, 0, face.ordinal, faceSize, faceSize, 1, pbd)
        }

        val skybox = Skybox.Builder()
            .environment(tex)
            .intensity(32_000f)
            .build(engine)

        // 3-band spherical harmonics coefficients for bright Alpine daylight sky + green valley bounce
        val irradianceSh = floatArrayOf(
            // L00
            0.52f, 0.68f, 0.86f,
            // L1-1, L10, L11
            0.14f, 0.22f, 0.34f,
            0.04f, 0.05f, 0.06f,
            -0.06f, -0.07f, -0.08f,
            // L2-2..L22
            0.03f, 0.03f, 0.03f,
            -0.02f, -0.02f, -0.02f,
            0.08f, 0.09f, 0.11f,
            0.02f, 0.02f, 0.02f,
            -0.03f, -0.02f, -0.01f
        )

        val indirectLight = IndirectLight.Builder()
            .reflections(tex)
            .irradiance(3, irradianceSh)
            .intensity(28_000f)
            .build(engine)

        return SkyAndIbl(skybox, indirectLight, tex)
    }

    private fun evaluateAlpineSkyColor(
        nx: Float, ny: Float, nz: Float,
        sunX: Float, sunY: Float, sunZ: Float
    ): Triple<Float, Float, Float> {
        return if (ny >= 0f) {
            val zenithFactor = ny.pow(0.55f)
            // Horizon azure haze (#B6DCF2) -> clear Alpine cobalt (#3374C7)
            var r = 0.72f * (1f - zenithFactor) + 0.18f * zenithFactor
            var g = 0.86f * (1f - zenithFactor) + 0.45f * zenithFactor
            var b = 0.96f * (1f - zenithFactor) + 0.82f * zenithFactor

            // Soft solar aureole & sun disc
            val cosSun = (nx * sunX + ny * sunY + nz * sunZ).coerceIn(0f, 1f)
            val halo = cosSun.pow(12f) * 0.28f
            val disc = cosSun.pow(240f) * 0.85f
            r = min(1f, r + halo * 1.0f + disc)
            g = min(1f, g + halo * 0.92f + disc * 0.96f)
            b = min(1f, b + halo * 0.78f + disc * 0.85f)
            Triple(r, g, b)
        } else {
            // Subtle green-gray valley ground bounce for lower hemisphere reflections
            val t = (-ny).coerceIn(0f, 1f)
            val r = 0.56f * (1f - t) + 0.24f * t
            val g = 0.68f * (1f - t) + 0.34f * t
            val b = 0.74f * (1f - t) + 0.22f * t
            Triple(r, g, b)
        }
    }

    private fun cubemapDir(face: Texture.CubemapFace, u: Float, v: Float): Triple<Float, Float, Float> {
        return when (face) {
            Texture.CubemapFace.POSITIVE_X -> Triple(1f, v, -u)
            Texture.CubemapFace.NEGATIVE_X -> Triple(-1f, v, u)
            Texture.CubemapFace.POSITIVE_Y -> Triple(u, 1f, -v)
            Texture.CubemapFace.NEGATIVE_Y -> Triple(u, -1f, v)
            Texture.CubemapFace.POSITIVE_Z -> Triple(u, v, 1f)
            Texture.CubemapFace.NEGATIVE_Z -> Triple(-u, v, -1f)
        }
    }

    private fun uploadTexture2D(
        engine: Engine,
        tracker: FilamentResourceTracker,
        width: Int,
        height: Int,
        buffer: ByteBuffer,
        srgb: Boolean
    ): Texture {
        val format = if (srgb) Texture.InternalFormat.SRGB8_A8 else Texture.InternalFormat.RGBA8
        val texture = Texture.Builder()
            .width(width)
            .height(height)
            .levels(0xff)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(format)
            .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
            .build(engine)
        tracker.track(texture)

        val pbd = Texture.PixelBufferDescriptor(
            buffer,
            Texture.Format.RGBA,
            Texture.Type.UBYTE,
            1
        )
        texture.setImage(engine, 0, pbd)
        texture.generateMipmaps(engine)
        return texture
    }

    private fun hash2D(x: Int, y: Int): Float {
        var n = x * 374761393 + y * 668265263
        n = (n xor (n shr 13)) * 1274126177
        return ((n xor (n shr 16)) and 0x7fffffff) / 2147483647f
    }
}
