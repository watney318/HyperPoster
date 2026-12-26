package com.hyper.poster.caml

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Native importer for Apple iOS `.tendies` archives (PosterBoard descriptor ZIPs,
 * including multi-descriptor packs and macOS/Nugget ZIPs with STORED + data-descriptor flags)
 * and unpacked `.wallpaper` / `.ca` directories.
 */
object TendiesImporter {

    private const val MAX_ARCHIVE_BYTES = 256L * 1024L * 1024L
    private const val MAX_UNZIPPED_BYTES = 256L * 1024L * 1024L
    private const val MAX_ZIP_ENTRIES = 4096

    /**
     * Streams a `.tendies` ZIP into [destinationRoot] and returns the primary parsed [PosterBundle].
     * For multi-wallpaper packs, use [importTendiesStreamAll] to auto-split every renderable wallpaper.
     */
    fun importTendiesStream(
        input: InputStream,
        displayName: String,
        destinationRoot: File,
        forcedId: String? = null,
    ): PosterBundle {
        val bundles = importTendiesStreamAll(
            input = input,
            displayName = displayName,
            destinationRoot = destinationRoot,
            forcedId = forcedId,
            maxPosters = 1,
        )
        return bundles.first()
    }

    /**
     * Streams a `.tendies` ZIP into [destinationRoot] with Zip-Slip & size-bomb guards via [ZipFile]
     * (avoiding [java.util.zip.ZipInputStream]'s `only DEFLATED entries can have EXT descriptor` failure),
     * automatically splitting multi-wallpaper packs into independent poster directories and skipping
     * non-CAML procedural descriptors (e.g., `Bokeh`, `LayeredStripe`).
     */
    fun importTendiesStreamAll(
        input: InputStream,
        displayName: String,
        destinationRoot: File,
        forcedId: String? = null,
        maxPosters: Int = Int.MAX_VALUE,
    ): List<PosterBundle> {
        destinationRoot.mkdirs()
        val token = UUID.randomUUID().toString().take(8)
        val tmpZip = File(destinationRoot, ".hp_import_$token.tmp.zip")
        val stagingDir = File(destinationRoot, ".hp_stage_$token")
        val createdOutDirs = mutableListOf<File>()

        try {
            copyStreamWithLimit(input, tmpZip, MAX_ARCHIVE_BYTES)
            extractZipWithZipFile(tmpZip, stagingDir)

            val cleanArchiveTitle = displayName
                .removeSuffix(".tendies")
                .removeSuffix(".zip")
                .trim()

            val allPlists = findAllFiles(stagingDir, "Wallpaper.plist")
            if (allPlists.isNotEmpty()) {
                val validCandidates = mutableListOf<WallpaperCandidate>()
                val skippedTypes = LinkedHashSet<String>()

                for (plistFile in allPlists) {
                    val inspection = inspectWallpaperPlist(plistFile)
                    if (inspection.renderable) {
                        validCandidates.add(inspection)
                    } else if (!inspection.typeName.isNullOrBlank()) {
                        skippedTypes.add(inspection.typeName)
                    }
                }

                if (validCandidates.isEmpty()) {
                    val detail = if (skippedTypes.isNotEmpty()) {
                        "此 .tendies 仅包含程序化系统壁纸（${skippedTypes.joinToString(", ")}），不含可渲染的 .ca / main.caml 动态壁纸资产"
                    } else {
                        "未在 Wallpaper.plist 中找到可渲染的 .ca / main.caml 动态壁纸资产"
                    }
                    throw IllegalArgumentException(detail)
                }

                val selected = validCandidates.take(maxPosters.coerceAtLeast(1))
                val isMultiPack = allPlists.size > 1
                val usedTitles = HashMap<String, Int>()
                val result = mutableListOf<PosterBundle>()

                selected.forEachIndexed { idx, cand ->
                    val posterId = if (idx == 0 && forcedId != null) {
                        forcedId
                    } else {
                        UUID.randomUUID().toString().take(12)
                    }
                    val outDir = File(destinationRoot, posterId)
                    if (outDir.exists()) outDir.deleteRecursively()
                    outDir.mkdirs()
                    createdOutDirs.add(outDir)

                    val wallpaperDir = cand.plistFile.parentFile ?: stagingDir
                    val targetSubDir = File(outDir, wallpaperDir.name.ifBlank { "wallpaper" })
                    moveOrCopyDirectory(wallpaperDir, targetSubDir)

                    val baseTitle = resolveImportedTitle(
                        forcedId = if (idx == 0) forcedId else null,
                        isMultiPack = isMultiPack,
                        cleanArchiveTitle = cleanArchiveTitle,
                        plistTitle = cand.preferredName,
                        dirFallback = wallpaperDir.name.removeSuffix(".wallpaper"),
                        posterId = posterId,
                    )
                    val title = deduplicateTitle(baseTitle, usedTitles)
                    File(outDir, ".hp_title").writeText(title)

                    result.add(loadFromDirectory(outDir, posterId, fallbackName = title))
                }
                return result
            }

            // Bare .ca directory fallback (no Wallpaper.plist)
            val camlFiles = findAllFiles(stagingDir, "main.caml")
            if (camlFiles.isEmpty()) {
                throw IllegalArgumentException("压缩包内未找到 Wallpaper.plist 或 main.caml 动态壁纸资产")
            }

            val selectedCaml = camlFiles.take(maxPosters.coerceAtLeast(1))
            val isMultiCa = selectedCaml.size > 1
            val usedTitles = HashMap<String, Int>()
            val result = mutableListOf<PosterBundle>()

            selectedCaml.forEachIndexed { idx, camlFile ->
                val caDir = camlFile.parentFile ?: stagingDir
                val posterId = if (idx == 0 && forcedId != null) {
                    forcedId
                } else {
                    UUID.randomUUID().toString().take(12)
                }
                val outDir = File(destinationRoot, posterId)
                if (outDir.exists()) outDir.deleteRecursively()
                outDir.mkdirs()
                createdOutDirs.add(outDir)

                val targetCaDir = File(outDir, caDir.name.ifBlank { "wallpaper.ca" })
                moveOrCopyDirectory(caDir, targetCaDir)

                val baseTitle = when {
                    idx == 0 && forcedId != null && cleanArchiveTitle.isNotBlank() -> cleanArchiveTitle
                    !isMultiCa && cleanArchiveTitle.isNotBlank() -> cleanArchiveTitle
                    else -> caDir.name.removeSuffix(".ca").ifBlank { cleanArchiveTitle.ifBlank { posterId } }
                }
                val title = deduplicateTitle(baseTitle, usedTitles)
                File(outDir, ".hp_title").writeText(title)

                result.add(loadFromDirectory(outDir, posterId, fallbackName = title))
            }
            return result
        } catch (t: Throwable) {
            createdOutDirs.forEach { runCatching { it.deleteRecursively() } }
            throw t
        } finally {
            runCatching { tmpZip.delete() }
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    /**
     * Loads an already-extracted `.tendies`, `.wallpaper`, or bare `.ca` directory.
     */
    fun loadFromDirectory(
        dir: File,
        posterId: String = dir.name,
        fallbackName: String? = null,
    ): PosterBundle {
        val sidecarTitle = File(dir, ".hp_title").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotBlank() }
        val allPlists = findAllFiles(dir, "Wallpaper.plist")
        if (allPlists.isNotEmpty()) {
            var firstParsed: PosterBundle? = null
            for (plistFile in allPlists) {
                val bundle = runCatching {
                    loadFromWallpaperPlist(dir, plistFile, posterId, sidecarTitle ?: fallbackName)
                }.getOrNull() ?: continue
                if (firstParsed == null) firstParsed = bundle
                if (bundle.hasRenderableContent) {
                    return bundle
                }
            }
            if (firstParsed != null && firstParsed.hasAnyPackage) {
                return firstParsed
            }
        }

        // Bare .ca directory fallback (no usable Wallpaper.plist)
        val camlFile = findFirstFile(dir, "main.caml")
            ?: throw IllegalArgumentException("No Wallpaper.plist or main.caml found in ${dir.name}")
        val pkg = CamlParser.parseFile(camlFile)
        val engineType = if (pkg.parameterizedProperties.isNotEmpty()) {
            PosterEngineType.PARAMETERIZED_CA
        } else {
            PosterEngineType.LAYERED_ANIMATION
        }
        val appearanceAware = pkg.states.keys.any {
            it.endsWith(" Light", ignoreCase = true) || it.endsWith(" Dark", ignoreCase = true)
        }
        return PosterBundle(
            id = posterId,
            name = sidecarTitle ?: fallbackName ?: pkg.name,
            rootDir = dir,
            engineType = engineType,
            appearanceAware = appearanceAware,
            backgroundPkg = null,
            floatingPkg = null,
            foregroundPkg = null,
            singlePkg = pkg,
        )
    }

    private data class WallpaperCandidate(
        val plistFile: File,
        val preferredName: String?,
        val typeName: String?,
        val renderable: Boolean,
    )

    @Suppress("UNCHECKED_CAST")
    private fun inspectWallpaperPlist(plistFile: File): WallpaperCandidate {
        val wallpaperDir = plistFile.parentFile ?: return WallpaperCandidate(plistFile, null, null, false)
        val dict = runCatching { PlistParser.parseDict(plistFile.readBytes()) }.getOrElse { emptyMap() }
        val rawName = (dict["name"] as? String)?.trim()
        val usableName = rawName?.takeIf { it.isNotBlank() && !it.equals("WWDC 2022", ignoreCase = true) }

        val assets = dict["assets"] as? Map<String, Any?>
        val lockAndHome = assets?.get("lockAndHome") as? Map<String, Any?>
        val lockOnly = assets?.get("lock") as? Map<String, Any?>
        val defaultAsset = (lockAndHome?.get("default") as? Map<String, Any?>)
            ?: (lockAndHome?.values?.firstOrNull() as? Map<String, Any?>)
            ?: (lockOnly?.get("default") as? Map<String, Any?>)
            ?: (lockOnly?.values?.firstOrNull() as? Map<String, Any?>)
            ?: emptyMap()
        val typeName = (defaultAsset["type"] as? String) ?: (dict["family"] as? String)

        val bundle = runCatching {
            loadFromWallpaperPlist(wallpaperDir, plistFile, "probe", usableName ?: rawName)
        }.getOrNull()

        return WallpaperCandidate(
            plistFile = plistFile,
            preferredName = usableName ?: rawName,
            typeName = typeName,
            renderable = bundle?.hasRenderableContent == true,
        )
    }

    private val PosterBundle.hasAnyPackage: Boolean
        get() = backgroundPkg != null || floatingPkg != null || foregroundPkg != null || singlePkg != null

    private val PosterBundle.hasRenderableContent: Boolean
        get() = listOfNotNull(backgroundPkg, floatingPkg, foregroundPkg, singlePkg).any { it.hasVisualContent }

    @Suppress("UNCHECKED_CAST")
    private fun loadFromWallpaperPlist(
        rootDir: File,
        plistFile: File,
        posterId: String,
        preferredName: String?,
    ): PosterBundle {
        val wallpaperDir = plistFile.parentFile ?: rootDir
        val dict = PlistParser.parseDict(plistFile.readBytes())
        val plistName = (dict["name"] as? String)?.takeIf { it.isNotBlank() && it != "WWDC 2022" }
        val finalName = preferredName ?: plistName ?: (dict["name"] as? String) ?: rootDir.name

        val assets = dict["assets"] as? Map<String, Any?>
        val lockAndHome = assets?.get("lockAndHome") as? Map<String, Any?>
        val defaultAsset = (lockAndHome?.get("default") as? Map<String, Any?>)
            ?: (lockAndHome?.values?.firstOrNull() as? Map<String, Any?>)
            ?: emptyMap()

        val typeStr = defaultAsset["type"] as? String ?: "LayeredAnimation"
        val isParam = typeStr.equals("ParameterizedCA", ignoreCase = true)

        if (isParam) {
            val caName = (defaultAsset["assetFileName"] as? String) ?: "wallpaper.ca"
            val caDir = resolveCaDir(wallpaperDir, caName)
            val mainCaml = File(caDir, "main.caml")
            val pkg = CamlParser.parseFile(mainCaml, caDir.name)
            return PosterBundle(
                id = posterId,
                name = finalName,
                rootDir = rootDir,
                engineType = PosterEngineType.PARAMETERIZED_CA,
                appearanceAware = (dict["appearanceAware"] as? Boolean) ?: false,
                backgroundPkg = null,
                floatingPkg = null,
                foregroundPkg = null,
                singlePkg = pkg,
            )
        }

        val bgName = defaultAsset["backgroundAnimationFileName"] as? String
        val flName = (defaultAsset["floatingAnimationFileNameKey"] as? String)
            ?: (defaultAsset["floatingAnimationFileName"] as? String)
        val fgName = defaultAsset["foregroundAnimationFileName"] as? String

        val screenClassViewport = parseLogicalScreenClass(dict["logicalScreenClass"] as? String)
        val bgPkg = bgName?.let { loadCaIfExists(wallpaperDir, it, screenClassViewport) }
        val flPkg = flName?.let { loadCaIfExists(wallpaperDir, it, screenClassViewport) }
        val fgPkg = fgName?.let { loadCaIfExists(wallpaperDir, it, screenClassViewport) }

        val anyAppearanceAware = listOfNotNull(bgPkg, flPkg, fgPkg).any { pkg ->
            pkg.states.keys.any {
                it.endsWith(" Light", ignoreCase = true) || it.endsWith(" Dark", ignoreCase = true)
            }
        } || ((dict["appearanceAware"] as? Boolean) == true)

        return PosterBundle(
            id = posterId,
            name = finalName,
            rootDir = rootDir,
            engineType = PosterEngineType.LAYERED_ANIMATION,
            appearanceAware = anyAppearanceAware,
            backgroundPkg = bgPkg,
            floatingPkg = flPkg,
            foregroundPkg = fgPkg,
            singlePkg = null,
        )
    }

    private fun copyStreamWithLimit(input: InputStream, dest: File, maxBytes: Long) {
        var total = 0L
        BufferedInputStream(input).use { bis ->
            dest.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = bis.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalArgumentException("Archive exceeds ${maxBytes / (1024 * 1024)} MB limit")
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        if (total == 0L) {
            throw IllegalArgumentException("所选文件为空")
        }
    }

    private fun extractZipWithZipFile(zipFile: File, outDir: File) {
        outDir.mkdirs()
        val canonicalRoot = outDir.canonicalFile
        var totalBytes = 0L
        var entryCount = 0

        ZipFile(zipFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IllegalArgumentException("Archive exceeds $MAX_ZIP_ENTRIES entries")
                }
                val name = entry.name.replace('\\', '/')
                if (name.startsWith("__MACOSX/") || name.endsWith("/.DS_Store") || name == ".DS_Store") {
                    continue
                }
                val target = File(canonicalRoot, name).canonicalFile
                if (!target.path.startsWith(canonicalRoot.path + File.separator) && target != canonicalRoot) {
                    throw SecurityException("Blocked Zip-Slip entry: $name")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { zin ->
                        target.outputStream().use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = zin.read(buf)
                                if (n <= 0) break
                                totalBytes += n
                                if (totalBytes > MAX_UNZIPPED_BYTES) {
                                    throw IllegalArgumentException("Uncompressed archive exceeds 256 MB limit")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun moveOrCopyDirectory(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) return
        src.copyRecursively(dst, overwrite = true)
    }

    private fun resolveImportedTitle(
        forcedId: String?,
        isMultiPack: Boolean,
        cleanArchiveTitle: String,
        plistTitle: String?,
        dirFallback: String,
        posterId: String,
    ): String {
        if (forcedId != null && cleanArchiveTitle.isNotBlank()) return cleanArchiveTitle
        if (!isMultiPack && cleanArchiveTitle.isNotBlank()) return cleanArchiveTitle
        return plistTitle?.takeIf { it.isNotBlank() }
            ?: dirFallback.takeIf { it.isNotBlank() }
            ?: cleanArchiveTitle.ifBlank { posterId }
    }

    private fun deduplicateTitle(baseTitle: String, used: MutableMap<String, Int>): String {
        val count = (used[baseTitle] ?: 0) + 1
        used[baseTitle] = count
        return if (count == 1) baseTitle else "$baseTitle ($count)"
    }

    private fun loadCaIfExists(
        wallpaperDir: File,
        caName: String,
        viewport: Pair<Float, Float>? = null,
    ): CaPackage? {
        val caDir = resolveCaDir(wallpaperDir, caName)
        val mainCaml = File(caDir, "main.caml")
        if (!mainCaml.isFile) return null
        val pkg = CamlParser.parseFile(mainCaml, caDir.name)
        if (viewport != null && pkg.logicalWidth > viewport.first * 1.15f && pkg.logicalHeight > viewport.second * 1.05f) {
            return pkg.copy(viewportWidth = viewport.first, viewportHeight = viewport.second)
        }
        return pkg
    }

    /** Parses Apple logicalScreenClass such as `"393w-852h@3x~iphone"` into pixel dimensions `(1179f, 2556f)`. */
    private fun parseLogicalScreenClass(screenClass: String?): Pair<Float, Float>? {
        if (screenClass.isNullOrBlank()) return null
        val match = Regex("(\\d+)w-(\\d+)h@(\\d+)x").find(screenClass) ?: return null
        val w = match.groupValues[1].toFloatOrNull() ?: return null
        val h = match.groupValues[2].toFloatOrNull() ?: return null
        val scale = match.groupValues[3].toFloatOrNull() ?: 1f
        return (w * scale) to (h * scale)
    }

    private fun resolveCaDir(baseDir: File, fileName: String): File {
        val direct = File(baseDir, fileName)
        if (direct.isDirectory) return direct
        // Fallback: search case-insensitively inside baseDir
        return baseDir.walkTopDown()
            .firstOrNull { it.isDirectory && it.name.equals(fileName, ignoreCase = true) }
            ?: direct
    }

    private fun findFirstFile(root: File, fileName: String): File? =
        root.walkTopDown().firstOrNull { it.isFile && it.name == fileName }

    private fun findAllFiles(root: File, fileName: String): List<File> =
        root.walkTopDown()
            .filter { it.isFile && it.name == fileName }
            .sortedBy { it.path }
            .toList()
}
