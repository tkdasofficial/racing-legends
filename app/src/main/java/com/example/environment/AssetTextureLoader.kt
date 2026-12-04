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

/**
 * Loads bundled CC0 Poly Haven PBR textures (JPG/PNG) and the pre-baked
 * Kloofendal Alpine sky cubemap into Filament GPU textures with mipmaps.
 */
object AssetTextureLoader {

    fun loadTexture2D(
        assets: AssetManager,
        engine: Engine,
        tracker: FilamentResourceTracker,
        assetPath: String,
        srgb: Boolean
    ): Texture {
        val options = BitmapFactory.Options().apply {
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBitmap = assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: error("Failed to decode texture asset: $assetPath")

        val bitmap = if (rawBitmap.config != Bitmap.Config.ARGB_8888) {
            rawBitmap.copy(Bitmap.Config.ARGB_8888, false).also { rawBitmap.recycle() }
        } else {
            rawBitmap
        }

        val width = bitmap.width
        val height = bitmap.height
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
        bitmap.copyPixelsToBuffer(buffer)
        buffer.flip()
        bitmap.recycle()

        val format = if (srgb) Texture.InternalFormat.SRGB8_A8 else Texture.InternalFormat.RGBA8
        val canMipmap = Texture.isTextureFormatMipmappable(engine, format)
        val texture = Texture.Builder()
            .width(width)
            .height(height)
            .levels(if (canMipmap) 0xff else 1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(format)
            .usage(if (canMipmap) Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE else Texture.Usage.DEFAULT)
            .build(engine)
        tracker.track(texture)

        val pbd = Texture.PixelBufferDescriptor(
            buffer,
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

    fun loadAlpineSkyAndIbl(
        assets: AssetManager,
        engine: Engine,
        tracker: FilamentResourceTracker
    ): ProceduralTextures.SkyAndIbl {
        val bytes = assets.open("textures/alpine_sky_128.bin").use { it.readBytes() }
        val header = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val faceSize = header.int
        val faceCount = header.int
        require(faceCount == 6) { "Invalid cubemap face count: $faceCount" }

        val tex = Texture.Builder()
            .width(faceSize)
            .height(faceSize)
            .levels(0xff)
            .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
            .format(Texture.InternalFormat.RGBA8)
            .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
            .build(engine)
        tracker.track(tex)

        val faceBytes = faceSize * faceSize * 4
        for (face in Texture.CubemapFace.entries) {
            val offset = 8 + face.ordinal * faceBytes
            val faceBuf = ByteBuffer.allocateDirect(faceBytes)
            faceBuf.put(bytes, offset, faceBytes)
            faceBuf.flip()
            val pbd = Texture.PixelBufferDescriptor(
                faceBuf,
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
}
