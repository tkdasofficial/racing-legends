package com.example.environment

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.rendering.FilamentResourceTracker
import com.google.android.filament.Engine
import com.google.android.filament.IndirectLight
import com.google.android.filament.Skybox
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Loads bundled CC0 Poly Haven PBR textures (JPG/PNG) and the pre-baked
 * Kloofendal Alpine sky cubemap into Filament GPU textures with mipmaps.
 *
 * Separates CPU decoding (`decodeTexture2DAsync` / `decodeAlpineSky`) from Main-thread
 * GPU upload (`uploadTexture2D` / `uploadAlpineSkyAndIbl`) to eliminate startup ANRs.
 */
object AssetTextureLoader {

    class DecodedTextureData(
        val width: Int,
        val height: Int,
        val buffer: ByteBuffer,
        val srgb: Boolean
    )

    class DecodedCubemapData(
        val faceSize: Int,
        val faceBuffers: Array<ByteBuffer>
    )

    fun decodeTexture2D(
        assets: AssetManager,
        assetPath: String,
        srgb: Boolean,
        maxDimension: Int = 1024
    ): DecodedTextureData {
        // First pass: inspect dimensions for quality-aware downsampling without allocating full bitmap
        var sampleSize = 1
        if (maxDimension in 1..1023) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            assets.open(assetPath).use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val bw = bounds.outWidth
            val bh = bounds.outHeight
            if (bw > 0 && bh > 0) {
                while ((bw / sampleSize) > maxDimension || (bh / sampleSize) > maxDimension) {
                    sampleSize *= 2
                }
            }
        }

        val options = BitmapFactory.Options().apply {
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sampleSize
        }
        val rawBitmap = assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: error("Failed to decode texture asset: $assetPath")

        val bitmap = if (rawBitmap.config != Bitmap.Config.ARGB_8888) {
            rawBitmap.copy(Bitmap.Config.ARGB_8888, false).also { rawBitmap.recycle() }
        } else {
            rawBitmap
        }

        val width = max(1, bitmap.width)
        val height = max(1, bitmap.height)
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
        bitmap.copyPixelsToBuffer(buffer)
        buffer.flip()
        bitmap.recycle()

        return DecodedTextureData(width, height, buffer, srgb)
    }

    fun uploadTexture2D(
        engine: Engine,
        tracker: FilamentResourceTracker,
        decoded: DecodedTextureData
    ): Texture {
        val format = if (decoded.srgb) Texture.InternalFormat.SRGB8_A8 else Texture.InternalFormat.RGBA8
        val canMipmap = Texture.isTextureFormatMipmappable(engine, format)
        val texture = Texture.Builder()
            .width(decoded.width)
            .height(decoded.height)
            .levels(if (canMipmap) 0xff else 1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(format)
            .usage(if (canMipmap) Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE else Texture.Usage.DEFAULT)
            .build(engine)
        tracker.track(texture)

        val pbd = Texture.PixelBufferDescriptor(
            decoded.buffer,
            Texture.Format.RGBA,
            Texture.Type.UBYTE,
            1
        )
        texture.setImage(engine, 0, pbd)
        if (canMipmap) {
            texture.generateMipmaps(engine)
        }
        return texture
    }

    fun loadTexture2D(
        assets: AssetManager,
        engine: Engine,
        tracker: FilamentResourceTracker,
        assetPath: String,
        srgb: Boolean,
        maxDimension: Int = 1024
    ): Texture = uploadTexture2D(
        engine = engine,
        tracker = tracker,
        decoded = decodeTexture2D(assets, assetPath, srgb, maxDimension)
    )

    fun decodeAlpineSkyCubemap(assets: AssetManager): DecodedCubemapData {
        val bytes = assets.open("textures/alpine_sky_128.bin").use { it.readBytes() }
        val header = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val faceSize = header.int
        val faceCount = header.int
        require(faceCount == 6) { "Invalid cubemap face count: $faceCount" }

        val faceBytes = faceSize * faceSize * 4
        val faceBuffers = Array(6) { faceOrd ->
            val offset = 8 + faceOrd * faceBytes
            ByteBuffer.allocateDirect(faceBytes).apply {
                put(bytes, offset, faceBytes)
                flip()
            }
        }
        return DecodedCubemapData(faceSize, faceBuffers)
    }

    fun uploadAlpineSkyAndIbl(
        engine: Engine,
        tracker: FilamentResourceTracker,
        decoded: DecodedCubemapData
    ): ProceduralTextures.SkyAndIbl {
        val faceSize = decoded.faceSize
        val tex = Texture.Builder()
            .width(faceSize)
            .height(faceSize)
            .levels(0xff)
            .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
            .format(Texture.InternalFormat.RGBA8)
            .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
            .build(engine)
        tracker.track(tex)

        for (face in Texture.CubemapFace.entries) {
            val pbd = Texture.PixelBufferDescriptor(
                decoded.faceBuffers[face.ordinal],
                Texture.Format.RGBA,
                Texture.Type.UBYTE
            )
            tex.setImage(engine, 0, 0, 0, face.ordinal, faceSize, faceSize, 1, pbd)
        }
        tex.generateMipmaps(engine)

        val skybox = Skybox.Builder()
            .environment(tex)
            .intensity(34_000f)
            .build(engine)

        // Balanced daylight Alpine spherical harmonics matched to Kloofendal Pure Sky
        val irradianceSh = floatArrayOf(
            0.56f, 0.70f, 0.88f,
            0.16f, 0.24f, 0.36f,
            0.03f, 0.05f, 0.06f,
            -0.05f, -0.06f, -0.07f,
            0.03f, 0.03f, 0.03f,
            -0.02f, -0.02f, -0.02f,
            0.08f, 0.09f, 0.12f,
            0.02f, 0.02f, 0.02f,
            -0.03f, -0.02f, -0.01f
        )

        val indirectLight = IndirectLight.Builder()
            .reflections(tex)
            .irradiance(3, irradianceSh)
            .intensity(26_000f)
            .build(engine)

        return ProceduralTextures.SkyAndIbl(skybox, indirectLight, tex)
    }

    fun loadAlpineSkyAndIbl(
        assets: AssetManager,
        engine: Engine,
        tracker: FilamentResourceTracker
    ): ProceduralTextures.SkyAndIbl = uploadAlpineSkyAndIbl(
        engine = engine,
        tracker = tracker,
        decoded = decodeAlpineSkyCubemap(assets)
    )
}
