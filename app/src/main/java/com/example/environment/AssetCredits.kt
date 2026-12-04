package com.example.environment

/**
 * Verified internal & display registry of all external 3D models, PBR textures, and HDRI sky
 * assets bundled in Racing Legends.
 *
 * Includes CC0 1.0 Poly Haven environment assets and CC BY 4.0 player vehicle attribution.
 */
data class AssetCreditEntry(
    val id: String,
    val title: String,
    val category: String,
    val creator: String,
    val sourceUrl: String,
    val licenseName: String,
    val modifications: String,
    val bundledFiles: List<String>
)

object AssetCredits {

    const val CCBY_4_0_SUMMARY =
        "Creative Commons Attribution 4.0 International (CC BY 4.0): You are free to share and " +
            "adapt the material for any purpose, even commercially, under the condition that " +
            "appropriate credit is given, a link to the license is provided, and any changes " +
            "made are indicated. Full license text: https://creativecommons.org/licenses/by/4.0/legalcode"

    const val CC0_SUMMARY =
        "CC0 1.0 Universal (CC0 1.0) Public Domain Dedication: The person who associated a work " +
            "with this deed has dedicated the work to the public domain by waiving all of his or " +
            "her rights to the work worldwide under copyright law, including all related and " +
            "neighboring rights, to the extent allowed by law. You can copy, modify, distribute, " +
            "and perform the work, even for commercial purposes, all without asking permission. " +
            "Full legal text: https://creativecommons.org/publicdomain/zero/1.0/legalcode"

