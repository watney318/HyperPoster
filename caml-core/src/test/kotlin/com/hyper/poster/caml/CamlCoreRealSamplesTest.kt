package com.hyper.poster.caml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CamlCoreRealSamplesTest {

    private val samplesRoot = File("D:/develop/project/Hyperos/iOSWallpaperResearch/samples")

    @Test
    fun importsAndSimulatesRealA7X6StateDualLayerTendies() {
        val tendies = File(samplesRoot, "A7X_dark_and_light_wallpaper.tendies")
        assumeTrue("Local sample missing: ${tendies.path}", tendies.isFile)

        val tempDir = Files.createTempDirectory("hp_test_a7x").toFile()
        try {
            val bundle = tendies.inputStream().use {
                TendiesImporter.importTendiesStream(it, tendies.name, tempDir, forcedId = "a7x")
            }

            assertEquals(PosterEngineType.LAYERED_ANIMATION, bundle.engineType)
            assertTrue("A7X must be appearance-aware (6 states)", bundle.appearanceAware)
            assertTrue("A7X must be detected as genuine dual-layer depth wallpaper", bundle.hasDualLayerDepth)
            assertNotNull(bundle.backgroundPkg)
            assertNotNull(bundle.floatingPkg)
            assertTrue("A7X floating package has continuous flapping animations", bundle.floatingPkg!!.hasContinuousAnimations)

            // Verify 6 states parsed and Light/Dark switch crossfades background images
            val bgRt = CaPackageRuntime(bundle.backgroundPkg!!)
            bgRt.setState(PosterState.LOCKED, PosterAppearance.LIGHT, immediate = true)
            val lightBgLayer = bundle.backgroundPkg!!.allLayerIds["nv1hpo68jrdmkyjamao"]!!
            val darkBgLayer = bundle.backgroundPkg!!.allLayerIds["xycjfc9j6emkykhy4q"]!!
            assertEquals(1f, bgRt.property(lightBgLayer, "opacity", lightBgLayer.opacity), 0.01f)
            assertEquals(0f, bgRt.property(darkBgLayer, "opacity", darkBgLayer.opacity), 0.01f)

            bgRt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = false)
            repeat(180) { bgRt.step(1f / 120f) }
            assertEquals(0f, bgRt.property(lightBgLayer, "opacity", lightBgLayer.opacity), 0.02f)
            assertEquals(1f, bgRt.property(darkBgLayer, "opacity", darkBgLayer.opacity), 0.02f)

            // Verify Floating character scrubs smoothly between Locked (505) and Unlock (622)
            val flRt = CaPackageRuntime(bundle.floatingPkg!!)
            flRt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            val darkChar = bundle.floatingPkg!!.allLayerIds["quzlenglhtmkwnowfo"]!!
            assertEquals(505f, flRt.property(darkChar, "position.y", darkChar.positionY), 0.1f)

            flRt.scrubUnlockRatio(0.5f, PosterAppearance.DARK)
            assertEquals(563.5f, flRt.property(darkChar, "position.y", darkChar.positionY), 0.5f)

            // Verify SLEEP (AOD) freezes continuous keyframe animations once settled
            flRt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            assertFalse("SLEEP state must freeze continuous animations when settled", flRt.step(1f / 60f))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun importsAndSimulatesReal18IosAndAirAodTendies() {
        val ios18 = File(samplesRoot, "18_ios.tendies")
        val airAod = File(samplesRoot, "iPhone_Air_Violet_AOD.tendies")
        assumeTrue("Local samples missing", ios18.isFile && airAod.isFile)

        val tempDir = Files.createTempDirectory("hp_test_samples").toFile()
        try {
            val b18 = ios18.inputStream().use {
                TendiesImporter.importTendiesStream(it, ios18.name, tempDir, forcedId = "ios18")
            }
            // Background.ca is empty in 18_ios.tendies -> should route Floating to background!
            assertFalse("18_ios has empty Background.ca so must not occlude full lockscreen clock", b18.hasDualLayerDepth)
            assertTrue(b18.effectiveBackgroundPackages.any { it.hasVisualContent })

            val bAir = airAod.inputStream().use {
                TendiesImporter.importTendiesStream(it, airAod.name, tempDir, forcedId = "air")
            }
            assertFalse(bAir.hasDualLayerDepth)
            val flPkg = bAir.floatingPkg!!
            val rt = CaPackageRuntime(flPkg)
            val mainImg = flPkg.allLayerIds["keogwmrjfigmj1x1ryd"]!!

            rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            assertEquals(0f, rt.property(mainImg, "opacity", mainImg.opacity), 0.01f)

            rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = false)
            repeat(180) { rt.step(1f / 120f) }
            assertEquals(1f, rt.property(mainImg, "opacity", mainImg.opacity), 0.02f)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
