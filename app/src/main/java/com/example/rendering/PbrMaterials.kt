package com.example.rendering

import android.content.res.AssetManager
import com.example.environment.AssetCacheManager
import com.example.environment.AssetTextureLoader
import com.example.performance.GraphicsQuality
import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import com.google.android.filament.filamat.MaterialBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.nio.ByteBuffer

/**
 * Photorealistic PBR Material Library backed by verified CC0 Poly Haven scanned maps:
 * - Normal-mapped racing asphalt with tire-groove roughness & FIA curb/drainage transitions
 * - Multi-biome splatted Alpine terrain (grass_path_2, aerial_grass_rock, rock_face_03, snow)
 * - Normal-mapped pine & fir bark + alpha-masked pine & fir needle boughs
 * - Weathered galvanized steel barriers, signage, and vehicle finishes
 *
 * Separates CPU shader compilation (`MaterialBuilder`) and parallel image decoding onto
 * background threads (`prepareAsync`) from fast, staggered Main-thread GPU uploads (`uploadChunked`).
 */
class PbrMaterials private constructor(
    val roadInstance: MaterialInstance,
    val terrainInstance: MaterialInstance,
    val pineBarkInstance: MaterialInstance,
    val firBarkInstance: MaterialInstance,
    val pineFoliageInstance: MaterialInstance,
    val firFoliageInstance: MaterialInstance,
    val foliageInstance: MaterialInstance,
    val metalInstance: MaterialInstance,
    val signInstance: MaterialInstance,
    val vehicleBodyInstance: MaterialInstance,
    val vehicleTrimInstance: MaterialInstance,
    val startLightRedInstance: MaterialInstance,
    private val textures: Map<String, Texture> = emptyMap(),
    private val signAtlasTexture: Texture? = null
) {
    private var appliedQuality: GraphicsQuality? = null

    /**
     * Dynamically updates texture sampler anisotropy across quality presets at runtime
     * without reallocating GPU buffers or recompiling shaders.
     */
    fun updateQuality(quality: GraphicsQuality) {
        if (appliedQuality == quality || textures.isEmpty()) return
        appliedQuality = quality

        val repeatAniso = when (quality) {
            GraphicsQuality.ULTRA -> 8.0f
            GraphicsQuality.HIGH -> 4.0f
            GraphicsQuality.MEDIUM -> 2.0f
            GraphicsQuality.LOW -> 1.0f
        }
        val detailAniso = when (quality) {
            GraphicsQuality.ULTRA -> 4.0f
            GraphicsQuality.HIGH -> 2.0f
            GraphicsQuality.MEDIUM -> 2.0f
            GraphicsQuality.LOW -> 1.0f
        }

        val repeatSampler = TextureSampler(
            TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
            TextureSampler.MagFilter.LINEAR,
            TextureSampler.WrapMode.REPEAT
        ).apply { anisotropy = repeatAniso }

        val detailSampler = TextureSampler(
            TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
            TextureSampler.MagFilter.LINEAR,
            TextureSampler.WrapMode.REPEAT
        ).apply { anisotropy = detailAniso }

        textures["asphaltDiff"]?.let { roadInstance.setParameter("asphaltDiff", it, repeatSampler) }
        textures["asphaltNor"]?.let { roadInstance.setParameter("asphaltNor", it, repeatSampler) }
        textures["asphaltArm"]?.let { roadInstance.setParameter("asphaltArm", it, repeatSampler) }
        textures["meadowDiff"]?.let { roadInstance.setParameter("vergeDiff", it, repeatSampler) }

        textures["grassDiff"]?.let { terrainInstance.setParameter("grassDiff", it, repeatSampler) }
        textures["grassNor"]?.let { terrainInstance.setParameter("grassNor", it, repeatSampler) }
        textures["meadowDiff"]?.let { terrainInstance.setParameter("meadowDiff", it, repeatSampler) }
        textures["rockDiff"]?.let { terrainInstance.setParameter("rockDiff", it, repeatSampler) }
        textures["rockNor"]?.let { terrainInstance.setParameter("rockNor", it, repeatSampler) }
        textures["rockArm"]?.let { terrainInstance.setParameter("rockArm", it, repeatSampler) }

        textures["pineBarkDiff"]?.let { pineBarkInstance.setParameter("barkDiff", it, detailSampler) }
        textures["pineBarkNor"]?.let { pineBarkInstance.setParameter("barkNor", it, detailSampler) }
        textures["firBarkDiff"]?.let { firBarkInstance.setParameter("barkDiff", it, detailSampler) }
        textures["firBarkNor"]?.let { firBarkInstance.setParameter("barkNor", it, detailSampler) }
    }

    /**
     * Synchronous convenience constructor (kept for compatibility; prefer [prepareAsync] + [uploadChunked]).
     */
    constructor(
        engine: Engine,
        assets: AssetManager,
        tracker: FilamentResourceTracker,
        signAtlasTexture: Texture,
        cacheManager: AssetCacheManager? = null,
        quality: GraphicsQuality = GraphicsQuality.MEDIUM
    ) : this(
        createSynchronously(engine, assets, tracker, signAtlasTexture, cacheManager, quality)
    )

    private constructor(other: PbrMaterials) : this(
        roadInstance = other.roadInstance,
        terrainInstance = other.terrainInstance,
        pineBarkInstance = other.pineBarkInstance,
        firBarkInstance = other.firBarkInstance,
        pineFoliageInstance = other.pineFoliageInstance,
        firFoliageInstance = other.firFoliageInstance,
        foliageInstance = other.foliageInstance,
        metalInstance = other.metalInstance,
        signInstance = other.signInstance,
        vehicleBodyInstance = other.vehicleBodyInstance,
        vehicleTrimInstance = other.vehicleTrimInstance,
        startLightRedInstance = other.startLightRedInstance,
        textures = other.textures,
        signAtlasTexture = other.signAtlasTexture
    )

    class PreparedPbrResources(
        val shaderPayloads: Map<String, ByteBuffer>,
        val textures: Map<String, AssetTextureLoader.DecodedTextureData>,
        val signAtlasData: AssetTextureLoader.DecodedTextureData?
    )

    companion object {
        internal const val SHADER_CACHE_SCHEMA = "filamat-v2"
        private val materialBuilderLock = Any()

        private const val ROAD_GLSL = """
            void material(inout MaterialInputs material) {
                vec2 roadUv = getUV0();
                vec2 tileNear = vec2(roadUv.x * 4.6, roadUv.y * 4.6);
                vec2 tileMacro = vec2(roadUv.x * 0.92 + 0.19, roadUv.y * 0.92 + 0.43);

                vec3 norNear = texture(materialParams_asphaltNor, tileNear).xyz * 2.0 - 1.0;
                vec3 norMacro = texture(materialParams_asphaltNor, tileMacro).xyz * 2.0 - 1.0;
                vec3 combNor = normalize(vec3(norNear.xy * 0.82 + norMacro.xy * 0.28, norNear.z));
                material.normal = combNor;
                prepareMaterial(material);

                vec3 diffNear = texture(materialParams_asphaltDiff, tileNear).rgb;
                vec3 diffMacro = texture(materialParams_asphaltDiff, tileMacro).rgb;
                vec3 armNear = texture(materialParams_asphaltArm, tileNear).rgb;
                vec3 armMacro = texture(materialParams_asphaltArm, tileMacro).rgb;

                vec3 diffSample = diffNear * (0.76 + 0.48 * diffMacro);
                vec3 armSample = mix(armNear, armMacro, 0.28);
                vec4 vcol = getColor();

                float u = roadUv.x;
                float vFract = fract(roadUv.y);

                if (vcol.a >= 0.85) {
                    // Realistic twin racing-line tire tracks & subtle sheen
                    float dL = (u - 0.34) / 0.088;
                    float dR = (u - 0.66) / 0.088;
                    float gL = exp(-(dL * dL));
                    float gR = exp(-(dR * dR));
                    float tireGroove = max(gL, gR);

                    vec3 albedo = diffSample * vcol.rgb * (1.0 - 0.24 * tireGroove);
                    float rough = clamp(armSample.g * (0.95 - 0.26 * tireGroove), 0.34, 0.94);

                    // Crisp weathered FIA edge lines + dashed center divider
                    float edgeL = smoothstep(0.027, 0.031, u) * (1.0 - smoothstep(0.055, 0.059, u));
                    float edgeR = smoothstep(0.941, 0.945, u) * (1.0 - smoothstep(0.969, 0.973, u));
                    float centerLine = smoothstep(0.491, 0.494, u) * (1.0 - smoothstep(0.506, 0.509, u))
                        * step(0.14, vFract) * (1.0 - step(0.50, vFract));
                    float paintMask = clamp(max(max(edgeL, edgeR), centerLine), 0.0, 1.0);

                    float grainBreak = smoothstep(0.08, 0.28, dot(diffNear, vec3(0.33)));
                    paintMask *= (0.76 + 0.24 * grainBreak);

                    vec3 paintCol = vec3(0.87, 0.89, 0.90);
                    material.baseColor.rgb = mix(albedo, paintCol, paintMask * 0.93);
                    material.roughness = mix(rough, 0.56, paintMask);
                    material.ambientOcclusion = armSample.r;
                    material.metallic = 0.0;
                    material.reflectance = mix(0.42 + 0.08 * tireGroove, 0.48, paintMask);
                } else if (vcol.a >= 0.35) {
                    // Stepped concrete FIA kerbs with asphalt dust grain
                    float grain = 0.82 + 0.36 * dot(diffNear, vec3(0.33));
                    material.baseColor.rgb = vcol.rgb * grain;
                    material.roughness = clamp(0.64 + armSample.g * 0.22, 0.50, 0.92);
                    material.ambientOcclusion = armSample.r;
                    material.metallic = 0.0;
                    material.reflectance = 0.36;
                } else {
                    vec3 verge = texture(materialParams_vergeDiff, tileNear * 0.72).rgb;
                    material.baseColor.rgb = verge * vcol.rgb;
                    material.roughness = 0.90;
                    material.ambientOcclusion = 0.88;
                    material.metallic = 0.0;
                    material.reflectance = 0.16;
                }
            }
        """

        // Multi-scale anti-tiling Alpine terrain shader: near grass + mid/macro variation + steep rock crags + snow
        private const val TERRAIN_GLSL = """
            void material(inout MaterialInputs material) {
                vec2 uvNear = getUV0();
                vec2 uvMid = uvNear * 0.37 + vec2(0.13, 0.29);
                vec2 uvMacro = uvNear * 0.14 + vec2(0.37, 0.61);

                vec3 nGrass = texture(materialParams_grassNor, uvNear).xyz * 2.0 - 1.0;
                vec4 w = getColor();
                float rockW = clamp(w.b, 0.0, 1.0);

                vec3 nRock = vec3(0.0, 0.0, 1.0);
                vec3 rockCol = vec3(0.32);
                vec3 rockArmVal = vec3(0.85, 0.85, 0.0);
                if (rockW > 0.01) {
                    vec2 rockUv = uvNear * 0.42;
                    vec2 rockMacroUv = uvNear * 0.13 + vec2(0.41, 0.17);
                    vec3 rNorNear = texture(materialParams_rockNor, rockUv).xyz * 2.0 - 1.0;
                    vec3 rNorMacro = texture(materialParams_rockNor, rockMacroUv).xyz * 2.0 - 1.0;
                    nRock = normalize(vec3(rNorNear.xy * 0.75 + rNorMacro.xy * 0.35, rNorNear.z));
                    vec3 rDiffNear = texture(materialParams_rockDiff, rockUv).rgb;
                    vec3 rDiffMacro = texture(materialParams_rockDiff, rockMacroUv).rgb;
                    rockCol = rDiffNear * (0.74 + 0.52 * rDiffMacro);
                    rockArmVal = texture(materialParams_rockArm, rockUv).rgb;
                }

                vec3 blendedNor = normalize(mix(nGrass, nRock, rockW));
                material.normal = normalize(vec3(blendedNor.xy * 0.82, blendedNor.z));
                prepareMaterial(material);

                vec3 gNear = texture(materialParams_grassDiff, uvNear).rgb;
                vec3 gMid = texture(materialParams_grassDiff, uvMid).rgb;
                vec3 gMacro = texture(materialParams_meadowDiff, uvMacro).rgb;
                vec3 mNear = texture(materialParams_meadowDiff, uvNear * 0.82).rgb;

                vec3 grassRich = mix(gNear, gMid, 0.32);
                vec3 meadowMix = mix(grassRich * 0.92, mNear * 0.97, clamp(w.g, 0.0, 1.0));
                meadowMix *= (0.76 + 0.48 * gMacro);

                vec3 gravelCol = mNear * vec3(0.93, 0.88, 0.80);
                vec3 baseGround = mix(meadowMix, gravelCol, clamp(w.r, 0.0, 1.0));
                vec3 surface = mix(baseGround, rockCol * (0.84 + 0.32 * gMacro.g), rockW);

                float snowW = clamp(w.a, 0.0, 1.0);
                vec3 snowCol = vec3(0.88, 0.91, 0.96);
                surface = mix(surface, snowCol, snowW);

                material.baseColor.rgb = surface;
                float baseRough = mix(0.91, rockArmVal.g, rockW);
                material.roughness = mix(baseRough, 0.72, snowW);
                material.ambientOcclusion = mix(0.88, rockArmVal.r, rockW);
                material.metallic = 0.0;
                material.reflectance = mix(0.16, 0.38, snowW);
            }
        """

        private const val BARK_GLSL = """
            void material(inout MaterialInputs material) {
                vec2 uv = getUV0();
                vec3 n = texture(materialParams_barkNor, uv).xyz * 2.0 - 1.0;
                material.normal = normalize(vec3(n.xy * 0.9, n.z));
                prepareMaterial(material);
                material.baseColor.rgb = texture(materialParams_barkDiff, uv).rgb * getColor().rgb;
                material.roughness = 0.92;
                material.metallic = 0.0;
                material.reflectance = 0.14;
            }
        """

        private const val MASKED_TWIG_GLSL = """
            void material(inout MaterialInputs material) {
                vec2 uv = getUV0();
                vec3 n = texture(materialParams_twigNor, uv).xyz * 2.0 - 1.0;
                material.normal = normalize(vec3(n.xy * 0.7, n.z));
                prepareMaterial(material);
                vec4 tex = texture(materialParams_twigRgba, uv);
                material.baseColor = vec4(tex.rgb * getColor().rgb, tex.a);
                material.roughness = 0.76;
                material.metallic = 0.0;
                material.reflectance = 0.24;
            }
        """

        private const val VERTEX_COLOR_GLSL = """
            void material(inout MaterialInputs material) {
                prepareMaterial(material);
                material.baseColor.rgb = getColor().rgb;
                material.roughness = 0.72;
                material.metallic = 0.0;
                material.reflectance = 0.25;
            }
        """

        private const val METAL_GLSL = """
            void material(inout MaterialInputs material) {
                prepareMaterial(material);
                material.baseColor.rgb = getColor().rgb;
                material.metallic = materialParams.metallicLevel;
                material.roughness = materialParams.roughnessLevel;
                material.reflectance = 0.55;
            }
        """

        private const val SIGN_GLSL = """
            void material(inout MaterialInputs material) {
                prepareMaterial(material);
                vec4 tex = texture(materialParams_signAtlas, getUV0());
                material.baseColor.rgb = tex.rgb * getColor().rgb;
                material.roughness = 0.42;
                material.metallic = 0.08;
            }
        """

        private const val LIGHT_POD_GLSL = """
            void material(inout MaterialInputs material) {
                prepareMaterial(material);
                material.baseColor.rgb = materialParams.emissiveColor;
            }
        """

        private data class ShaderSpec(
            val name: String,
            val signature: String,
            val builderFactory: () -> MaterialBuilder
        )

        private val shaderSpecs: List<ShaderSpec> by lazy {
            val road = ROAD_GLSL.trimIndent()
            val terrain = TERRAIN_GLSL.trimIndent()
            val bark = BARK_GLSL.trimIndent()
            val twig = MASKED_TWIG_GLSL.trimIndent()
            val vcol = VERTEX_COLOR_GLSL.trimIndent()
            val metal = METAL_GLSL.trimIndent()
            val sign = SIGN_GLSL.trimIndent()
            val light = LIGHT_POD_GLSL.trimIndent()

            listOf(
                ShaderSpec(
                    name = "PhotorealAsphaltPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|asphaltDiff,asphaltNor,asphaltArm,vergeDiff|$road"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("PhotorealAsphaltPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.UV0)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "asphaltDiff")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "asphaltNor")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "asphaltArm")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "vergeDiff")
                        .material(road)
                },
                ShaderSpec(
                    name = "AlpineMultiBiomeTerrainPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|grassDiff,grassNor,meadowDiff,rockDiff,rockNor,rockArm|$terrain"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("AlpineMultiBiomeTerrainPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.UV0)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "grassDiff")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "grassNor")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "meadowDiff")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "rockDiff")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "rockNor")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "rockArm")
                        .material(terrain)
                },
                ShaderSpec(
                    name = "AlpineBarkPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|barkDiff,barkNor|$bark"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("AlpineBarkPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.UV0)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "barkDiff")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "barkNor")
                        .material(bark)
                },
                ShaderSpec(
                    name = "AlpineNeedleFoliageMaskedPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|MASKED:0.40|DS|UV0,COLOR|twigRgba,twigNor|$twig"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("AlpineNeedleFoliageMaskedPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .blending(MaterialBuilder.BlendingMode.MASKED)
                        .maskThreshold(0.40f)
                        .doubleSided(true)
                        .require(MaterialBuilder.VertexAttribute.UV0)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "twigRgba")
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "twigNor")
                        .material(twig)
                },
                ShaderSpec(
                    name = "SimpleVertexLitPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|COLOR|$vcol"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("SimpleVertexLitPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .material(vcol)
                },
                ShaderSpec(
                    name = "MotorsportMetalPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|COLOR|metallicLevel,roughnessLevel|$metal"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("MotorsportMetalPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .uniformParameter(MaterialBuilder.UniformType.FLOAT, "metallicLevel")
                        .uniformParameter(MaterialBuilder.UniformType.FLOAT, "roughnessLevel")
                        .material(metal)
                },
                ShaderSpec(
                    name = "CircuitSignPBR",
                    signature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|signAtlas|$sign"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("CircuitSignPBR")
                        .shading(MaterialBuilder.Shading.LIT)
                        .require(MaterialBuilder.VertexAttribute.UV0)
                        .require(MaterialBuilder.VertexAttribute.COLOR)
                        .samplerParameter(MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT, MaterialBuilder.ParameterPrecision.DEFAULT, "signAtlas")
                        .material(sign)
                },
                ShaderSpec(
                    name = "StartLightEmissive",
                    signature = "$SHADER_CACHE_SCHEMA|UNLIT|emissiveColor|$light"
                ) {
                    MaterialBuilder()
                        .platform(MaterialBuilder.Platform.MOBILE)
                        .name("StartLightEmissive")
                        .shading(MaterialBuilder.Shading.UNLIT)
                        .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "emissiveColor")
                        .material(light)
                }
            )
        }

        private data class TexRequest(val key: String, val path: String, val srgb: Boolean, val isAsphalt: Boolean)

        private val textureRequests = listOf(
            TexRequest("asphaltDiff", "textures/asphalt_diff.jpg", true, true),
            TexRequest("asphaltNor", "textures/asphalt_nor.jpg", false, true),
            TexRequest("asphaltArm", "textures/asphalt_arm.jpg", false, true),
            TexRequest("grassDiff", "textures/grass_diff.jpg", true, false),
            TexRequest("grassNor", "textures/grass_nor.jpg", false, false),
            TexRequest("meadowDiff", "textures/meadow_diff.jpg", true, false),
            TexRequest("rockDiff", "textures/rock_diff.jpg", true, false),
            TexRequest("rockNor", "textures/rock_nor.jpg", false, false),
            TexRequest("rockArm", "textures/rock_arm.jpg", false, false),
            TexRequest("pineBarkDiff", "textures/pine_bark_diff.jpg", true, false),
            TexRequest("pineBarkNor", "textures/pine_bark_nor.jpg", false, false),
            TexRequest("pineTwigRgba", "textures/pine_twig_rgba.png", true, false),
            TexRequest("pineTwigNor", "textures/pine_twig_nor.jpg", false, false),
            TexRequest("firBarkDiff", "textures/fir_bark_diff.jpg", true, false),
            TexRequest("firBarkNor", "textures/fir_bark_nor.jpg", false, false),
            TexRequest("firTwigRgba", "textures/fir_twig_rgba.png", true, false),
            TexRequest("firTwigNor", "textures/fir_twig_nor.jpg", false, false)
        )

        /**
         * Pure-JVM helper for resolving or updating content-hashed shader payloads.
         */
        fun resolveOrCompileShaderPayload(
            materialName: String,
            specSignature: String,
            cacheManager: AssetCacheManager?,
            compileBytes: () -> ByteArray
        ): Pair<ByteArray, Boolean> {
            val cached = cacheManager?.readCachedShaderBytes(materialName, specSignature)
            if (cached != null) {
                return cached to true
            }
            val compiled = compileBytes()
            cacheManager?.writeCachedShaderBytes(materialName, specSignature, compiled)
            return compiled to false
        }

        /**
         * Compiles all uncached `.filamat` shader binaries on `Dispatchers.Default` and decodes all
         * PBR textures concurrently on `Dispatchers.IO`. Zero Main-thread work!
         */
        suspend fun prepareAsync(
            assets: AssetManager,
            cacheManager: AssetCacheManager?,
            quality: GraphicsQuality
        ): PreparedPbrResources = coroutineScope {
            val shaderJob = async(Dispatchers.Default) {
                val payloads = LinkedHashMap<String, ByteBuffer>(shaderSpecs.size)
                synchronized(materialBuilderLock) {
                    var mbInitialized = false
                    try {
                        for (spec in shaderSpecs) {
                            val cached = cacheManager?.readCachedShaderBytes(spec.name, spec.signature)
                            if (cached != null) {
                                payloads[spec.name] = AssetCacheManager.toDirectNativeBuffer(cached)
                            } else {
                                if (!mbInitialized) {
                                    MaterialBuilder.init()
                                    mbInitialized = true
                                }
                                val pkg = spec.builderFactory().build()
                                check(pkg.isValid) { "Failed to compile Filament material package: ${spec.name}" }
                                val buf = pkg.buffer
                                if (cacheManager != null) {
                                    val dup = buf.duplicate()
                                    val raw = ByteArray(dup.remaining())
                                    dup.get(raw)
                                    cacheManager.writeCachedShaderBytes(spec.name, spec.signature, raw)
                                }
                                payloads[spec.name] = buf
                            }
                        }
                    } finally {
                        if (mbInitialized) {
                            MaterialBuilder.shutdown()
                        }
                    }
                }
                payloads
            }

            val maxAsphaltDim = when (quality) {
                GraphicsQuality.LOW -> 512
                GraphicsQuality.MEDIUM -> 1024
                GraphicsQuality.HIGH -> 1024
                GraphicsQuality.ULTRA -> 2048
            }
            val maxEnvDim = when (quality) {
                GraphicsQuality.LOW -> 256
                GraphicsQuality.MEDIUM -> 512
                GraphicsQuality.HIGH -> 512
                GraphicsQuality.ULTRA -> 1024
            }

            val texJobs = textureRequests.map { req ->
                async(Dispatchers.IO) {
                    val maxDim = if (req.isAsphalt) maxAsphaltDim else maxEnvDim
                    req.key to AssetTextureLoader.decodeTexture2D(assets, req.path, req.srgb, maxDim)
                }
            }

            val signJob = async(Dispatchers.Default) {
                com.example.environment.ProceduralTextures.prepareSignAtlasData()
            }

            val payloads = shaderJob.await()
            val decodedTextures = LinkedHashMap<String, AssetTextureLoader.DecodedTextureData>(texJobs.size)
            for (job in texJobs) {
                val (k, data) = job.await()
                decodedTextures[k] = data
            }

            PreparedPbrResources(
                shaderPayloads = payloads,
                textures = decodedTextures,
                signAtlasData = signJob.await()
            )
        }

        /**
         * Uploads prepared textures and shaders in small batches with `yield()` checkpoints so the
         * Main/UI thread never stalls during startup.
         */
        suspend fun uploadChunked(
            engine: Engine,
            tracker: FilamentResourceTracker,
            prepared: PreparedPbrResources,
            quality: GraphicsQuality,
            isAborted: () -> Boolean
        ): PbrMaterials? {
            if (isAborted()) return null
            val signAtlasTex = AssetTextureLoader.uploadTexture2D(
                engine = engine,
                tracker = tracker,
                decoded = prepared.signAtlasData!!
            )
            yield()

            val gpuTextures = HashMap<String, Texture>(prepared.textures.size)
            var uploadedCount = 0
            for ((key, decoded) in prepared.textures) {
                if (isAborted()) return null
                gpuTextures[key] = AssetTextureLoader.uploadTexture2D(engine, tracker, decoded)
                uploadedCount++
                if (uploadedCount % 3 == 0) {
                    yield()
                }
            }

            if (isAborted()) return null
            val mats = HashMap<String, Material>(prepared.shaderPayloads.size)
            for ((name, buf) in prepared.shaderPayloads) {
                if (isAborted()) return null
                val mat = Material.Builder().payload(buf, buf.remaining()).build(engine)
                mats[name] = tracker.track(mat)
            }
            yield()
            if (isAborted()) return null

            return instantiateMaterials(tracker, mats, gpuTextures, signAtlasTex, quality)
        }

        private fun createSynchronously(
            engine: Engine,
            assets: AssetManager,
            tracker: FilamentResourceTracker,
            signAtlasTexture: Texture,
            cacheManager: AssetCacheManager?,
            quality: GraphicsQuality
        ): PbrMaterials {
            val maxAsphalt = when (quality) {
                GraphicsQuality.LOW -> 512
                GraphicsQuality.ULTRA -> 2048
                else -> 1024
            }
            val maxEnv = when (quality) {
                GraphicsQuality.LOW -> 256
                GraphicsQuality.ULTRA -> 1024
                else -> 512
            }

            val gpuTextures = LinkedHashMap<String, Texture>(textureRequests.size)
            for (req in textureRequests) {
                gpuTextures[req.key] = AssetTextureLoader.loadTexture2D(
                    assets, engine, tracker, req.path, req.srgb,
                    if (req.isAsphalt) maxAsphalt else maxEnv
                )
            }

            val mats = LinkedHashMap<String, Material>(shaderSpecs.size)
            synchronized(materialBuilderLock) {
                var mbInitialized = false
                try {
                    for (spec in shaderSpecs) {
                        val cached = cacheManager?.readCachedShaderBytes(spec.name, spec.signature)
                        val mat = if (cached != null) {
                            val buf = AssetCacheManager.toDirectNativeBuffer(cached)
                            Material.Builder().payload(buf, buf.remaining()).build(engine)
                        } else {
                            if (!mbInitialized) {
                                MaterialBuilder.init()
                                mbInitialized = true
                            }
                            val pkg = spec.builderFactory().build()
                            check(pkg.isValid) { "Failed to compile Filament material package: ${spec.name}" }
                            val buf = pkg.buffer
                            if (cacheManager != null) {
                                val dup = buf.duplicate()
                                val raw = ByteArray(dup.remaining())
                                dup.get(raw)
                                cacheManager.writeCachedShaderBytes(spec.name, spec.signature, raw)
                            }
                            Material.Builder().payload(buf, buf.remaining()).build(engine)
                        }
                        mats[spec.name] = tracker.track(mat)
                    }
                } finally {
                    if (mbInitialized) MaterialBuilder.shutdown()
                }
            }

            return instantiateMaterials(tracker, mats, gpuTextures, signAtlasTexture, quality)
        }

        private fun instantiateMaterials(
            tracker: FilamentResourceTracker,
            mats: Map<String, Material>,
            tex: Map<String, Texture>,
            signAtlasTexture: Texture,
            quality: GraphicsQuality
        ): PbrMaterials {
            val repeatAniso = when (quality) {
                GraphicsQuality.ULTRA -> 8.0f
                GraphicsQuality.HIGH -> 4.0f
                GraphicsQuality.MEDIUM -> 2.0f
                GraphicsQuality.LOW -> 1.0f
            }
            val detailAniso = when (quality) {
                GraphicsQuality.ULTRA -> 4.0f
                GraphicsQuality.HIGH -> 2.0f
                GraphicsQuality.MEDIUM -> 2.0f
                GraphicsQuality.LOW -> 1.0f
            }

            val repeatSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.REPEAT
            ).apply { anisotropy = repeatAniso }

            val detailSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.REPEAT
            ).apply { anisotropy = detailAniso }

            val clampSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.CLAMP_TO_EDGE
            )

            val roadInstance = tracker.track(mats.getValue("PhotorealAsphaltPBR").createInstance()).apply {
                setParameter("asphaltDiff", tex.getValue("asphaltDiff"), repeatSampler)
                setParameter("asphaltNor", tex.getValue("asphaltNor"), repeatSampler)
                setParameter("asphaltArm", tex.getValue("asphaltArm"), repeatSampler)
                setParameter("vergeDiff", tex.getValue("meadowDiff"), repeatSampler)
            }

            val terrainInstance = tracker.track(mats.getValue("AlpineMultiBiomeTerrainPBR").createInstance()).apply {
                setParameter("grassDiff", tex.getValue("grassDiff"), repeatSampler)
                setParameter("grassNor", tex.getValue("grassNor"), repeatSampler)
                setParameter("meadowDiff", tex.getValue("meadowDiff"), repeatSampler)
                setParameter("rockDiff", tex.getValue("rockDiff"), repeatSampler)
                setParameter("rockNor", tex.getValue("rockNor"), repeatSampler)
                setParameter("rockArm", tex.getValue("rockArm"), repeatSampler)
            }

            val barkMat = mats.getValue("AlpineBarkPBR")
            val pineBarkInstance = tracker.track(barkMat.createInstance()).apply {
                setParameter("barkDiff", tex.getValue("pineBarkDiff"), detailSampler)
                setParameter("barkNor", tex.getValue("pineBarkNor"), detailSampler)
            }
            val firBarkInstance = tracker.track(barkMat.createInstance()).apply {
                setParameter("barkDiff", tex.getValue("firBarkDiff"), detailSampler)
                setParameter("barkNor", tex.getValue("firBarkNor"), detailSampler)
            }

            val twigMat = mats.getValue("AlpineNeedleFoliageMaskedPBR")
            val pineFoliageInstance = tracker.track(twigMat.createInstance()).apply {
                setParameter("twigRgba", tex.getValue("pineTwigRgba"), clampSampler)
                setParameter("twigNor", tex.getValue("pineTwigNor"), clampSampler)
            }
            val firFoliageInstance = tracker.track(twigMat.createInstance()).apply {
                setParameter("twigRgba", tex.getValue("firTwigRgba"), clampSampler)
                setParameter("twigNor", tex.getValue("firTwigNor"), clampSampler)
            }

            val foliageInstance = tracker.track(mats.getValue("SimpleVertexLitPBR").createInstance())

            val metalMat = mats.getValue("MotorsportMetalPBR")
            val metalInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.78f)
                setParameter("roughnessLevel", 0.40f)
            }
            val vehicleBodyInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.35f)
                setParameter("roughnessLevel", 0.24f)
            }
            val vehicleTrimInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.10f)
                setParameter("roughnessLevel", 0.72f)
            }

            val signInstance = tracker.track(mats.getValue("CircuitSignPBR").createInstance()).apply {
                setParameter("signAtlas", signAtlasTexture, clampSampler)
            }

            val startLightRedInstance = tracker.track(mats.getValue("StartLightEmissive").createInstance()).apply {
                setParameter("emissiveColor", 0.15f, 0.92f, 0.45f)
            }

            return PbrMaterials(
                roadInstance = roadInstance,
                terrainInstance = terrainInstance,
                pineBarkInstance = pineBarkInstance,
                firBarkInstance = firBarkInstance,
                pineFoliageInstance = pineFoliageInstance,
                firFoliageInstance = firFoliageInstance,
                foliageInstance = foliageInstance,
                metalInstance = metalInstance,
                signInstance = signInstance,
                vehicleBodyInstance = vehicleBodyInstance,
                vehicleTrimInstance = vehicleTrimInstance,
                startLightRedInstance = startLightRedInstance,
                textures = tex,
                signAtlasTexture = signAtlasTexture
            ).also { it.appliedQuality = quality }
        }
    }
}
