package com.example.rendering

import android.content.res.AssetManager
import com.example.environment.AssetCacheManager
import com.example.environment.AssetTextureLoader
import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import com.google.android.filament.filamat.MaterialBuilder

/**
 * Photorealistic PBR Material Library backed by verified CC0 Poly Haven scanned maps:
 * - Normal-mapped racing asphalt with tire-groove roughness & FIA curb/drainage transitions
 * - Multi-biome splatted Alpine terrain (grass_path_2, aerial_grass_rock, rock_face_03, snow)
 * - Normal-mapped pine & fir bark + alpha-masked pine & fir needle boughs
 * - Weathered galvanized steel barriers, signage, and placeholder vehicle finishes
 *
 * Uses [AssetCacheManager] to persist compiled `.filamat` binaries keyed by SHA-256 of each
 * material's exact configuration & GLSL source so unchanged shaders reuse cached payloads across launches.
 */
class PbrMaterials(
    engine: Engine,
    assets: AssetManager,
    tracker: FilamentResourceTracker,
    signAtlasTexture: Texture,
    private val cacheManager: AssetCacheManager? = null
) {
    val roadInstance: MaterialInstance
    val terrainInstance: MaterialInstance
    val pineBarkInstance: MaterialInstance
    val firBarkInstance: MaterialInstance
    val pineFoliageInstance: MaterialInstance
    val firFoliageInstance: MaterialInstance
    val foliageInstance: MaterialInstance
    val metalInstance: MaterialInstance
    val signInstance: MaterialInstance
    val vehicleBodyInstance: MaterialInstance
    val vehicleTrimInstance: MaterialInstance
    val startLightRedInstance: MaterialInstance

    private var materialBuilderInitialized = false

    private fun ensureMaterialBuilderInit() {
        if (!materialBuilderInitialized) {
            MaterialBuilder.init()
            materialBuilderInitialized = true
        }
    }

    companion object {
        internal const val SHADER_CACHE_SCHEMA = "filamat-v1"

        /**
         * Pure-JVM helper for resolving or updating content-hashed shader payloads.
         * Returns `Pair(bytes, isCacheHit)` and cleans up prior hashes on miss.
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
    }

    init {
        val asphaltDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/asphalt_diff.jpg", srgb = true)
        val asphaltNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/asphalt_nor.jpg", srgb = false)
        val asphaltArm = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/asphalt_arm.jpg", srgb = false)

        val grassDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/grass_diff.jpg", srgb = true)
        val grassNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/grass_nor.jpg", srgb = false)
        val meadowDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/meadow_diff.jpg", srgb = true)
        val rockDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/rock_diff.jpg", srgb = true)
        val rockNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/rock_nor.jpg", srgb = false)
        val rockArm = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/rock_arm.jpg", srgb = false)

        val pineBarkDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/pine_bark_diff.jpg", srgb = true)
        val pineBarkNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/pine_bark_nor.jpg", srgb = false)
        val pineTwigRgba = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/pine_twig_rgba.png", srgb = true)
        val pineTwigNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/pine_twig_nor.jpg", srgb = false)

        val firBarkDiff = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/fir_bark_diff.jpg", srgb = true)
        val firBarkNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/fir_bark_nor.jpg", srgb = false)
        val firTwigRgba = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/fir_twig_rgba.png", srgb = true)
        val firTwigNor = AssetTextureLoader.loadTexture2D(assets, engine, tracker, "textures/fir_twig_nor.jpg", srgb = false)

        try {
            val repeatSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.REPEAT
            ).apply {
                anisotropy = 4.0f
            }

            val detailSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.REPEAT
            ).apply {
                anisotropy = 2.0f
            }

            val clampSampler = TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.CLAMP_TO_EDGE
            )

            // 1. Photorealistic Track Asphalt + Curbs + Markings + Verge PBR
            val roadGlsl = """
                        void material(inout MaterialInputs material) {
                            vec2 roadUv = getUV0();
                            vec2 tileUv = vec2(roadUv.x * 2.4, roadUv.y * 2.4);
                            vec3 norSample = texture(materialParams_asphaltNor, tileUv).xyz * 2.0 - 1.0;
                            material.normal = normalize(vec3(norSample.xy * 0.85, norSample.z));
                            prepareMaterial(material);

                            vec3 diffSample = texture(materialParams_asphaltDiff, tileUv).rgb;
                            vec3 armSample = texture(materialParams_asphaltArm, tileUv).rgb;
                            vec4 vcol = getColor();

                            // vcol.a encodes surface zone:
                            // >= 0.85: asphalt deck
                            // 0.35..0.84: FIA concrete rumble curb
                            // < 0.35: gravel/meadow edge transition
                            float u = roadUv.x;
                            float vFract = fract(roadUv.y);

                            if (vcol.a >= 0.85) {
                                // Twin racing tire groove darkening & smoother specular rubber sheen
                                float dL = (u - 0.34) / 0.085;
                                float dR = (u - 0.66) / 0.085;
                                float gL = exp(-(dL * dL));
                                float gR = exp(-(dR * dR));
                                float tireGroove = max(gL, gR);

                                vec3 albedo = diffSample * vcol.rgb * (1.0 - 0.22 * tireGroove);
                                float rough = clamp(armSample.g * (0.94 - 0.20 * tireGroove), 0.38, 0.94);

                                // Crisp weathered FIA white edge lines & dashed centerline
                                float edgeL = smoothstep(0.028, 0.032, u) * (1.0 - smoothstep(0.054, 0.058, u));
                                float edgeR = smoothstep(0.942, 0.946, u) * (1.0 - smoothstep(0.968, 0.972, u));
                                float centerLine = smoothstep(0.491, 0.494, u) * (1.0 - smoothstep(0.506, 0.509, u))
                                    * step(0.14, vFract) * (1.0 - step(0.50, vFract));
                                float paintMask = clamp(max(max(edgeL, edgeR), centerLine), 0.0, 1.0);

                                // Micro-chipping from tarmac grain so lane lines look painted onto real asphalt
                                float grainBreak = smoothstep(0.08, 0.26, dot(diffSample, vec3(0.33)));
                                paintMask *= (0.72 + 0.28 * grainBreak);

                                vec3 paintCol = vec3(0.86, 0.88, 0.89);
                                material.baseColor.rgb = mix(albedo, paintCol, paintMask * 0.92);
                                material.roughness = mix(rough, 0.62, paintMask);
                                material.ambientOcclusion = armSample.r;
                                material.metallic = 0.0;
                                material.reflectance = 0.42;
                            } else if (vcol.a >= 0.35) {
                                // Painted concrete FIA rumble curb
                                float grain = 0.84 + 0.32 * dot(diffSample, vec3(0.33));
                                material.baseColor.rgb = vcol.rgb * grain;
                                material.roughness = clamp(0.68 + armSample.g * 0.20, 0.55, 0.92);
                                material.ambientOcclusion = armSample.r;
                                material.metallic = 0.0;
                                material.reflectance = 0.35;
                            } else {
                                // Gravel / grass shoulder verge blending seamlessly into valley terrain
                                vec3 verge = texture(materialParams_vergeDiff, tileUv * 1.4).rgb;
                                material.baseColor.rgb = verge * vcol.rgb;
                                material.roughness = 0.90;
                                material.ambientOcclusion = 0.88;
                                material.metallic = 0.0;
                                material.reflectance = 0.16;
                            }
                        }
            """.trimIndent()
            val roadMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "PhotorealAsphaltPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|asphaltDiff,asphaltNor,asphaltArm,vergeDiff|$roadGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("PhotorealAsphaltPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.UV0)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "asphaltDiff"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "asphaltNor"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "asphaltArm"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "vergeDiff"
                    )
                    .material(roadGlsl)
            }
            roadInstance = tracker.track(roadMat.createInstance()).apply {
                setParameter("asphaltDiff", asphaltDiff, repeatSampler)
                setParameter("asphaltNor", asphaltNor, repeatSampler)
                setParameter("asphaltArm", asphaltArm, repeatSampler)
                setParameter("vergeDiff", meadowDiff, repeatSampler)
            }

            // 2. Multi-Biome Photorealistic Alpine Valley & Mountain Terrain PBR
            // Vertex color channels: R = dirt/gravel verge, G = meadow grass blend, B = steep cliff rock, A = high snowline
            val terrainGlsl = """
                        void material(inout MaterialInputs material) {
                            vec2 uvNear = getUV0();
                            vec2 uvMacro = uvNear * 0.23 + vec2(0.37, 0.61);

                            vec3 nGrass = texture(materialParams_grassNor, uvNear).xyz * 2.0 - 1.0;
                            vec4 w = getColor();
                            float rockW = clamp(w.b, 0.0, 1.0);

                            // Skip expensive cliff rock reads on flat green valley floor pixels
                            vec3 nRock = vec3(0.0, 0.0, 1.0);
                            vec3 rockCol = vec3(0.32);
                            vec3 rockArmVal = vec3(0.85, 0.85, 0.0);
                            if (rockW > 0.01) {
                                vec2 rockUv = uvNear * 0.45;
                                nRock = texture(materialParams_rockNor, rockUv).xyz * 2.0 - 1.0;
                                rockCol = mix(
                                    texture(materialParams_rockDiff, rockUv).rgb,
                                    texture(materialParams_rockDiff, uvMacro * 0.5).rgb,
                                    0.4
                                );
                                rockArmVal = texture(materialParams_rockArm, rockUv).rgb;
                            }

                            vec3 blendedNor = normalize(mix(nGrass, nRock, rockW));
                            material.normal = normalize(vec3(blendedNor.xy * 0.78, blendedNor.z));
                            prepareMaterial(material);

                            vec3 gNear = texture(materialParams_grassDiff, uvNear).rgb;
                            vec3 gMacro = texture(materialParams_meadowDiff, uvMacro).rgb;
                            vec3 mNear = texture(materialParams_meadowDiff, uvNear * 0.8).rgb;

                            // Break up repetition via dual-frequency organic mix
                            vec3 meadowMix = mix(gNear * 0.92, mNear * 0.96, clamp(w.g, 0.0, 1.0));
                            meadowMix *= (0.78 + 0.44 * gMacro);

                            // Natural dry gravel/earth path near roadside runoff
                            vec3 gravelCol = mNear * vec3(0.95, 0.90, 0.82);
                            vec3 baseGround = mix(meadowMix, gravelCol, clamp(w.r, 0.0, 1.0));
                            vec3 surface = mix(baseGround, rockCol, rockW);

                            // High-altitude Alpine snow cap on peaks
                            float snowW = clamp(w.a, 0.0, 1.0);
                            vec3 snowCol = vec3(0.86, 0.89, 0.94);
                            surface = mix(surface, snowCol, snowW);

                            material.baseColor.rgb = surface;
                            float baseRough = mix(0.91, rockArmVal.g, rockW);
                            material.roughness = mix(baseRough, 0.76, snowW);
                            material.ambientOcclusion = mix(0.88, rockArmVal.r, rockW);
                            material.metallic = 0.0;
                            material.reflectance = mix(0.16, 0.34, snowW);
                        }
            """.trimIndent()
            val terrainMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "AlpineMultiBiomeTerrainPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|grassDiff,grassNor,meadowDiff,rockDiff,rockNor,rockArm|$terrainGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("AlpineMultiBiomeTerrainPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.UV0)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "grassDiff"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "grassNor"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "meadowDiff"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "rockDiff"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "rockNor"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "rockArm"
                    )
                    .material(terrainGlsl)
            }
            terrainInstance = tracker.track(terrainMat.createInstance()).apply {
                setParameter("grassDiff", grassDiff, repeatSampler)
                setParameter("grassNor", grassNor, repeatSampler)
                setParameter("meadowDiff", meadowDiff, repeatSampler)
                setParameter("rockDiff", rockDiff, repeatSampler)
                setParameter("rockNor", rockNor, repeatSampler)
                setParameter("rockArm", rockArm, repeatSampler)
            }

            // 3. Scanned Bark PBR Material (Pine & Fir)
            val barkGlsl = """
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
            """.trimIndent()
            val barkMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "AlpineBarkPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|barkDiff,barkNor|$barkGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("AlpineBarkPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.UV0)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "barkDiff"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "barkNor"
                    )
                    .material(barkGlsl)
            }
            pineBarkInstance = tracker.track(barkMat.createInstance()).apply {
                setParameter("barkDiff", pineBarkDiff, detailSampler)
                setParameter("barkNor", pineBarkNor, detailSampler)
            }
            firBarkInstance = tracker.track(barkMat.createInstance()).apply {
                setParameter("barkDiff", firBarkDiff, detailSampler)
                setParameter("barkNor", firBarkNor, detailSampler)
            }

            // 4. Real Photographic Alpha-Cutout Pine & Fir Needle Foliage PBR
            val maskedTwigGlsl = """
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
            """.trimIndent()
            val maskedTwigMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "AlpineNeedleFoliageMaskedPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|MASKED:0.40|DS|UV0,COLOR|twigRgba,twigNor|$maskedTwigGlsl"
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
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "twigRgba"
                    )
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "twigNor"
                    )
                    .material(maskedTwigGlsl)
            }
            pineFoliageInstance = tracker.track(maskedTwigMat.createInstance()).apply {
                setParameter("twigRgba", pineTwigRgba, clampSampler)
                setParameter("twigNor", pineTwigNor, clampSampler)
            }
            firFoliageInstance = tracker.track(maskedTwigMat.createInstance()).apply {
                setParameter("twigRgba", firTwigRgba, clampSampler)
                setParameter("twigNor", firTwigNor, clampSampler)
            }

            // 5. Fallback / Simple Vertex-Colored Matte Material (start line checkers & trim)
            val vertexColorGlsl = """
                        void material(inout MaterialInputs material) {
                            prepareMaterial(material);
                            material.baseColor.rgb = getColor().rgb;
                            material.roughness = 0.72;
                            material.metallic = 0.0;
                            material.reflectance = 0.25;
                        }
            """.trimIndent()
            val vertexColorMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "SimpleVertexLitPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|COLOR|$vertexColorGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("SimpleVertexLitPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .material(vertexColorGlsl)
            }
            foliageInstance = tracker.track(vertexColorMat.createInstance())

            // 6. Weathered Galvanized Metal & Vehicle Material
            val metalGlsl = """
                        void material(inout MaterialInputs material) {
                            prepareMaterial(material);
                            material.baseColor.rgb = getColor().rgb;
                            material.metallic = materialParams.metallicLevel;
                            material.roughness = materialParams.roughnessLevel;
                            material.reflectance = 0.55;
                        }
            """.trimIndent()
            val metalMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "MotorsportMetalPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|COLOR|metallicLevel,roughnessLevel|$metalGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("MotorsportMetalPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .uniformParameter(MaterialBuilder.UniformType.FLOAT, "metallicLevel")
                    .uniformParameter(MaterialBuilder.UniformType.FLOAT, "roughnessLevel")
                    .material(metalGlsl)
            }
            metalInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.78f)
                setParameter("roughnessLevel", 0.40f)
            }
            vehicleBodyInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.35f)
                setParameter("roughnessLevel", 0.24f)
            }
            vehicleTrimInstance = tracker.track(metalMat.createInstance()).apply {
                setParameter("metallicLevel", 0.1f)
                setParameter("roughnessLevel", 0.72f)
            }

            // 7. Signage & Brake Boards
            val signGlsl = """
                        void material(inout MaterialInputs material) {
                            prepareMaterial(material);
                            vec4 tex = texture(materialParams_signAtlas, getUV0());
                            material.baseColor.rgb = tex.rgb * getColor().rgb;
                            material.roughness = 0.42;
                            material.metallic = 0.08;
                        }
            """.trimIndent()
            val signMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "CircuitSignPBR",
                specSignature = "$SHADER_CACHE_SCHEMA|LIT|UV0,COLOR|signAtlas|$signGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("CircuitSignPBR")
                    .shading(MaterialBuilder.Shading.LIT)
                    .require(MaterialBuilder.VertexAttribute.UV0)
                    .require(MaterialBuilder.VertexAttribute.COLOR)
                    .samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D,
                        MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT,
                        "signAtlas"
                    )
                    .material(signGlsl)
            }
            signInstance = tracker.track(signMat.createInstance()).apply {
                setParameter("signAtlas", signAtlasTexture, clampSampler)
            }

            // 8. Emissive Start Gantry Lights
            val lightPodGlsl = """
                        void material(inout MaterialInputs material) {
                            prepareMaterial(material);
                            material.baseColor.rgb = materialParams.emissiveColor;
                        }
            """.trimIndent()
            val lightPodMat = loadOrCompileMaterial(
                engine = engine,
                tracker = tracker,
                materialName = "StartLightEmissive",
                specSignature = "$SHADER_CACHE_SCHEMA|UNLIT|emissiveColor|$lightPodGlsl"
            ) {
                MaterialBuilder()
                    .platform(MaterialBuilder.Platform.MOBILE)
                    .name("StartLightEmissive")
                    .shading(MaterialBuilder.Shading.UNLIT)
                    .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "emissiveColor")
                    .material(lightPodGlsl)
            }
            startLightRedInstance = tracker.track(lightPodMat.createInstance()).apply {
                setParameter("emissiveColor", 0.15f, 0.92f, 0.45f)
            }
        } finally {
            if (materialBuilderInitialized) {
                MaterialBuilder.shutdown()
            }
        }
    }

    private fun loadOrCompileMaterial(
        engine: Engine,
        tracker: FilamentResourceTracker,
        materialName: String,
        specSignature: String,
        createBuilder: () -> MaterialBuilder
    ): Material {
        val cachedBytes = cacheManager?.readCachedShaderBytes(materialName, specSignature)
        if (cachedBytes != null) {
            try {
                val cachedBuf = AssetCacheManager.toDirectNativeBuffer(cachedBytes)
                val cachedMat = Material.Builder().payload(cachedBuf, cachedBuf.remaining()).build(engine)
                return tracker.track(cachedMat)
            } catch (_: Throwable) {
                cacheManager.invalidateShader(materialName)
            }
        }

        ensureMaterialBuilderInit()
        val pkg = createBuilder().build()
        check(pkg.isValid) { "Failed to compile Filament material package: $materialName" }
        val buf = pkg.buffer
        if (cacheManager != null) {
            val dup = buf.duplicate()
            val rawBytes = ByteArray(dup.remaining())
            dup.get(rawBytes)
            cacheManager.writeCachedShaderBytes(materialName, specSignature, rawBytes)
        }
        val mat = Material.Builder().payload(buf, buf.remaining()).build(engine)
        return tracker.track(mat)
    }
}