    val entries: List<AssetCreditEntry> = listOf(
        AssetCreditEntry(
            id = "lamborghini_sian_fkp_37",
            title = "2020 Lamborghini Sián FKP 37 [Texture Reupload]",
            category = "Hero Vehicle 3D Model (GLB)",
            creator = "Hari Prasath R",
            sourceUrl = "http://creativecommons.org/licenses/by/4.0/",
            licenseName = "CC BY 4.0",
            modifications = "Oriented from Z-up/-Y-forward to Y-up/+Z-forward vehicle space with dynamic wheel, caliper, spoiler, steering wheel, and brake/reverse light animations.",
            bundledFiles = listOf("vehicles/lamborghini_sian_fkp37.glb")
        ),
        AssetCreditEntry(
            id = "asphalt_track",
            title = "Asphalt Track",
            category = "PBR Texture",
            creator = "Dimitrios Savva",
            sourceUrl = "https://polyhaven.com/a/asphalt_track",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Resized diffuse, normal, and ARM maps for mobile GPU sampling.",
            bundledFiles = listOf(
                "textures/asphalt_diff.jpg",
                "textures/asphalt_nor.jpg",
                "textures/asphalt_arm.jpg"
            )
        ),
        AssetCreditEntry(
            id = "grass_path_2",
            title = "Grass Path 2",
            category = "PBR Texture",
            creator = "Rob Tuytel",
            sourceUrl = "https://polyhaven.com/a/grass_path_2",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Resized diffuse, normal, and ARM maps for mobile terrain splatting.",
            bundledFiles = listOf(
                "textures/grass_diff.jpg",
                "textures/grass_nor.jpg",
                "textures/grass_arm.jpg"
            )
        ),
        AssetCreditEntry(
            id = "aerial_grass_rock",
            title = "Aerial Grass Rock",
            category = "PBR Texture",
            creator = "Rob Tuytel",
            sourceUrl = "https://polyhaven.com/a/aerial_grass_rock",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Resized diffuse, normal, and ARM maps for meadow and verge blending.",
            bundledFiles = listOf(
                "textures/meadow_diff.jpg",
                "textures/meadow_nor.jpg",
                "textures/meadow_arm.jpg"
            )
        ),
        AssetCreditEntry(
            id = "rock_face_03",
            title = "Rock Face 03",
            category = "PBR Texture",
            creator = "Dario Barresi, Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/rock_face_03",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Resized diffuse, normal, and ARM maps for mountain cliff faces.",
            bundledFiles = listOf(
                "textures/rock_diff.jpg",
                "textures/rock_nor.jpg",
                "textures/rock_arm.jpg"
            )
        ),
        AssetCreditEntry(
            id = "pine_tree_01",
            title = "Pine Tree 01",
            category = "PBR Foliage & Bark",
            creator = "Rob Tuytel, Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/pine_tree_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Extracted bark diffuse/normal and merged twig diffuse + alpha mask into RGBA PNG for mobile bough cards.",
            bundledFiles = listOf(
                "textures/pine_bark_diff.jpg",
                "textures/pine_bark_nor.jpg",
                "textures/pine_twig_rgba.png",
                "textures/pine_twig_nor.jpg"
            )
        ),
        AssetCreditEntry(
            id = "fir_tree_01",
            title = "Fir Tree 01",
            category = "PBR Foliage & Bark",
            creator = "Rob Tuytel, Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/fir_tree_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Extracted bark diffuse/normal and merged twig diffuse + alpha mask into RGBA PNG for mobile bough cards.",
            bundledFiles = listOf(
                "textures/fir_bark_diff.jpg",
                "textures/fir_bark_nor.jpg",
                "textures/fir_twig_rgba.png",
                "textures/fir_twig_nor.jpg"
            )
        ),
        AssetCreditEntry(
            id = "kloofendal_48d_partly_cloudy_puresky",
            title = "Kloofendal 48d Partly Cloudy (Pure Sky)",
            category = "HDRI Sky & IBL",
            creator = "Greg Zaal, Jarod Guest",
            sourceUrl = "https://polyhaven.com/a/kloofendal_48d_partly_cloudy_puresky",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Converted 1K equirectangular HDRI into a 128x128x6 RGBA8 cubemap binary for skybox and IBL reflections.",
            bundledFiles = listOf("textures/alpine_sky_128.bin")
        ),
        AssetCreditEntry(
            id = "shrub_02",
            title = "Shrub 02",
            category = "3D Model (GLB)",
            creator = "Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/shrub_02",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/shrub_02.glb")
        ),
        AssetCreditEntry(
            id = "shrub_03",
            title = "Shrub 03",
            category = "3D Model (GLB)",
            creator = "Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/shrub_03",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/shrub_03.glb")
        ),
        AssetCreditEntry(
            id = "fern_02",
            title = "Fern 02",
            category = "3D Model (GLB)",
            creator = "Rob Tuytel, Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/fern_02",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/fern_02.glb")
        ),
        AssetCreditEntry(
            id = "grass_medium_02",
            title = "Grass Medium 02",
            category = "3D Model (GLB)",
            creator = "Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/grass_medium_02",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/grass_medium_02.glb")
        ),
        AssetCreditEntry(
            id = "rock_moss_set_01",
            title = "Rock Moss Set 01",
            category = "3D Model (GLB)",
            creator = "Kless Gyzen",
            sourceUrl = "https://polyhaven.com/a/rock_moss_set_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/rock_moss_set_01.glb")
        ),
        AssetCreditEntry(
            id = "rock_07",
            title = "Rock 07",
            category = "3D Model (GLB)",
            creator = "Jenelle van Heerden",
            sourceUrl = "https://polyhaven.com/a/rock_07",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/rock_07.glb")
        ),
        AssetCreditEntry(
            id = "boulder_01",
            title = "Boulder 01",
            category = "3D Model (GLB)",
            creator = "Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/boulder_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/boulder_01.glb")
        ),
        AssetCreditEntry(
            id = "mountainside",
            title = "Mountainside",
            category = "3D Model (GLB)",
            creator = "Dario Barresi, Rico Cilliers",
            sourceUrl = "https://polyhaven.com/a/mountainside",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/mountainside.glb")
        ),
        AssetCreditEntry(
            id = "concrete_road_barrier",
            title = "Concrete Road Barrier",
            category = "3D Model (GLB)",
            creator = "Amal Kumar",
            sourceUrl = "https://polyhaven.com/a/concrete_road_barrier",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/concrete_road_barrier.glb")
        ),
        AssetCreditEntry(
            id = "modular_chainlink_fence",
            title = "Modular Chainlink Fence",
            category = "3D Model (GLB)",
            creator = "James Ray Cock, Amal Kumar",
            sourceUrl = "https://polyhaven.com/a/modular_chainlink_fence",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/modular_chainlink_fence.glb")
        ),
        AssetCreditEntry(
            id = "street_lamp_01",
            title = "Street Lamp 01",
            category = "3D Model (GLB)",
            creator = "Josh Dean",
            sourceUrl = "https://polyhaven.com/a/street_lamp_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/street_lamp_01.glb")
        ),
        AssetCreditEntry(
            id = "tree_stump_01",
            title = "Tree Stump 01",
            category = "3D Model (GLB)",
            creator = "Rob Tuytel",
            sourceUrl = "https://polyhaven.com/a/tree_stump_01",
            licenseName = "CC0 1.0 Universal (Public Domain)",
            modifications = "Packed into self-contained binary GLB with mobile-resized embedded textures.",
            bundledFiles = listOf("models/tree_stump_01.glb")
        )
    )
}
