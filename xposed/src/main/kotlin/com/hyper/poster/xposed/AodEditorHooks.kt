package com.hyper.poster.xposed

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.hyper.poster.ipc.HyperPosterContract

/**
 * Hooks inside `com.miui.aod` (HyperOS Lockscreen Editor / 锁屏搭配) so that when HyperPoster
 * is the active wallpaper:
 *  1) `Wallpaper$Companion.unSupportToEdit(lockType, homeType)` returns `false` for our
 *     `super_wallpaper` slot, unlocking the "自定义" button in 锁屏搭配 & 设置→锁屏样式.
 *  2) `Wallpaper.SuperWallpaperPackageHashMap` maps `com.hyper.poster` -> `"hyperposter"`,
 *     `unSupportToHistory` allows saving HyperPoster to history, special-wallpaper filters
 *     exempt HyperPoster entries, and `BaseWallpaperController.setSuperWallpaper` re-applies
 *     HyperPoster via `ACTION_APPLY_SUPER_WALLPAPER` when switching back from history.
 *  3) `EditFragmentViewModel$Companion.shouldDisableGlassEffect(clockEffect, commonConfig)`
 *     allows Glass Clock (`clockEffect == 5`) on the `all_in_one` template instead of forcing
 *     a fallback to 高级材质 (`clockEffect == 1`) due to `resourceType != "image"`.
 *  4) Suppresses the misleading third-party wallpaper warning toast when saving clock edits
 *     (the editor already preserves HyperPoster's live wallpaper while updating the clock).
 *
 * Strictly scoped to HyperPoster (`com.hyper.poster`) so all other MIUI wallpapers and stock
 * super wallpapers keep their exact stock behavior.
 */
object AodEditorHooks {
    private const val CLS_WALLPAPER = "com.miui.keyguard.editor.utils.Wallpaper"
    private const val CLS_WALLPAPER_COMPANION = "com.miui.keyguard.editor.utils.Wallpaper\$Companion"
    private const val CLS_EDIT_VM_COMPANION = "com.miui.keyguard.editor.viewmodel.EditFragmentViewModel\$Companion"
    private const val CLS_BASE_TEMPLATE_VIEW = "com.miui.keyguard.editor.edit.base.BaseTemplateView"
    private const val CLS_BASE_CLOCK_VIEW = "com.miui.keyguard.editor.edit.base.BaseClockView"
    private const val CLS_DEVICE_CONFIG = "com.miui.clock.utils.DeviceConfig"
    private const val CLS_TEMPLATE_API_IMPL = "com.miui.keyguard.editor.data.template.TemplateApiImpl"
    private const val CLS_TEMPLATE_HISTORY_CONFIG = "com.miui.keyguard.editor.data.bean.TemplateHistoryConfig"
    private const val CLS_CROSS_LIST_DATA_MODEL = "com.miui.keyguard.editor.homepage.model.CrossListDataModel"
    private const val CLS_SETTINGS_DATA_MODEL = "com.miui.keyguard.editor.settings.SettingsTemplateDataModelProvider"
    private const val CLS_BASE_WALLPAPER_CONTROLLER = "com.miui.keyguard.editor.utils.BaseWallpaperController"
    private const val CLS_AOD_UTILS = "com.miui.aod.Utils"

    private const val RECENT_HISTORY_SAVE_WINDOW_MS = 6000L
    private const val REAPPLY_DEBOUNCE_MS = 1500L
    private const val REAPPLY_WAIT_TIMEOUT_MS = 1500L
    private const val REAPPLY_GLASS_WINDOW_MS = 5000L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastSummary: String = ""

    @Volatile
    private var cachedHyperPosterActive: Boolean = false

    @Volatile
    private var cachedHyperPosterCheckMs: Long = 0L

    // Bridges the brief gap between `makeCurrentTemplateToHistory` (HyperPoster still active)
    // and `HistoryFragment.updateTemplateData` (new preset already applied, so `isHyperPosterActive()`
    // just flipped to false before the UI checks `unSupportToEdit` on the old card).
    @Volatile
    private var lastHyperPosterHistorySavedMs: Long = 0L

