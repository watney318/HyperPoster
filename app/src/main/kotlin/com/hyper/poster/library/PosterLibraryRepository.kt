package com.hyper.poster.library

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.caml.PosterBundle
import com.hyper.poster.caml.PosterEngineType
import com.hyper.poster.caml.TendiesImporter
import com.hyper.poster.renderer.CamlPosterScene
import com.hyper.poster.renderer.Iphone17ProShaderScene
import com.hyper.poster.renderer.Iphone17ProVariant
import com.hyper.poster.renderer.PosterScene
import com.hyper.poster.renderer.PrideCelebrationScene
import com.hyper.poster.renderer.PrideWovenRibbonScene
import com.hyper.poster.renderer.PrototypeTestScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

enum class NativeSceneKind {
    IPHONE_17_PRO_ORANGE,
    IPHONE_17_PRO_BLUE,
    IPHONE_17_PRO_SILVER,
    PRIDE_CELEBRATION,
    PRIDE_WOVEN_RIBBON,
}

data class BuiltinPosterSpec(
    val id: String,
    val assetFile: String = "",
    val displayName: String,
    val series: String,
    val badge: String,
    val version: String = "1",
    val nativeScene: NativeSceneKind? = null,
    val appearanceAware: Boolean = false,
)

data class PosterLibraryItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val series: String,
    val isBuiltIn: Boolean,
    val hasDualLayerDepth: Boolean,
    val appearanceAware: Boolean,
    val hasContinuousAnim: Boolean,
    val hasThreeState: Boolean,
    val thumbnailPath: String?,
    val bundle: PosterBundle?,
    val nativeScene: NativeSceneKind? = null,
)

/**
 * Manages built-in iPhone 15–18 Pro `.tendies` packages and user-imported `.tendies` / `.ca`
 * wallpaper packages in device-protected storage (Direct Boot safe) and hot-swaps active
 * [PosterScene]s into [HyperPosterEngineHub].
 */
object PosterLibraryRepository {
    private const val TAG = "HyperPoster-Lib"
    private const val PREFS_NAME = "hyperposter_library"
    private const val KEY_ACTIVE_ID = "active_poster_id"
    private const val BUILTIN_ASSETS_DIR = "builtin_posters"
    const val BUILTIN_STAGE1_ID = "__builtin_stage1__"

    const val SERIES_IOS_27 = "iOS 27"
    const val SERIES_IOS_26 = "iOS 26"
    const val SERIES_IOS_18 = "iOS 18"
    const val SERIES_IOS_17 = "iOS 17"
    const val SERIES_IOS_16 = "iOS 16"
    const val SERIES_IOS_15 = "iOS 15"
    const val SERIES_IOS_PRIDE = "iOS 彩虹"
    const val SERIES_IPHONE_17_PRO = "iPhone 17 Pro"
    const val SERIES_IPHONE_16_PRO = "iPhone 16 Pro"
    const val SERIES_IMPORTED = "已导入"
    const val SERIES_DIAGNOSTIC = "调试场景"

    private val RETIRED_BUILTIN_IDS: Set<String> = setOf(
        "builtin_iphone18pro_burgundy",
        "builtin_iphone18pro_silver",
        "builtin_iphone18pro_black",
        "builtin_iphone17pro_dark",
        "builtin_iphone17_marble",
        "builtin_iphone15pro_natural",
        "builtin_ios_pride_2022_threads",
        "builtin_ios_pride_2023_celebration",
        "builtin_ios_pride_2024_radiance",
        "builtin_ios_pride_2025_harmony",
        "builtin_ios_pride_2026_luminance",
    )

