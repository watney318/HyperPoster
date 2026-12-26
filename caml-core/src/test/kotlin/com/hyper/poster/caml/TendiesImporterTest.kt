package com.hyper.poster.caml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TendiesImporterTest {

    @Test
    fun importsRealDefaultsTendiesWithExtDescriptorAndExtractsClownfish() {
        val defaultsFile = File("D:/uuremotecontrol/GameViewer/Download/Defaults.tendies")
        assumeTrue("Local Defaults.tendies missing: ${defaultsFile.path}", defaultsFile.isFile)

        val tempRoot = Files.createTempDirectory("hp_defaults_tendies_test").toFile()
        try {
            val bundles = defaultsFile.inputStream().use { stream ->
                TendiesImporter.importTendiesStreamAll(stream, defaultsFile.name, tempRoot)
            }

            // Defaults.tendies contains Stripe_Green (LayeredStripe), Multicolored (Bokeh), and Clownfish (LayeredAnimation).
            // Only Clownfish has renderable .ca / main.caml assets.
            assertEquals("Expected only Clownfish to be imported from Defaults.tendies", 1, bundles.size)
            val clownfish = bundles.first()
            assertEquals("Clownfish", clownfish.name)
            assertEquals(PosterEngineType.LAYERED_ANIMATION, clownfish.engineType)
            assertTrue("Clownfish must be dual-layer depth", clownfish.hasDualLayerDepth)
            assertNotNull(clownfish.backgroundPkg)
            assertNotNull(clownfish.foregroundPkg)
            assertNotNull(clownfish.floatingPkg)

            // Verify Z-order split: Background (z=2) + Foreground (z=3) behind clock, Floating (z=4) above clock
            assertEquals(2, clownfish.effectiveBackgroundPackages.size)
            assertEquals(1, clownfish.effectiveFloatingPackages.size)
            assertEquals(clownfish.floatingPkg, clownfish.effectiveFloatingPackages.first())

            // Verify bounds.origin, translateY, and Sleep contentsMultiplyColor dimming on Clownfish Background.ca
            val bgPkg = clownfish.backgroundPkg!!
            val transformLayer = bgPkg.allLayerIds["#1"]!!
            assertEquals(-124.32f, transformLayer.boundsY, 0.01f)
            val imgLayer = bgPkg.allLayerIds["#2"]!!
            assertEquals(15f, imgLayer.translateY, 0.01f)

            val rt = CaPackageRuntime(bgPkg)
            rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
            assertEquals(15f, rt.property(imgLayer, "transform.translation.y", imgLayer.translateY), 0.01f)
            assertEquals(1f, rt.property(imgLayer, "contentsMultiplyColor.r", 1f), 0.01f)

            rt.setState(PosterState.UNLOCK, PosterAppearance.DARK, immediate = true)
            assertEquals(-75f, rt.property(imgLayer, "transform.translation.y", imgLayer.translateY), 0.01f)

            rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
            assertEquals(0.4f, rt.property(imgLayer, "contentsMultiplyColor.r", 1f), 0.01f)
            assertEquals(0.4f, rt.property(imgLayer, "contentsMultiplyColor.g", 1f), 0.01f)
            assertEquals(0.4f, rt.property(imgLayer, "contentsMultiplyColor.b", 1f), 0.01f)

            // No leftover temp/staging files in destinationRoot
            val leftovers = tempRoot.listFiles().orEmpty().filter { it.name.startsWith(".") }
            assertTrue("Expected no temp leftovers, found: $leftovers", leftovers.isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun autoSplitsMultiPosterPackWithStoredExtDescriptorFlagAndSkipsProcedural() {
        val zipBytes = buildSyntheticPackWithStoredExtFlag(
            includeAlpha = true,
            includeBeta = true,
            includeProceduralBokeh = true,
        )
        val tempRoot = Files.createTempDirectory("hp_multipack_test").toFile()
        try {
            val bundles = zipBytes.inputStream().use { stream ->
                TendiesImporter.importTendiesStreamAll(stream, "MultiPack.tendies", tempRoot)
            }
            assertEquals("Expected 2 renderable posters split out of pack", 2, bundles.size)
            assertEquals(listOf("AlphaPoster", "BetaPoster"), bundles.map { it.name })
            assertTrue(bundles.all { it.effectiveBackgroundPackages.any { p -> p.hasVisualContent } })
            assertFalse(bundles[0].rootDir == bundles[1].rootDir)
            assertTrue(tempRoot.listFiles().orEmpty().none { it.name.startsWith(".") })
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun rejectsProceduralOnlyPackCleanlyWithoutLeavingOrphanDirs() {
        val zipBytes = buildSyntheticPackWithStoredExtFlag(
            includeAlpha = false,
            includeBeta = false,
            includeProceduralBokeh = true,
        )
        val tempRoot = Files.createTempDirectory("hp_procedural_only_test").toFile()
        try {
            var caught: Throwable? = null
            try {
                zipBytes.inputStream().use { stream ->
                    TendiesImporter.importTendiesStreamAll(stream, "BokehOnly.tendies", tempRoot)
                }
            } catch (t: Throwable) {
                caught = t
            }
            assertNotNull("Expected IllegalArgumentException for procedural-only pack", caught)
            assertTrue(caught is IllegalArgumentException)
            assertTrue("Message should mention Bokeh: ${caught?.message}", caught?.message?.contains("Bokeh") == true)
            assertTrue("Expected empty destinationRoot after failure", tempRoot.listFiles().orEmpty().isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    /**
     * Builds a ZIP containing a STORED directory entry with GP bit 3 (0x0008, EXT data descriptor)
     * patched into the Local File Header — matching the macOS/Nugget ZIP pattern that crashes Java's
     * [java.util.zip.ZipInputStream] with `only DEFLATED entries can have EXT descriptor`.
     */
    private fun buildSyntheticPackWithStoredExtFlag(
        includeAlpha: Boolean,
        includeBeta: Boolean,
        includeProceduralBokeh: Boolean,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            // STORED 0-byte directory entry (we will patch flag bit 0x0808 on its LFH below)
            val dirEntry = ZipEntry("descriptors/empty_dir/").apply {
                method = ZipEntry.STORED
                size = 0
                compressedSize = 0
                crc = 0
            }
            zos.putNextEntry(dirEntry)
            zos.closeEntry()

            if (includeProceduralBokeh) {
                addTextEntry(
                    zos,
                    "descriptors/0001/versions/0/contents/Bokeh.wallpaper/Wallpaper.plist",
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <plist version="1.0"><dict>
                        <key>name</key><string>Multicolored</string>
                        <key>family</key><string>Bokeh</string>
                        <key>assets</key><dict><key>lockAndHome</key><dict><key>default</key><dict>
                            <key>type</key><string>Bokeh</string>
                        </dict></dict></dict>
                    </dict></plist>
                    """.trimIndent(),
                )
            }
            if (includeAlpha) {
                addSimpleCaPoster(zos, "descriptors/0002/versions/0/contents/Alpha.wallpaper", "AlphaPoster")
            }
            if (includeBeta) {
                addSimpleCaPoster(zos, "descriptors/0003/versions/0/contents/Beta.wallpaper", "BetaPoster")
            }
        }
        val raw = baos.toByteArray()
        // Patch the first local file header (STORED directory entry) to set general purpose flag = 0x0808
        // (UTF-8 + Data Descriptor) so ZipInputStream rejects it while ZipFile accepts it.
        if (raw.size > 10 && raw[0] == 'P'.code.toByte() && raw[1] == 'K'.code.toByte() && raw[2] == 3.toByte() && raw[3] == 4.toByte()) {
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(6, 0x0808.toShort())
        }
        return raw
    }

    private fun addSimpleCaPoster(zos: ZipOutputStream, basePath: String, name: String) {
        addTextEntry(
            zos,
            "$basePath/Wallpaper.plist",
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0"><dict>
                <key>name</key><string>$name</string>
                <key>assets</key><dict><key>lockAndHome</key><dict><key>default</key><dict>
                    <key>type</key><string>LayeredAnimation</string>
                    <key>backgroundAnimationFileName</key><string>Background.ca</string>
                </dict></dict></dict>
            </dict></plist>
            """.trimIndent(),
        )
        addTextEntry(
            zos,
            "$basePath/Background.ca/main.caml",
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
              <CALayer bounds="0 0 390 844" position="195 422" name="Root Layer">
                <sublayers>
                  <CALayer id="bg" name="bg" bounds="0 0 390 844" position="195 422" backgroundColor="0.1 0.2 0.8 1"/>
                </sublayers>
              </CALayer>
            </caml>
            """.trimIndent(),
        )
    }

    private fun addTextEntry(zos: ZipOutputStream, path: String, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val entry = ZipEntry(path)
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }
}