    @Volatile
    private var lastHyperPosterReapplyMs: Long = 0L

    @Volatile
    private var injectedSuperWallpaperMap: MutableMap<String, String>? = null

    fun install(cl: ClassLoader) {
        val pkgMapOk = injectSuperWallpaperPackageMap(cl)
        val editHooks = hookUnSupportToEdit(cl)
        val historyHooks = hookUnSupportToHistory(cl) +
            hookNotThirdPartyWallpaper(cl) +
            hookStampOriginOnSave(cl) +
            hookFilterSpecialWallpapers(cl) +
            hookReapplySuperWallpaper(cl)
        val glassHooks = hookShouldDisableGlassEffect(cl) + hookIsGlassDisabled(cl)
        val toastHooks = hookThirdPartyToast(cl)
        val fullAodHooks = hookSuperWallpaperStyleForFullAod(cl)

        lastSummary = "edit=$editHooks hist=$historyHooks map=${if (pkgMapOk) 1 else 0} glass=$glassHooks toast=$toastHooks fullAod=$fullAodHooks"
        XpBridge.log("AodEditorHooks installed: $lastSummary")

        mainHandler.postDelayed({
            val ctx = BridgeClient.currentApplication()
            if (ctx != null) {
                BridgeClient.init(ctx, HyperPosterContract.PROCESS_MIUI_AOD, lastSummary)
            }
        }, 600L)
    }

    fun teardown() {
        mainHandler.removeCallbacksAndMessages(null)
        injectedSuperWallpaperMap?.let { map ->
            runCatching {
                synchronized(map) {
                    map.remove(HyperPosterContract.PACKAGE_NAME)
                }
            }
        }
        injectedSuperWallpaperMap = null
        lastHyperPosterHistorySavedMs = 0L
        lastHyperPosterReapplyMs = 0L
        cachedHyperPosterCheckMs = 0L
        cachedHyperPosterActive = false
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectSuperWallpaperPackageMap(cl: ClassLoader): Boolean {
        val cls = XpBridge.findClassOrNull(CLS_WALLPAPER, cl) ?: return false
        return runCatching {
            val field = cls.getDeclaredField("SuperWallpaperPackageHashMap").apply { isAccessible = true }
            val map = field.get(null) as? MutableMap<String, String> ?: return false
            synchronized(map) {
                map[HyperPosterContract.PACKAGE_NAME] = HyperPosterContract.SUPER_WALLPAPER_ID
            }
            injectedSuperWallpaperMap = map
            true
        }.onFailure {
            XpBridge.warn("Failed injecting Wallpaper.SuperWallpaperPackageHashMap", it)
        }.getOrDefault(false)
    }

    private fun hookUnSupportToEdit(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_WALLPAPER_COMPANION, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.unsupport_edit", cls, "unSupportToEdit") { chain ->
            val lockType = chain.args.getOrNull(0) as? String
            val homeType = chain.args.getOrNull(1) as? String
            if ((lockType == "super_wallpaper" || homeType == "super_wallpaper") &&
                (isHyperPosterActive() || isWithinRecentHistorySaveWindow())
            ) {
                false
            } else {
                chain.proceed()
            }
        }
    }