    val BUILTIN_CATALOG: List<BuiltinPosterSpec> = listOf(
        BuiltinPosterSpec(
            id = "builtin_ios27_celosia_default",
            assetFile = "ios27_celosia_default.tendies",
            displayName = "iOS 27 · Celosia 默认",
            series = SERIES_IOS_27,
            badge = "内置 · 6态深浅色 · 官方4图光影",
            version = "2",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios27_celosia_blue",
            assetFile = "ios27_celosia_blue.tendies",
            displayName = "iOS 27 · Celosia 蔚蓝",
            series = SERIES_IOS_27,
            badge = "内置 · 6态深浅色",
            version = "2",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios27_celosia_rose",
            assetFile = "ios27_celosia_rose.tendies",
            displayName = "iOS 27 · Celosia 绯霞紫",
            series = SERIES_IOS_27,
            badge = "内置 · 6态深浅色",
            version = "2",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios26_sky",
            assetFile = "ios26_sky.tendies",
            displayName = "iOS 26 · Sky 蓝青弧面",
            series = SERIES_IOS_26,
            badge = "内置 · 6态深浅色 · 双层景深",
            version = "3",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios26_light_ring",
            assetFile = "ios26_light_ring.tendies",
            displayName = "iOS 26 · Light Ring 紫粉光环",
            series = SERIES_IOS_26,
            badge = "内置 · 6态深浅色 · 双层景深",
            version = "3",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios18_azure",
            assetFile = "ios18_azure.tendies",
            displayName = "iOS 18 · 蔚蓝",
            series = SERIES_IOS_18,
            badge = "内置 · 6态深浅色",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios18_purple",
            assetFile = "ios18_purple.tendies",
            displayName = "iOS 18 · 紫韵",
            series = SERIES_IOS_18,
            badge = "内置 · 6态深浅色",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios18_pink",
            assetFile = "ios18_pink.tendies",
            displayName = "iOS 18 · 绯粉",
            series = SERIES_IOS_18,
            badge = "内置 · 6态深浅色",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios18_yellow",
            assetFile = "ios18_yellow.tendies",
            displayName = "iOS 18 · 暖黄",
            series = SERIES_IOS_18,
            badge = "内置 · 6态深浅色",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios17_default",
            assetFile = "ios17_default.tendies",
            displayName = "iOS 17 · 官方默认",
            series = SERIES_IOS_17,
            badge = "内置 · 6态深浅色 · 双层景深",
            version = "4",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios16_default",
            assetFile = "ios16_default.tendies",
            displayName = "iOS 16 · WWDC 2022 默认",
            series = SERIES_IOS_16,
            badge = "内置 · 真3态 · 双层景深",
            version = "4",
        ),
        BuiltinPosterSpec(
            id = "builtin_ios15_default",
            assetFile = "ios15_default.tendies",
            displayName = "iOS 15 · WWDC 2021 默认",
            series = SERIES_IOS_15,
            badge = "内置 · 6态深浅色",
            version = "3",
        ),
        BuiltinPosterSpec(
            id = "builtin_pride_celebration_v2",
            displayName = "iOS 彩虹 · 欢庆彩屑",
            series = SERIES_IOS_PRIDE,
            badge = "内置 · 原生矢量全分辨率 · 6态深浅色",
            version = "2",
            nativeScene = NativeSceneKind.PRIDE_CELEBRATION,
            appearanceAware = true,
        ),
        BuiltinPosterSpec(
            id = "builtin_pride_woven_ribbon_v2",
            displayName = "iOS 彩虹 · 立体编织",
            series = SERIES_IOS_PRIDE,
            badge = "内置 · 原生矢量全分辨率 · 真3态",
            version = "2",
            nativeScene = NativeSceneKind.PRIDE_WOVEN_RIBBON,
            appearanceAware = false,
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone17pro_orange",
            displayName = "iPhone 17 Pro · 宇宙橙",
            series = SERIES_IPHONE_17_PRO,
            badge = "内置 · 2K官图AGSL液态流变 · 真3态",
            version = "7",
            nativeScene = NativeSceneKind.IPHONE_17_PRO_ORANGE,
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone17pro_blue",
            displayName = "iPhone 17 Pro · 深海蓝",
            series = SERIES_IPHONE_17_PRO,
            badge = "内置 · 2K官图AGSL液态流变 · 真3态",
            version = "7",
            nativeScene = NativeSceneKind.IPHONE_17_PRO_BLUE,
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone17pro_silver",
            displayName = "iPhone 17 Pro · 银色",
            series = SERIES_IPHONE_17_PRO,
            badge = "内置 · 2K官图AGSL液态流变 · 真3态",
            version = "7",
            nativeScene = NativeSceneKind.IPHONE_17_PRO_SILVER,
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone16pro_desert",
            assetFile = "iphone_16_pro_desert.tendies",
            displayName = "iPhone 16 Pro · 沙漠色钛金属",
            series = SERIES_IPHONE_16_PRO,
            badge = "内置 · 真3态 · 多层形变",
            version = "2",
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone16pro_white",
            assetFile = "iphone_16_pro_white.tendies",
            displayName = "iPhone 16 Pro · 白色钛金属",
            series = SERIES_IPHONE_16_PRO,
            badge = "内置 · 真3态 · 多层形变",
        ),
        BuiltinPosterSpec(
            id = "builtin_iphone16pro_blue",
            assetFile = "iphone_16_pro_blue.tendies",
            displayName = "iPhone 16 Pro · 蓝色钛金属",
            series = SERIES_IPHONE_16_PRO,
            badge = "内置 · 真3态 · 多层形变",
        ),
    )

