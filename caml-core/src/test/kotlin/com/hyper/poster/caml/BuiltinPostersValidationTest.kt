package com.hyper.poster.caml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BuiltinPostersValidationTest {

    private val builtinDir = File("../app/src/main/assets/builtin_posters").canonicalFile

    @Test
    fun allBundledOfficialPostersImportAndTransitionCleanly() {
        assertTrue("Built-in assets dir missing: ${builtinDir.path}", builtinDir.isDirectory)
        val tendiesFiles = builtinDir.listFiles { f -> f.isFile && f.name.endsWith(".tendies") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertEquals("Expected 15 built-in official .tendies packages", 15, tendiesFiles.size)

        val tempRoot = Files.createTempDirectory("hp_builtin_verify").toFile()
        try {
            for (file in tendiesFiles) {
                val id = file.nameWithoutExtension
                val bundle = file.inputStream().use { stream ->
                    TendiesImporter.importTendiesStream(stream, file.name, tempRoot, forcedId = id)
                }
                val bgPkgs = bundle.effectiveBackgroundPackages
                assertTrue("$id must have visual content", bgPkgs.any { it.hasVisualContent })

                val appearances = if (bundle.appearanceAware) {
                    listOf(PosterAppearance.LIGHT, PosterAppearance.DARK)
                } else {
                    listOf(PosterAppearance.DARK)
                }
                for (pkg in bgPkgs + bundle.effectiveFloatingPackages) {
                    val rt = CaPackageRuntime(pkg)
                    for (app in appearances) {
                        rt.setState(PosterState.SLEEP, app, immediate = true)
                        rt.setState(PosterState.LOCKED, app, immediate = false)
                        repeat(60) { rt.step(1f / 120f) }
                        rt.scrubUnlockRatio(0.5f, app)
                        rt.setState(PosterState.UNLOCK, app, immediate = false)
                        repeat(60) { rt.step(1f / 120f) }
                    }
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun ios26RestoredWallpapersSupport6StateAppearanceAndDualLayerDepth() {
        val tempRoot = Files.createTempDirectory("hp_ios26_verify").toFile()
        try {
            for (name in listOf("ios26_sky.tendies", "ios26_light_ring.tendies")) {
                val file = File(builtinDir, name)
                assertTrue("Missing restored iOS 26 wallpaper: $name", file.isFile)
                val bundle = file.inputStream().use {
                    TendiesImporter.importTendiesStream(it, file.name, tempRoot, forcedId = file.nameWithoutExtension)
                }
                assertTrue("$name must be appearance-aware (Light/Dark 6-state)", bundle.appearanceAware)
                assertTrue("$name must have dual-layer clock depth", bundle.hasDualLayerDepth)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun ios27CelosiaDefaultSupports6StateLightDarkAndSleepLayers() {
        val file = File(builtinDir, "ios27_celosia_default.tendies")
        assertTrue("Missing iOS 27 Celosia default wallpaper", file.isFile)
        val tempRoot = Files.createTempDirectory("hp_ios27_verify").toFile()
        try {
            val bundle = file.inputStream().use {
                TendiesImporter.importTendiesStream(it, file.name, tempRoot, forcedId = "ios27_default")
            }
            assertTrue("iOS 27 Celosia must be appearance-aware", bundle.appearanceAware)
            val bg = bundle.backgroundPkg
            assertNotNull("Expected background package", bg)
            val rt = CaPackageRuntime(bg!!)
            val lightLayer = bg.allLayerIds["layer_light"]!!
            val darkLayer = bg.allLayerIds["layer_dark"]!!
            val sleepLightLayer = bg.allLayerIds["layer_sleep_light"]!!
            val sleepDarkLayer = bg.allLayerIds["layer_sleep_dark"]!!

            rt.setState(PosterState.LOCKED, PosterAppearance.LIGHT, immediate = true)
            assertEquals(1f, rt.property(lightLayer, "opacity", lightLayer.opacity), 0.01f)
            assertEquals(0f, rt.property(darkLayer, "opacity", darkLayer.opacity), 0.01f)

            rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            assertEquals(0f, rt.property(lightLayer, "opacity", lightLayer.opacity), 0.01f)
            assertEquals(1f, rt.property(darkLayer, "opacity", darkLayer.opacity), 0.01f)

            rt.setState(PosterState.SLEEP, PosterAppearance.LIGHT, immediate = true)
            assertEquals(1f, rt.property(sleepLightLayer, "opacity", sleepLightLayer.opacity), 0.01f)

            rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            assertEquals(1f, rt.property(sleepDarkLayer, "opacity", sleepDarkLayer.opacity), 0.01f)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun ios15To18SystemWallpapersImportAndTransitionCorrectly() {
        val tempRoot = Files.createTempDirectory("hp_ios15_18_verify").toFile()
        try {
            // iOS 18 (4 official colors, 6-state Light/Dark) + iOS 15 (WWDC 2021, 6-state Light/Dark)
            val sixStateSingleLayer = listOf(
                "ios18_azure.tendies",
                "ios18_purple.tendies",
                "ios18_pink.tendies",
                "ios18_yellow.tendies",
                "ios15_default.tendies",
            )
            for (name in sixStateSingleLayer) {
                val file = File(builtinDir, name)
                assertTrue("Missing built-in wallpaper: $name", file.isFile)
                val bundle = file.inputStream().use {
                    TendiesImporter.importTendiesStream(it, file.name, tempRoot, forcedId = file.nameWithoutExtension)
                }
                assertTrue("$name must be appearance-aware", bundle.appearanceAware)
                val bg = bundle.backgroundPkg
                assertNotNull("$name must have background package", bg)
                val rt = CaPackageRuntime(bg!!)
                val lightLayer = bg.allLayerIds["layer_light"]!!
                val darkLayer = bg.allLayerIds["layer_dark"]!!

                rt.setState(PosterState.LOCKED, PosterAppearance.LIGHT, immediate = true)
                assertEquals(1f, rt.property(lightLayer, "opacity", lightLayer.opacity), 0.01f)
                assertEquals(0f, rt.property(darkLayer, "opacity", darkLayer.opacity), 0.01f)

                rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
                assertEquals(0f, rt.property(lightLayer, "opacity", lightLayer.opacity), 0.01f)
                assertEquals(1f, rt.property(darkLayer, "opacity", darkLayer.opacity), 0.01f)

                rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
                assertEquals(0.72f, rt.property(darkLayer, "opacity", darkLayer.opacity), 0.01f)
            }

            // iOS 17 official Apple CAML: 6-state PortraitUp Light/Dark + dual-layer clock depth
            val ios17File = File(builtinDir, "ios17_default.tendies")
            assertTrue("Missing ios17_default.tendies", ios17File.isFile)
            val ios17Bundle = ios17File.inputStream().use {
                TendiesImporter.importTendiesStream(it, ios17File.name, tempRoot, forcedId = "ios17_default")
            }
            assertTrue("iOS 17 must be appearance-aware", ios17Bundle.appearanceAware)
            assertTrue("iOS 17 must have dual-layer clock depth", ios17Bundle.hasDualLayerDepth)
            val bg17 = ios17Bundle.backgroundPkg!!
            val rt17 = CaPackageRuntime(bg17)
            assertEquals("Lock PortraitUp Light", rt17.resolveStateName(PosterState.LOCKED, PosterAppearance.LIGHT))
            assertEquals("Lock PortraitUp Dark", rt17.resolveStateName(PosterState.LOCKED, PosterAppearance.DARK))
            assertEquals("Sleep PortraitUp Dark", rt17.resolveStateName(PosterState.SLEEP, PosterAppearance.DARK))
            assertEquals("Home PortraitUp Light", rt17.resolveStateName(PosterState.UNLOCK, PosterAppearance.LIGHT))
            val bg17Layer = bg17.allLayerIds["#1"]!!
            rt17.setState(PosterState.LOCKED, PosterAppearance.LIGHT, immediate = true)
            assertTrue("iOS 17 Light state must use Light background", rt17.imageSrc(bg17Layer)?.contains("Light", ignoreCase = true) == true)
            rt17.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            assertTrue("iOS 17 Dark state must use Dark background", rt17.imageSrc(bg17Layer)?.contains("Dark", ignoreCase = true) == true)
            // Verify Apple's sentinel damping=10000 spring is normalized so Lock -> Home animates responsively (~0.5s)
            val homeShift17 = bg17.allLayerIds["#4"]!!
            assertEquals(0f, rt17.property(homeShift17, "transform.translation.y", homeShift17.translateY), 0.5f)
            rt17.setState(PosterState.UNLOCK, PosterAppearance.DARK, immediate = false)
            repeat(60) { rt17.step(1f / 120f) } // 0.5s elapsed
            val movedY = rt17.property(homeShift17, "transform.translation.y", homeShift17.translateY)
            assertTrue("iOS 17 Lock->Home must animate responsively (expected >240px after 0.5s, got $movedY)", movedY > 240f)

            // iOS 16 official Apple CAML (WWDC 2022): 3-state + dual-layer clock depth + colorMatrix/sublayerTransform
            val ios16File = File(builtinDir, "ios16_default.tendies")
            assertTrue("Missing ios16_default.tendies", ios16File.isFile)
            val ios16Bundle = ios16File.inputStream().use {
                TendiesImporter.importTendiesStream(it, ios16File.name, tempRoot, forcedId = "ios16_default")
            }
            assertTrue("iOS 16 must have dual-layer clock depth", ios16Bundle.hasDualLayerDepth)
            assertNotNull("iOS 16 must have backgroundPkg", ios16Bundle.backgroundPkg)
            assertNotNull("iOS 16 must have floatingPkg", ios16Bundle.floatingPkg)
            val bg16 = ios16Bundle.backgroundPkg!!
            val rt16 = CaPackageRuntime(bg16)
            val overallScale16 = bg16.allLayerIds["#4"]!!
            val subtransform16 = bg16.allLayerIds["#6"]!!
            val rootBg16 = bg16.allLayerIds["Background"]!!
            rt16.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            assertEquals(null, rt16.colorMatrix(overallScale16))
            assertEquals(null, rt16.colorMatrix(rootBg16))
            assertEquals(1f, rt16.property(subtransform16, "sublayerTransform.scale.xy", subtransform16.sublayerScaleX), 0.01f)
            rt16.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            assertNotNull("iOS 16 Sleep must activate dimming colorMatrix on #4", rt16.colorMatrix(overallScale16))
            assertEquals("Background has no colorMatrix filter so must stay null", null, rt16.colorMatrix(rootBg16))
            assertEquals(1.7f, rt16.property(subtransform16, "sublayerTransform.scale.xy", subtransform16.sublayerScaleX), 0.01f)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun iphone16ProDesertUsesUnifiedMultiLayerOrbsAndIphone17ProAllColorsFlowCleanly() {
        val tempRoot = Files.createTempDirectory("hp_16_17_pro_verify").toFile()
        try {
            // 1. iPhone 16 Pro Desert Titanium: unified 5-layer orb/lens morph across Sleep/Locked/Unlock
            val desertFile = File(builtinDir, "iphone_16_pro_desert.tendies")
            val desertBundle = desertFile.inputStream().use {
                TendiesImporter.importTendiesStream(it, desertFile.name, tempRoot, forcedId = "desert")
            }
            val desertBg = desertBundle.backgroundPkg!!
            val desertImgs = desertBg.allLayerIds.values.mapNotNull { it.imageSrc }.toSet()
            assertTrue("Desert Titanium must use unified 5-layer assets, got $desertImgs", desertImgs.size == 5)
            val desertRt = CaPackageRuntime(desertBg)
            val topOrb = desertBg.allLayerIds["jjro9o6wukmmiro7i2n"]!!
            desertRt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            val sleepY = desertRt.property(topOrb, "position.y", topOrb.positionY)
            desertRt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            val lockY = desertRt.property(topOrb, "position.y", topOrb.positionY)
            desertRt.setState(PosterState.UNLOCK, PosterAppearance.DARK, immediate = true)
            val unlockY = desertRt.property(topOrb, "position.y", topOrb.positionY)
            assertTrue("Desert Titanium orbs must animate across Sleep/Locked/Unlock", sleepY != lockY && lockY != unlockY)

            // 2. Native AGSL iPhone 17 Pro 1320x2868 official renders + smooth liquid flow & relief normal maps
            val native17ProDir = File("../app/src/main/assets/native_scenes/iphone17pro").canonicalFile
            assertTrue("Missing native 17 Pro asset dir", native17ProDir.isDirectory)
            val flowFile = File(native17ProDir, "mercury_flow.png")
            val normalFile = File(native17ProDir, "mercury_normal.png")
            assertTrue("Missing shared flow field mercury_flow.png", flowFile.isFile && flowFile.length() > 50_000L)
            assertTrue("Missing shared relief normal mercury_normal.png", normalFile.isFile && normalFile.length() > 100_000L)
            for (color in listOf("blue", "orange", "silver")) {
                val cDir = File(native17ProDir, color)
                val homeFile = File(cDir, "home.jpg")
                val outerFile = File(cDir, "outer.jpg")
                assertTrue("Missing $color/home.jpg", homeFile.isFile && homeFile.length() > 100_000L)
                assertTrue("Missing $color/outer.jpg", outerFile.isFile && outerFile.length() > 100_000L)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun legacyLowResPrideTendiesAreRemoved() {
        val legacyNames = listOf(
            "ios_pride_2022_threads.tendies",
            "ios_pride_2023_celebration.tendies",
            "ios_pride_2024_radiance.tendies",
            "ios_pride_2025_harmony.tendies",
            "ios_pride_2026_luminance.tendies",
        )
        for (name in legacyNames) {
            assertTrue("Legacy Pride tendies should be removed: $name", !File(builtinDir, name).exists())
        }
    }
}