    private fun hookUnSupportToHistory(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_WALLPAPER_COMPANION, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.unsupport_history", cls, "unSupportToHistory") { chain ->
            val lockType = chain.args.getOrNull(0) as? String
            val homeType = chain.args.getOrNull(1) as? String
            if ((lockType == "super_wallpaper" || homeType == "super_wallpaper") && isHyperPosterActive()) {
                lastHyperPosterHistorySavedMs = SystemClock.uptimeMillis()
                false
            } else {
                chain.proceed()
            }
        }
    }

    /**
     * Prevents HyperPoster presets from being flagged as `isThirdPartyWallpaper = true`,
     * which otherwise causes `applyHomePageTemplate` to skip applying the wallpaper when
     * switching back to a saved HyperPoster history preset.
     */
    private fun hookNotThirdPartyWallpaper(cl: ClassLoader): Int {
        var count = 0
        XpBridge.findClassOrNull(CLS_TEMPLATE_API_IMPL, cl)?.let { cls ->
            count += XpBridge.hookAllMethods("aod.not_third_party", cls, "isThirdPartyWallpaper") { chain ->
                if (isHyperPosterActive()) false else chain.proceed()
            }
        }
        XpBridge.findClassOrNull(CLS_TEMPLATE_HISTORY_CONFIG, cl)?.let { cls ->
            val originField = runCatching {
                cls.getDeclaredField("originResourcePath").apply { isAccessible = true }
            }.getOrNull()
            if (originField != null) {
                count += XpBridge.hookAllMethods("aod.hist_not_third_party", cls, "isThirdPartyWallpaper") { chain ->
                    val target = chain.thisObject
                    if (target != null && originField.get(target) == HyperPosterContract.SUPER_WALLPAPER_ID) {
                        false
                    } else {
                        chain.proceed()
                    }
                }
            }
        }
        return count
    }

    /**
     * Stamps `originResourcePath = "hyperposter"` onto lock/home `WallpaperInfo` before
     * `TemplateApiImpl.saveTemplateConfig` serializes `config.json`. This ensures presets
     * originally created before our `SuperWallpaperPackageHashMap` injection still carry a
     * valid identifier when saved into history and later re-applied.
     */
    private fun hookStampOriginOnSave(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_TEMPLATE_API_IMPL, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.stamp_origin_save", cls, "saveTemplateConfig") { chain ->
            val commonConfig = chain.args.getOrNull(0)
            if (commonConfig != null && isHyperPosterActive()) {
                stampHyperPosterOrigin(commonConfig)
            }
            chain.proceed()
        }
    }

    private fun hookFilterSpecialWallpapers(cl: ClassLoader): Int {
        var count = 0
        XpBridge.findClassOrNull(CLS_CROSS_LIST_DATA_MODEL, cl)?.let { cls ->
            count += XpBridge.hookAllMethods("aod.cross_keep_sw", cls, "removeSpecialWallpaper") { chain ->
                val list = chain.args.getOrNull(0) as? List<*>
                val index = (chain.args.getOrNull(1) as? Number)?.toInt() ?: -1
                val item = if (list != null && index in list.indices) list[index] else null
                if (item != null && isHyperPosterTemplateItem(item)) {
                    list
                } else {
                    chain.proceed()
                }
            }
        }
        XpBridge.findClassOrNull(CLS_SETTINGS_DATA_MODEL, cl)?.let { cls ->
            count += XpBridge.hookAllMethods("aod.settings_keep_sw", cls, "filterSpecialWallpapers") { chain ->
                val list = chain.args.getOrNull(0) as? List<*>
                val item = if (list != null && list.size > 2) list[2] else null
                if (item != null && isHyperPosterTemplateItem(item)) {
                    list
                } else {
                    chain.proceed()
                }
            }
        }
        return count
    }

    /**
     * Intercepts `BaseWallpaperController.setSuperWallpaper(context, id, enableBlur)` when
     * switching back to a saved HyperPoster history preset. Stock code synthesizes an invalid
     * component name (`<pkg>.superwallpaper.<Id>SuperWallpaper`) and skips `WallpaperManager`
     * binding, so we delegate to `MiWallpaperHooks`'s `ACTION_APPLY_SUPER_WALLPAPER` path.
     */
    private fun hookReapplySuperWallpaper(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_BASE_WALLPAPER_CONTROLLER, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.reapply_sw", cls, "setSuperWallpaper") { chain ->
            val ctx = (chain.args.getOrNull(0) as? Context) ?: BridgeClient.currentApplication()
            val superWallpaperId = chain.args.getOrNull(1) as? String
            if (superWallpaperId == HyperPosterContract.SUPER_WALLPAPER_ID && ctx != null) {
                reapplyHyperPosterSuperWallpaper(ctx)
                null
            } else {
                chain.proceed()
            }
        }
    }

    private fun reapplyHyperPosterSuperWallpaper(ctx: Context) {
        val now = SystemClock.uptimeMillis()
        if (isHyperPosterActive() && now - lastHyperPosterReapplyMs < REAPPLY_DEBOUNCE_MS) {
            return
        }
        lastHyperPosterReapplyMs = now
        cachedHyperPosterCheckMs = 0L

        runCatching {
            val intent = Intent(HyperPosterContract.ACTION_APPLY_SUPER_WALLPAPER).apply {
                setPackage(HyperPosterContract.PROCESS_MIWALLPAPER)
            }
            ctx.sendBroadcast(intent)
            XpBridge.log("Dispatched ACTION_APPLY_SUPER_WALLPAPER from lockscreen editor history")
        }.onFailure {
            XpBridge.warn("Failed dispatching ACTION_APPLY_SUPER_WALLPAPER", it)
            return
        }

        // `TemplateApiImpl` invokes `setSuperWallpaper` on a background coroutine/worker thread.
        // Wait briefly for `MiWallpaperHooks` to finish binding `HyperPosterWallpaperService` so
        // post-apply state refreshes immediately see HyperPoster as active.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val deadline = SystemClock.uptimeMillis() + REAPPLY_WAIT_TIMEOUT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                if (isHyperPosterActive()) {
                    cachedHyperPosterActive = true
                    cachedHyperPosterCheckMs = SystemClock.uptimeMillis()
                    break
                }
                try {
                    Thread.sleep(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun isWithinRecentHistorySaveWindow(): Boolean {
        val savedMs = lastHyperPosterHistorySavedMs
        return savedMs > 0L && (SystemClock.uptimeMillis() - savedMs) < RECENT_HISTORY_SAVE_WINDOW_MS
    }

    private fun isWithinRecentReapplyWindow(): Boolean {
        val reapplyMs = lastHyperPosterReapplyMs
        return reapplyMs > 0L && (SystemClock.uptimeMillis() - reapplyMs) < REAPPLY_GLASS_WINDOW_MS
    }

    private fun stampHyperPosterOrigin(commonConfig: Any) {
        runCatching {
            val lockInfo = commonConfig.javaClass.getMethod("getLockscreenInfo").invoke(commonConfig)
            val lockWp = lockInfo?.javaClass?.getMethod("getWallpaperInfo")?.invoke(lockInfo)
            stampWallpaperInfoOrigin(lockWp)
            val homeInfo = commonConfig.javaClass.getMethod("getHomeInfo").invoke(commonConfig)
            val homeWp = homeInfo?.javaClass?.getMethod("getWallpaperInfo")?.invoke(homeInfo)
            stampWallpaperInfoOrigin(homeWp)
        }
    }

    private fun stampWallpaperInfoOrigin(wallpaperInfo: Any?) {
        if (wallpaperInfo == null) return
        val type = wallpaperInfo.javaClass.getMethod("getResourceType").invoke(wallpaperInfo) as? String
        if (type != "super_wallpaper") return
        val origin = wallpaperInfo.javaClass.getMethod("getOriginResourcePath").invoke(wallpaperInfo) as? String
        if (origin.isNullOrEmpty()) {
            wallpaperInfo.javaClass.getMethod("setOriginResourcePath", String::class.java)
                .invoke(wallpaperInfo, HyperPosterContract.SUPER_WALLPAPER_ID)
        }
    }

    private fun isHyperPosterCommonConfig(commonConfig: Any): Boolean = runCatching {
        val lockInfo = commonConfig.javaClass.getMethod("getLockscreenInfo").invoke(commonConfig)
        val lockWp = lockInfo?.javaClass?.getMethod("getWallpaperInfo")?.invoke(lockInfo)
        if (isHyperPosterWallpaperInfo(lockWp)) return@runCatching true
        val homeInfo = commonConfig.javaClass.getMethod("getHomeInfo").invoke(commonConfig)
        val homeWp = homeInfo?.javaClass?.getMethod("getWallpaperInfo")?.invoke(homeInfo)
        isHyperPosterWallpaperInfo(homeWp)
    }.getOrDefault(false)

    private fun isHyperPosterWallpaperInfo(wallpaperInfo: Any?): Boolean {
        if (wallpaperInfo == null) return false
        val origin = wallpaperInfo.javaClass.getMethod("getOriginResourcePath").invoke(wallpaperInfo) as? String
        if (origin == HyperPosterContract.SUPER_WALLPAPER_ID) return true
        val type = wallpaperInfo.javaClass.getMethod("getResourceType").invoke(wallpaperInfo) as? String
        return type == "super_wallpaper" &&
            origin.isNullOrEmpty() &&
            (isHyperPosterActive() || isWithinRecentHistorySaveWindow() || isWithinRecentReapplyWindow())
    }

    private fun isHyperPosterTemplateItem(item: Any): Boolean = runCatching {
        val current = item.javaClass.getMethod("getCurrent").invoke(item)
        if (current != null && isHyperPosterCommonConfig(current)) {
            return@runCatching true
        }
        val history = item.javaClass.getMethod("getHistory").invoke(item)
        if (history != null) {
            val origin = history.javaClass.getMethod("getOriginResourcePath").invoke(history) as? String
            if (origin == HyperPosterContract.SUPER_WALLPAPER_ID) return@runCatching true
        }
        false
    }.getOrDefault(false)

    private fun hookShouldDisableGlassEffect(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_EDIT_VM_COMPANION, cl) ?: return 0
        val deviceCfgCls = XpBridge.findClassOrNull(CLS_DEVICE_CONFIG, cl)
        val supportGlassMethod = runCatching {
            deviceCfgCls?.getDeclaredMethod("supportGlassEffect")?.apply { isAccessible = true }
        }.getOrNull()

        return XpBridge.hookAllMethods("aod.glass_clock", cls, "shouldDisableGlassEffect") { chain ->
            val effect = (chain.args.getOrNull(0) as? Number)?.toInt() ?: -1
            val commonConfig = chain.args.getOrNull(1)
            // Allow Glass Clock (5) when either HyperPoster is currently active OR the target
            // CommonConfig itself belongs to HyperPoster (originResourcePath == "hyperposter"),
            // so previewing/switching to a saved HyperPoster preset while another wallpaper is
            // still active does not degrade Glass Clock (5) to Obscure (1).
            if (effect == 5 && commonConfig != null &&
                (isHyperPosterActive() || isHyperPosterCommonConfig(commonConfig))
            ) {
                val templateId = extractTemplateId(commonConfig)
                val deviceSupportsGlass = runCatching {
                    (supportGlassMethod?.invoke(null) as? Boolean) ?: true
                }.getOrDefault(true)
                if (templateId == "all_in_one" && deviceSupportsGlass) {
                    return@hookAllMethods false
                }
            }
            chain.proceed()
        }
    }

    private fun hookIsGlassDisabled(cl: ClassLoader): Int {
        var count = 0
        XpBridge.findClassOrNull(CLS_BASE_TEMPLATE_VIEW, cl)?.let { cls ->
            count += XpBridge.hookAllMethods("aod.tpl_glass_disabled", cls, "isGlassDisabled") { chain ->
                val isHyperPoster = isHyperPosterActive() || isHyperPosterTemplateView(chain.thisObject)
                if (isHyperPoster) false else chain.proceed()
            }
        }
        // Must also hook BaseClockView.isGlassDisabled() directly: ART can inline the tiny
        // `public final` BaseTemplateView.isGlassDisabled() into BaseClockView.isGlassDisabled(),
        // which ViewStyleEditor calls directly to enable/disable the Glass option in the picker.
        XpBridge.findClassOrNull(CLS_BASE_CLOCK_VIEW, cl)?.let { cls ->
            count += XpBridge.hookAllMethods("aod.clk_glass_disabled", cls, "isGlassDisabled") { chain ->
                val tplView = chain.thisObject?.let {
                    runCatching { it.javaClass.getMethod("getBaseTemplateView").invoke(it) }.getOrNull()
                }
                val isHyperPoster = isHyperPosterActive() || isHyperPosterTemplateView(tplView)
                if (isHyperPoster) false else chain.proceed()
            }
        }
        return count
    }

    private fun isHyperPosterTemplateView(templateView: Any?): Boolean {
        if (templateView == null) return false
        val cfg = runCatching {
            templateView.javaClass.getMethod("getTemplateConfig").invoke(templateView)
        }.getOrNull() ?: return false
        return isHyperPosterCommonConfig(cfg)
    }

    private fun hookThirdPartyToast(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_TEMPLATE_API_IMPL, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.third_toast", cls, "showCantApplyThirdPartyWallpaperToast") { chain ->
            if (isHyperPosterActive()) {
                null
            } else {
                chain.proceed()
            }
        }
    }

    /**
     * When the user enables HyperOS Full-Screen AOD ("息屏样式 → 和锁屏一致", `full_screen_aod_on == 1`
     * & `full_screen_aod_support == 1`) while HyperPoster is active, yield `com.miui.aod`'s legacy
     * Super Wallpaper AOD path (`DozeHost.mNeedShowWallpaper` / `DozeScreenState` / `MiuiShowStyleController`)
     * to HyperOS's native Full-Screen AOD pipeline. Switching back to "自定义" (`full_screen_aod_on == 0`)
     * seamlessly restores classic Super Wallpaper AOD.
     */
    private fun hookSuperWallpaperStyleForFullAod(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_AOD_UTILS, cl) ?: return 0
        return XpBridge.hookAllMethods("aod.sw_yield_fullaod", cls, "isUsingSuperWallpaperStyle") { chain ->
            val shouldYield = runCatching {
                val ctx = (chain.args.getOrNull(0) as? Context) ?: BridgeClient.currentApplication()
                ctx != null && isFullScreenAodActive(ctx) && isHyperPosterActiveCached()
            }.getOrDefault(false)
            if (shouldYield) {
                false
            } else {
                chain.proceed()
            }
        }
    }

    private fun isHyperPosterActiveCached(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - cachedHyperPosterCheckMs < 1500L) {
            return cachedHyperPosterActive
        }
        val active = isHyperPosterActive()
        cachedHyperPosterActive = active
        cachedHyperPosterCheckMs = now
        return active
    }

    private fun isFullScreenAodActive(ctx: Context): Boolean = runCatching {
        val cr = ctx.contentResolver
        val support = Settings.Secure.getInt(cr, "full_screen_aod_support", 0) == 1
        val enabled = Settings.Secure.getInt(cr, "full_screen_aod_on", 0) == 1
        support && enabled
    }.getOrDefault(false)

    private fun extractTemplateId(commonConfig: Any): String? = runCatching {
        val lockInfo = commonConfig.javaClass.getMethod("getLockscreenInfo").invoke(commonConfig) ?: return@runCatching null
        val clockInfo = lockInfo.javaClass.getMethod("getClockInfo").invoke(lockInfo) ?: return@runCatching null
        clockInfo.javaClass.getMethod("getTemplateId").invoke(clockInfo) as? String
    }.getOrNull()

    private fun isHyperPosterActive(): Boolean {
        val ctx = BridgeClient.currentApplication() ?: return false
        val wm = runCatching { WallpaperManager.getInstance(ctx) }.getOrNull() ?: return false
        val lockInfo = runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK) }.getOrNull()
        if (lockInfo?.packageName == HyperPosterContract.PACKAGE_NAME) return true
        val sysInfo = runCatching { wm.wallpaperInfo }.getOrNull()
        return sysInfo?.packageName == HyperPosterContract.PACKAGE_NAME
    }
}