    private val builtinById: Map<String, BuiltinPosterSpec> = BUILTIN_CATALOG.associateBy { it.id }
    private val builtinOrder: Map<String, Int> = BUILTIN_CATALOG.mapIndexed { idx, spec -> spec.id to idx }.toMap()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appContext: Context? = null
    private var postersDir: File? = null
    private var prefs: SharedPreferences? = null

    private val _items = MutableStateFlow<List<PosterLibraryItem>>(emptyList())
    val items: StateFlow<List<PosterLibraryItem>> = _items

    private val _activeId = MutableStateFlow(BUILTIN_STAGE1_ID)
    val activeId: StateFlow<String> = _activeId

    private val _syncingBuiltins = MutableStateFlow(false)
    val syncingBuiltins: StateFlow<Boolean> = _syncingBuiltins

    private val syncLock = Any()

    @Synchronized
    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val deviceCtx = appCtx.createDeviceProtectedStorageContext()
        postersDir = File(deviceCtx.filesDir, "posters").apply { mkdirs() }
        prefs = deviceCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        cleanupRetiredBuiltins()
        reloadAll()

        val savedId = prefs?.getString(KEY_ACTIVE_ID, null)
        val defaultPreferred = BUILTIN_CATALOG.firstOrNull()?.id ?: BUILTIN_STAGE1_ID
        val initialTarget = savedId ?: defaultPreferred
        val resolvedId = if (_items.value.any { it.id == initialTarget }) {
            initialTarget
        } else if (_items.value.any { it.id == defaultPreferred }) {
            defaultPreferred
        } else {
            BUILTIN_STAGE1_ID
        }
        _activeId.value = resolvedId

