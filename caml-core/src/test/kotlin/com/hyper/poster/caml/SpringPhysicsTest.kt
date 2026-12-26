package com.hyper.poster.caml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpringPhysicsTest {

    @Test
    fun underdampedSpringConvergesSmoothly() {
        val spring = SpringScalar(initialValue = 0f, mass = 1f, stiffness = 240f, damping = 22f)
        spring.setTarget(1f)
        var frames = 0
        while (spring.step(1f / 120f) && frames < 500) {
            frames++
        }
        assertTrue("Expected spring to settle within 500 frames, took $frames", spring.isSettled)
        assertEquals(1f, spring.value, 0.001f)
    }

    @Test
    fun retargetingInheritsCurrentVelocityWithoutDiscontinuity() {
        val spring = SpringScalar(initialValue = -1f, mass = 1f, stiffness = 260f, damping = 26f)
        spring.setTarget(1f)
        repeat(12) { spring.step(1f / 120f) }
        val midValue = spring.value
        val midVelocity = spring.velocity
        assertTrue("Expected positive velocity mid-flight, got $midVelocity", midVelocity > 0.5f)

        // Reverse direction mid-flight (e.g. cancelled unlock gesture)
        spring.setTarget(0f)
        assertEquals(midValue, spring.value, 0.0001f)
        assertEquals(midVelocity, spring.velocity, 0.0001f)

        // First step after retarget should stay continuous, not jump instantaneously
        spring.step(1f / 120f)
        assertTrue("Unexpected discontinuity after retarget", kotlin.math.abs(spring.value - midValue) < 0.15f)
        assertFalse(spring.isSettled)
    }

    @Test
    fun sleepLockedTransitionsAreSlowerAndSmoothlyConverge() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
              <CALayer id="root" name="Root Layer" bounds="0 0 390 844" position="195 422">
                <sublayers>
                  <CALayer id="hero" name="Hero" bounds="0 0 390 844" position="195 422" opacity="1"/>
                </sublayers>
                <states>
                  <LKState name="Sleep">
                    <elements>
                      <LKStateSetValue targetId="hero" keyPath="position.y"><value value="300"/></LKStateSetValue>
                    </elements>
                  </LKState>
                  <LKState name="Locked">
                    <elements>
                      <LKStateSetValue targetId="hero" keyPath="position.y"><value value="400"/></LKStateSetValue>
                    </elements>
                  </LKState>
                  <LKState name="Unlock">
                    <elements>
                      <LKStateSetValue targetId="hero" keyPath="position.y"><value value="500"/></LKStateSetValue>
                    </elements>
                  </LKState>
                </states>
              </CALayer>
            </caml>
        """.trimIndent()
        val pkg = CamlParser.parse(xml.toByteArray(), File("."), "pace_test")
        val hero = pkg.allLayerIds["hero"]!!

        // Compare progress at t = 150ms (18 frames @ 120Hz): SLEEP -> LOCKED should be slower than LOCKED -> UNLOCK.
        val rtSleepToLock = CaPackageRuntime(pkg)
        rtSleepToLock.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
        rtSleepToLock.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = false)
        repeat(18) { rtSleepToLock.step(1f / 120f) }
        val sleepToLockProgress = (rtSleepToLock.property(hero, "position.y", hero.positionY) - 300f) / 100f

        val rtLockToUnlock = CaPackageRuntime(pkg)
        rtLockToUnlock.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
        rtLockToUnlock.setState(PosterState.UNLOCK, PosterAppearance.DARK, immediate = false)
        repeat(18) { rtLockToUnlock.step(1f / 120f) }
        val lockToUnlockProgress = (rtLockToUnlock.property(hero, "position.y", hero.positionY) - 400f) / 100f

        assertTrue(
            "Expected SLEEP -> LOCKED ($sleepToLockProgress) to be slower than LOCKED -> UNLOCK ($lockToUnlockProgress)",
            sleepToLockProgress < lockToUnlockProgress - 0.15f,
        )
        assertTrue("Expected SLEEP -> LOCKED still gliding at 150ms, got $sleepToLockProgress", sleepToLockProgress in 0.25f..0.65f)

        // Should converge smoothly within ~700ms (84 frames @ 120Hz)
        repeat(66) { rtSleepToLock.step(1f / 120f) }
        assertEquals(400f, rtSleepToLock.property(hero, "position.y", hero.positionY), 1.5f)

        // Direct SLEEP -> UNLOCK moves continuously without snapping to LOCKED on frame 1
        val rtDirect = CaPackageRuntime(pkg)
        rtDirect.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
        rtDirect.setState(PosterState.UNLOCK, PosterAppearance.DARK, immediate = false)
        rtDirect.step(1f / 120f)
        val firstFrameY = rtDirect.property(hero, "position.y", hero.positionY)
        assertTrue("SLEEP -> UNLOCK must start smoothly near SLEEP (300), not snap to LOCKED (400); got $firstFrameY", firstFrameY < 310f)
    }

    @Test
    fun timeOffsetAndTightGeometricMotionPreventEarlyForegroundSplit() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
              <CALayer id="root" name="Root Layer" bounds="0 0 390 844" position="195 422">
                <sublayers>
                  <CALayer id="scrub" name="Scrub" bounds="0 0 390 844" position="195 422" speed="0" timeOffset="0"/>
                </sublayers>
                <states>
                  <LKState name="Sleep">
                    <elements>
                      <LKStateSetValue targetId="scrub" keyPath="timeOffset"><value value="0.0"/></LKStateSetValue>
                    </elements>
                  </LKState>
                  <LKState name="Locked">
                    <elements>
                      <LKStateSetValue targetId="scrub" keyPath="timeOffset"><value value="1.0"/></LKStateSetValue>
                    </elements>
                  </LKState>
                </states>
              </CALayer>
            </caml>
        """.trimIndent()
        val pkg = CamlParser.parse(xml.toByteArray(), File("."), "timeoffset_motion_test")
        val rt = CaPackageRuntime(pkg)
        rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
        assertFalse("Settled SLEEP should report no significant motion", rt.hasSignificantGeometricMotion())

        rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = false)
        repeat(12) { rt.step(1f / 120f) }
        assertTrue(
            "Mid-flight timeOffset transition must report significant motion to prevent dual-surface ghosting",
            rt.hasSignificantGeometricMotion(),
        )

        repeat(240) { rt.step(1f / 120f) }
        assertFalse(
            "Settled timeOffset transition should release foreground split lock",
            rt.hasSignificantGeometricMotion(),
        )
    }

    @Test
    fun detectMirroredFloatingNodeIdsDistinguishesDuplicateAndUniqueCutouts() {
        val tempRoot = java.nio.file.Files.createTempDirectory("hp_mirror_test").toFile()
        try {
            val bgDir = File(tempRoot, "Background.ca").apply { File(this, "assets").mkdirs() }
            val fgDir = File(tempRoot, "Floating.ca").apply { File(this, "assets").mkdirs() }
            val sameBytes = ByteArray(128) { it.toByte() }
            File(bgDir, "assets/cutout_dark.png").writeBytes(sameBytes)
            File(fgDir, "assets/cutout_dark.png").writeBytes(sameBytes)
            File(bgDir, "assets/bg_base.png").writeBytes(ByteArray(256))

            val bgXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
                  <CALayer id="__capRootLayer__" name="Root Layer" bounds="0 0 390 844" position="195 422">
                    <sublayers>
                      <CALayer id="bg_parent" name="Dark Group" bounds="0 0 390 844" position="195 422">
                        <contents><CGImage src="assets/bg_base.png"/></contents>
                        <sublayers>
                          <CALayer id="bg_cutout" name="Cutout" bounds="0 0 390 844" position="195 422">
                            <contents><CGImage src="assets/cutout_dark.png"/></contents>
                          </CALayer>
                        </sublayers>
                      </CALayer>
                    </sublayers>
                  </CALayer>
                </caml>
            """.trimIndent()
            val fgMirrorXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
                  <CALayer id="__capRootLayer__" name="Root Layer" bounds="0 0 390 844" position="195 422">
                    <sublayers>
                      <CALayer id="fg_cutout" name="Cutout Copy" bounds="0 0 390 844" position="195 422">
                        <contents><CGImage src="assets/cutout_dark.png"/></contents>
                      </CALayer>
                    </sublayers>
                  </CALayer>
                </caml>
            """.trimIndent()

            val bgPkg = CamlParser.parse(bgXml.toByteArray(), bgDir, "Background")
            val fgMirrorPkg = CamlParser.parse(fgMirrorXml.toByteArray(), fgDir, "Floating")
            val mirrored = detectMirroredFloatingNodeIds(listOf(bgPkg), listOf(fgMirrorPkg))
            assertEquals(setOf("bg_cutout"), mirrored[bgPkg])

            // Unique foreground asset (e.g. Arm.HEIC / floating_ribbon.png) must NOT match
            File(fgDir, "assets/unique_ribbon.png").writeBytes(ByteArray(64))
            val fgUniqueXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
                  <CALayer id="__capRootLayer__" name="Root Layer" bounds="0 0 390 844" position="195 422">
                    <sublayers>
                      <CALayer id="fg_ribbon" name="Ribbon" bounds="0 0 390 844" position="195 422">
                        <contents><CGImage src="assets/unique_ribbon.png"/></contents>
                      </CALayer>
                    </sublayers>
                  </CALayer>
                </caml>
            """.trimIndent()
            val fgUniquePkg = CamlParser.parse(fgUniqueXml.toByteArray(), fgDir, "FloatingUnique")
            assertTrue(
                "Unique Floating asset should keep independent dual-layer rendering",
                detectMirroredFloatingNodeIds(listOf(bgPkg), listOf(fgUniquePkg)).isEmpty(),
            )

            // Same filename but different file size on disk must NOT match
            File(fgDir, "assets/cutout_dark.png").writeBytes(ByteArray(200))
            assertTrue(
                "Different file size with same filename must not falsely match as mirrored cutout",
                detectMirroredFloatingNodeIds(listOf(bgPkg), listOf(fgMirrorPkg)).isEmpty(),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun builtinIos26TendiesHaveCleanSixStateIsolationAndMirroredDepth() {
        val assetsDir = File("../app/src/main/assets/builtin_posters")
        if (!assetsDir.isDirectory) return
        val tempRoot = java.nio.file.Files.createTempDirectory("hp_ios26_verify").toFile()
        try {
            for (fileName in listOf("ios26_sky.tendies", "ios26_light_ring.tendies")) {
                val tendiesFile = File(assetsDir, fileName)
                assertTrue("Expected $fileName to exist", tendiesFile.isFile)
                val bundle = tendiesFile.inputStream().use {
                    TendiesImporter.importTendiesStream(it, fileName, tempRoot, forcedId = fileName.removeSuffix(".tendies"))
                }
                assertTrue("$fileName should keep dual-layer clock depth", bundle.hasDualLayerDepth)
                assertTrue("$fileName should be appearanceAware", bundle.appearanceAware)
                assertTrue("$fileName should match mirrored floating cutout", bundle.mirroredFloatingBgNodeIds.isNotEmpty())

                val bg = bundle.backgroundPkg!!
                val bgRt = CaPackageRuntime(bg)
                for (state in PosterState.entries) {
                    bgRt.setState(state, PosterAppearance.LIGHT, immediate = true)
                    for ((id, layer) in bg.allLayerIds) {
                        if (id.endsWith("_dark")) {
                            assertEquals("$fileName $state Light must hide $id", 0f, bgRt.property(layer, "opacity", layer.opacity), 0.001f)
                        } else if (id.endsWith("_light")) {
                            assertEquals("$fileName $state Light must show $id", 1f, bgRt.property(layer, "opacity", layer.opacity), 0.001f)
                        }
                    }
                    bgRt.setState(state, PosterAppearance.DARK, immediate = true)
                    for ((id, layer) in bg.allLayerIds) {
                        if (id.endsWith("_light")) {
                            assertEquals("$fileName $state Dark must hide $id", 0f, bgRt.property(layer, "opacity", layer.opacity), 0.001f)
                        } else if (id.endsWith("_dark")) {
                            assertEquals("$fileName $state Dark must show $id", 1f, bgRt.property(layer, "opacity", layer.opacity), 0.001f)
                        }
                    }
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