        syncBuiltins(appCtx, force = false, autoSelectDefault = savedId == null)
    }

    fun syncBuiltins(context: Context, force: Boolean = false, autoSelectDefault: Boolean = false) {
        val appCtx = context.applicationContext
        if (postersDir == null) {
            init(appCtx)
            return
        }
        ioScope.launch {
            ensureBuiltinsExtracted(appCtx, force = force, autoSelectDefault = autoSelectDefault)
        }
    }

    private fun cleanupRetiredBuiltins() {
        val dir = postersDir ?: return
        var removedCount = 0
        val existingDirs = dir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (sub in existingDirs) {
            val isExplicitlyRetired = sub.name in RETIRED_BUILTIN_IDS
            val spec = builtinById[sub.name]
            val isMigratedToNative = spec?.nativeScene != null
            val isOrphanBuiltin = (sub.name.startsWith("builtin_") || File(sub, ".hp_builtin_ver").isFile) &&
                spec == null
            if (isExplicitlyRetired || isMigratedToNative || isOrphanBuiltin) {
                runCatching { sub.deleteRecursively() }
                removedCount++
            }
        }
        val savedId = prefs?.getString(KEY_ACTIVE_ID, null)
        if (savedId != null && (savedId in RETIRED_BUILTIN_IDS || (savedId.startsWith("builtin_") && !builtinById.containsKey(savedId)))) {
            prefs?.edit()?.remove(KEY_ACTIVE_ID)?.apply()
        }
        if (removedCount > 0) {
            HyperPosterEngineHub.appendLog("已自动清理 $removedCount 款已下线的旧版内置壁纸")
        }
    }

    private fun ensureBuiltinsExtracted(context: Context, force: Boolean, autoSelectDefault: Boolean) {
        synchronized(syncLock) {
            val dir = postersDir ?: return
            cleanupRetiredBuiltins()
            val missing = BUILTIN_CATALOG.filter { spec ->
                if (spec.nativeScene != null || spec.assetFile.isBlank()) return@filter false
                if (force) return@filter true
                val targetDir = File(dir, spec.id)
                val verFile = File(targetDir, ".hp_builtin_ver")
                !targetDir.isDirectory || !verFile.isFile || verFile.readText().trim() != spec.version
            }
            if (missing.isEmpty()) {
                reloadAll()
                return
            }

            _syncingBuiltins.value = true
            var extractedCount = 0
            try {
                val assets = context.assets
                for (spec in missing) {
                    runCatching {
                        assets.open("$BUILTIN_ASSETS_DIR/${spec.assetFile}").use { stream ->
                            TendiesImporter.importTendiesStream(
                                input = stream,
                                displayName = spec.displayName,
                                destinationRoot = dir,
                                forcedId = spec.id,
                            )
                        }
                        File(File(dir, spec.id), ".hp_builtin_ver").writeText(spec.version)
                        extractedCount++
                        reloadAll()
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to extract built-in ${spec.id}: ${err.message}", err)
                        HyperPosterEngineHub.appendLog("内置壁纸释放失败 [${spec.id}]: ${err.message}")
                    }
                }
            } finally {
                _syncingBuiltins.value = false
            }

            if (extractedCount > 0) {
                reloadAll()
                val savedId = prefs?.getString(KEY_ACTIVE_ID, null)
                if (autoSelectDefault && savedId == null) {
                    val defaultId = BUILTIN_CATALOG.firstOrNull()?.id
                    if (defaultId != null && _items.value.any { it.id == defaultId }) {
                        selectPoster(defaultId)
                    }
                } else if (savedId != null && _activeId.value != savedId && _items.value.any { it.id == savedId }) {
                    selectPoster(savedId)
                }
                HyperPosterEngineHub.appendLog("内置壁纸库同步完成：新增/更新 $extractedCount 款（共 ${BUILTIN_CATALOG.size} 款）")
            }
        }
    }

    @Synchronized
    fun reloadAll() {
        val dir = postersDir ?: return
        val userImported = mutableListOf<PosterLibraryItem>()
        val builtinsLoaded = mutableListOf<PosterLibraryItem>()

        val subDirs = dir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?: emptyList()
        for (sub in subDirs) {
            if (builtinById[sub.name]?.nativeScene != null) continue
            runCatching {
                val bundle = TendiesImporter.loadFromDirectory(sub, posterId = sub.name)
                val thumbPath = ensureThumbnail(bundle)
                val spec = builtinById[sub.name]
                val item = bundle.toLibraryItem(thumbPath, spec)
                if (spec != null) {
                    builtinsLoaded.add(item)
                } else {
                    userImported.add(item)
                }
            }.onFailure { err ->
                Log.w(TAG, "Skipping invalid poster dir ${sub.name}: ${err.message}")
            }
        }

        for (spec in BUILTIN_CATALOG) {
            val kind = spec.nativeScene ?: continue
            val thumbPath = ensureNativeThumbnail(spec)
            builtinsLoaded.add(
                PosterLibraryItem(
                    id = spec.id,
                    name = spec.displayName,
                    subtitle = spec.badge,
                    series = spec.series,
                    isBuiltIn = true,
                    hasDualLayerDepth = false,
                    appearanceAware = spec.appearanceAware,
                    hasContinuousAnim = false,
                    hasThreeState = true,
                    thumbnailPath = thumbPath,
                    bundle = null,
                    nativeScene = kind,
                ),
            )
        }

        builtinsLoaded.sortBy { builtinOrder[it.id] ?: Int.MAX_VALUE }

        val loaded = mutableListOf<PosterLibraryItem>()
        // Put user-imported posters first, then built-in iPhone 18 Pro -> 15 Pro series, then Stage 1 diagnostic
        loaded.addAll(userImported)
        loaded.addAll(builtinsLoaded)
        loaded.add(
            PosterLibraryItem(
                id = BUILTIN_STAGE1_ID,
                name = "Stage 1 通道验证场景",
                subtitle = "内置双层几何测试 · 120Hz 跟手与时钟景深校准",
                series = SERIES_DIAGNOSTIC,
                isBuiltIn = true,
                hasDualLayerDepth = true,
                appearanceAware = true,
                hasContinuousAnim = false,
                hasThreeState = true,
                thumbnailPath = null,
                bundle = null,
            ),
        )
        _items.value = loaded
    }

    fun importFromUri(context: Context, uri: Uri, activateImmediately: Boolean = true): Result<PosterLibraryItem> =
        importAllFromUri(context, uri, activateImmediately).map { it.first() }

    fun importAllFromUri(context: Context, uri: Uri, activateImmediately: Boolean = true): Result<List<PosterLibraryItem>> {
        val dir = postersDir ?: return Result.failure(IllegalStateException("Library not initialized"))
        return runCatching {
            val fileName = resolveDisplayName(context, uri) ?: "imported.tendies"
            val input = context.contentResolver.openInputStream(uri)
                ?: error("无法打开所选文件流")
            val bundles = input.use { stream ->
                TendiesImporter.importTendiesStreamAll(stream, fileName, dir)
            }
            reloadAll()
            val importedItems = bundles.map { bundle ->
                _items.value.first { it.id == bundle.id }
            }
            importedItems.forEach { item ->
                HyperPosterEngineHub.appendLog("Imported .tendies: ${item.name} (${item.subtitle})")
            }
            if (activateImmediately && importedItems.isNotEmpty()) {
                selectPoster(importedItems.first().id)
            }
            importedItems
        }
    }

    fun importFromFile(file: File, forcedId: String? = null, activateImmediately: Boolean = false): Result<PosterLibraryItem> =
        importAllFromFile(file, forcedId, activateImmediately).map { it.first() }

    fun importAllFromFile(file: File, forcedId: String? = null, activateImmediately: Boolean = false): Result<List<PosterLibraryItem>> {
        val dir = postersDir ?: return Result.failure(IllegalStateException("Library not initialized"))
        return runCatching {
            require(file.isFile) { "File not found: ${file.absolutePath}" }
            val bundles = file.inputStream().use { stream ->
                TendiesImporter.importTendiesStreamAll(stream, file.name, dir, forcedId = forcedId)
            }
            reloadAll()
            val importedItems = bundles.map { bundle ->
                _items.value.first { it.id == bundle.id }
            }
            importedItems.forEach { item ->
                HyperPosterEngineHub.appendLog("Imported file: ${item.name} (${item.subtitle})")
            }
            if (activateImmediately && importedItems.isNotEmpty()) {
                selectPoster(importedItems.first().id)
            }
            importedItems
        }
    }

    fun selectPoster(posterId: String): Boolean {
        val item = _items.value.firstOrNull { it.id == posterId } ?: return false
        _activeId.value = item.id
        prefs?.edit()?.putString(KEY_ACTIVE_ID, item.id)?.apply()
        val scene = createSceneFor(item)
        HyperPosterEngineHub.switchActiveScene(scene, item.name)
        return true
    }

    fun deletePoster(posterId: String) {
        if (posterId == BUILTIN_STAGE1_ID || builtinById.containsKey(posterId)) return
        val dir = postersDir ?: return
        File(dir, posterId).deleteRecursively()
        reloadAll()
        if (_activeId.value == posterId) {
            val fallback = _items.value.firstOrNull()?.id ?: BUILTIN_STAGE1_ID
            selectPoster(fallback)
        }
    }

    fun activeItem(): PosterLibraryItem? =
        _items.value.firstOrNull { it.id == _activeId.value } ?: _items.value.firstOrNull()

    fun createActiveScene(): PosterScene = createSceneFor(activeItem())

    fun createSceneFor(item: PosterLibraryItem?, useHardwareBitmaps: Boolean = true): PosterScene {
        val ctx = appContext
        when (item?.nativeScene) {
            NativeSceneKind.IPHONE_17_PRO_ORANGE -> if (ctx != null) {
                return Iphone17ProShaderScene(ctx, Iphone17ProVariant.ORANGE, useHardwareBitmaps)
            }
            NativeSceneKind.IPHONE_17_PRO_BLUE -> if (ctx != null) {
                return Iphone17ProShaderScene(ctx, Iphone17ProVariant.BLUE, useHardwareBitmaps)
            }
            NativeSceneKind.IPHONE_17_PRO_SILVER -> if (ctx != null) {
                return Iphone17ProShaderScene(ctx, Iphone17ProVariant.SILVER, useHardwareBitmaps)
            }
            NativeSceneKind.PRIDE_CELEBRATION -> return PrideCelebrationScene()
            NativeSceneKind.PRIDE_WOVEN_RIBBON -> return PrideWovenRibbonScene()
            null -> Unit
        }
        val bundle = item?.bundle
        return if (bundle != null) {
            CamlPosterScene(bundle, useHardwareBitmaps = useHardwareBitmaps)
        } else {
            PrototypeTestScene()
        }
    }

    private fun ensureNativeThumbnail(spec: BuiltinPosterSpec): String? {
        val dir = postersDir ?: return null
        val kind = spec.nativeScene ?: return null
        val thumbsDir = File(dir, ".native_thumbs").apply { mkdirs() }
        val thumbFile = File(thumbsDir, "${spec.id}_v${spec.version}.jpg")
        if (thumbFile.isFile && thumbFile.length() > 1024L) {
            return thumbFile.absolutePath
        }
        val ctx = appContext
        return runCatching {
            val bmp = when (kind) {
                NativeSceneKind.IPHONE_17_PRO_ORANGE -> ctx?.let {
                    Iphone17ProShaderScene.renderThumbnailBitmap(it, Iphone17ProVariant.ORANGE)
                }
                NativeSceneKind.IPHONE_17_PRO_BLUE -> ctx?.let {
                    Iphone17ProShaderScene.renderThumbnailBitmap(it, Iphone17ProVariant.BLUE)
                }
                NativeSceneKind.IPHONE_17_PRO_SILVER -> ctx?.let {
                    Iphone17ProShaderScene.renderThumbnailBitmap(it, Iphone17ProVariant.SILVER)
                }
                NativeSceneKind.PRIDE_CELEBRATION -> PrideCelebrationScene.renderThumbnailBitmap()
                NativeSceneKind.PRIDE_WOVEN_RIBBON -> PrideWovenRibbonScene.renderThumbnailBitmap()
            } ?: return null
            try {
                val tmp = File(thumbsDir, "${spec.id}_v${spec.version}.jpg.tmp")
                FileOutputStream(tmp).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                if (tmp.renameTo(thumbFile)) thumbFile.absolutePath else tmp.absolutePath
            } finally {
                bmp.recycle()
            }
        }.onFailure { err ->
            Log.w(TAG, "Native thumbnail generation failed for ${spec.id}: ${err.message}")
        }.getOrNull()
    }

    private fun ensureThumbnail(bundle: PosterBundle): String? {
        val thumbFile = File(bundle.rootDir, "thumb_v2.jpg")
        if (thumbFile.isFile && thumbFile.length() > 1024L) {
            return thumbFile.absolutePath
        }
        return runCatching {
            val bmp = CamlPosterScene.renderThumbnailBitmap(bundle, width = 180, height = 390)
            try {
                val tmp = File(bundle.rootDir, "thumb_v2.jpg.tmp")
                FileOutputStream(tmp).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                }
                if (tmp.renameTo(thumbFile)) thumbFile.absolutePath else tmp.absolutePath
            } finally {
                bmp.recycle()
            }
        }.onFailure { err ->
            Log.w(TAG, "Thumbnail generation failed for ${bundle.id}: ${err.message}")
        }.getOrNull()
    }

    private fun PosterBundle.toLibraryItem(thumbPath: String?, spec: BuiltinPosterSpec?): PosterLibraryItem {
        val pkgs = listOfNotNull(backgroundPkg, floatingPkg, foregroundPkg, singlePkg)
        val hasAnim = pkgs.any { it.hasContinuousAnimations }
        val hasThreeState = engineType == PosterEngineType.PARAMETERIZED_CA ||
            pkgs.any { p ->
                val keys = p.states.keys.map { it.lowercase() }
                val hasSleep = keys.any { it.startsWith("sleep") || it.startsWith("aod") }
                val hasLock = keys.any { it.startsWith("lock") }
                val hasUnlock = keys.any { it.startsWith("unlock") || it.startsWith("home") }
                hasSleep && hasLock && hasUnlock
            }
        val tags = buildList {
            if (spec != null) add("内置")
            add(if (hasDualLayerDepth) "双层时钟景深" else "单层全屏")
            when {
                appearanceAware -> add("6态深浅色")
                engineType == PosterEngineType.PARAMETERIZED_CA -> add("参数化3态")
                hasThreeState -> add("真3态")
                else -> add("动态")
            }
            if (pkgs.any { it.parallaxGroups.isNotEmpty() }) add("3D陀螺仪")
            if (hasAnim) add("循环动效")
        }
        return PosterLibraryItem(
            id = id,
            name = spec?.displayName ?: name,
            subtitle = tags.joinToString(" · "),
            series = spec?.series ?: SERIES_IMPORTED,
            isBuiltIn = spec != null,
            hasDualLayerDepth = hasDualLayerDepth,
            appearanceAware = appearanceAware,
            hasContinuousAnim = hasAnim,
            hasThreeState = hasThreeState,
            thumbnailPath = thumbPath,
            bundle = this,
        )
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }
}
