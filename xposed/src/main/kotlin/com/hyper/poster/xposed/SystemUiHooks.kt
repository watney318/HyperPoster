package com.hyper.poster.xposed

import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import com.hyper.poster.ipc.HyperPosterContract
import java.lang.ref.WeakReference

/**
 * Thin SystemUI glue hooks for HyperPoster:
 *  1) Locates `keyguard_foreground_layer` via `KeyguardClockContainer.onAttachedToWindow()` and
 *     mounts a transparent, non-interactive [TextureView] directly ABOVE the lockscreen clock and
 *     BELOW notifications, handing its [Surface] over Binder to HyperPoster's render process.
 *  2) Hooks `MiuiKeyguardWallPaperManager` to forward 120Hz `updateKeyguardWallpaperRatio`,
 *     keyguard lock/unlock transitions, and screen-on events via oneway Binder.
 *
 * Zero rendering runs inside SystemUI. When HyperPoster is not the active wallpaper, the mounted
 * TextureView stays View.GONE and touches nothing on screen.
 */
object SystemUiHooks {
    private const val CLS_CLOCK_CONTAINER = "com.android.keyguard.clock.KeyguardClockContainer"
    private const val CLS_CLOCK_MONITOR_CALLBACK =
        "com.android.keyguard.clock.KeyguardClockContainer\$mMiuiKeyguardUpdateMonitorCallback\$1"
    private const val CLS_KG_WP_MANAGER = "com.android.keyguard.wallpaper.MiuiKeyguardWallPaperManager"
    private const val CLS_FULL_AOD_MGR = "com.android.keyguard.fullaod.MiuiFullAodManager"
    private const val CLS_KG_PANEL_VC = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val CLS_KG_SERVICE = "com.android.systemui.keyguard.KeyguardService\$2"
    private const val CLS_KG_EXIT_INJ = "com.android.keyguard.injector.KeyguardViewMediatorInjector"
    private const val CLS_BIOMETRIC_UNLOCK = "com.miui.keyguard.biometrics.MiuiBiometricUnlockController"
    private const val CLS_AOSP_BIOMETRIC_UNLOCK = "com.android.systemui.statusbar.phone.BiometricUnlockController"
    private const val CLS_NOTIF_PANEL = "com.android.systemui.shade.NotificationPanelViewController"
    private const val CLS_SHADE_EXPANSION = "com.android.systemui.shade.ShadeExpansionStateManager"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val emptyClipRect = Rect(0, 0, 0, 0)

    @Volatile
    private var containerRef: WeakReference<View>? = null

    @Volatile
    private var foregroundViewRef: WeakReference<TextureView>? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var handedOverTexture: SurfaceTexture? = null

    @Volatile
    private var handedOverW: Int = 0

    @Volatile
    private var handedOverH: Int = 0

    @Volatile
    private var keyguardShowing: Boolean = true

    @Volatile
    private var inSleepOrDoze: Boolean = false

    @Volatile
    private var bouncerShowing: Boolean = false

    @Volatile
    private var unlockCommittedMs: Long = 0L

    @Volatile
    private var biometricUnlockActiveMs: Long = 0L

    private val bouncerCancelReturnRunnable = Runnable {
        if (keyguardShowing && !bouncerShowing && !inSleepOrDoze && !isBiometricUnlockInProgress() &&
            isDeviceInteractive() && (android.os.SystemClock.uptimeMillis() - unlockCommittedMs >= 800L)
        ) {
            lastReportedPanelRatio = 0f
            BridgeClient.onKeyguardRatio(0f, 260L)
            refreshForegroundVisibility()
        }
    }

    private val biometricRefreshRunnable = Runnable {
        if (keyguardShowing && !inSleepOrDoze && !bouncerShowing) {
            refreshForegroundVisibility()
        }
    }

    @Volatile
    private var biometricControllerRef: WeakReference<Any>? = null

    @Volatile
    private var biometricUnlockField: java.lang.reflect.Field? = null

    @Volatile
    private var lastSummary: String = ""

    @Volatile
    private var lastReportedPanelRatio: Float = -1f

    @Volatile
    private var cachedHyperPosterActive: Boolean = false

    @Volatile
    private var cachedHyperPosterCheckMs: Long = 0L

    fun install(cl: ClassLoader) {
        val parts = mutableListOf<String>()

        val clockHooks = hookClockContainer(cl)
        parts.add("clock=$clockHooks")

        val wpHooks = hookKeyguardWallpaperManager(cl)
        parts.add("wpMgr=$wpHooks")

        val fullAodHooks = hookFullAodManager(cl)
        parts.add("fullAod=$fullAodHooks")

        val panelAnimHooks = hookKeyguardPanelAnims(cl)
        parts.add("panel=$panelAnimHooks")

        val ksHooks = hookKeyguardLifecycle(cl)
        parts.add("ks=$ksHooks")

        val bioHooks = hookBiometricUnlock(cl)
        parts.add("bio=$bioHooks")

        val panelHooks = hookNotificationPanelSwipe(cl)
        parts.add("swipe=$panelHooks")

        lastSummary = parts.joinToString(" ")
        XpBridge.log("SystemUiHooks installed: $lastSummary")

        BridgeClient.setConnectionCallbacks(
            onReconnected = {
                // Recreate TextureView cleanly when HyperPoster restarts so the new process
                // always gets an uncontested, transparent SurfaceTexture (never stale frames).
                ensureForegroundLayerMounted(forceRecreate = true)
                refreshForegroundVisibility()
            },
            onDisconnected = {
                // Immediately remove foreground overlay if HyperPoster process dies/updates
                // so an old lockscreen foreground frame can never linger on screen.
                removeAllForegroundViews()
            },
        )

        mainHandler.postDelayed({
            val ctx = BridgeClient.currentApplication()
            if (ctx != null) {
                val km = ctx.getSystemService(KeyguardManager::class.java)
                if (km != null) {
                    keyguardShowing = km.isKeyguardLocked
                }
                BridgeClient.init(ctx, HyperPosterContract.PROCESS_SYSTEMUI, lastSummary)
                ensureForegroundLayerMounted(forceRecreate = true)
                refreshForegroundVisibility()
            }
        }, 600L)
    }

    fun teardown() {
        BridgeClient.setConnectionCallbacks(null, null)
        bouncerShowing = false
        mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
        mainHandler.removeCallbacks(biometricRefreshRunnable)
        mainHandler.post {
            restoreNativeDeductedForeground()
            removeAllForegroundViews()
            BridgeClient.clearForegroundSurface()
        }
    }

    private fun hookClockContainer(cl: ClassLoader): Int {
        var count = 0
        val cls = XpBridge.findClassOrNull(CLS_CLOCK_CONTAINER, cl)
        if (cls != null) {
            count += XpBridge.hookAllMethods("sysui.clock_attach", cls, "onAttachedToWindow") { chain ->
                val res = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null) {
                    mainHandler.post { onClockContainerAttached(view) }
                }
                res
            }
        } else {
            XpBridge.warn("KeyguardClockContainer not found")
        }

        // SystemUI's KeyguardClockContainer$mMiuiKeyguardUpdateMonitorCallback$1.onLockWallpaperChange
        // unconditionally degrades Glass Clock (clockEffect == 5) to Obscure (1) and rewrites
        // Settings.Secure["constant_template_editor_info"] whenever mKeyguardWallpaperType is not
        // "image" / magazine (e.g. "super_wallpaper"). Skip it when HyperPoster is the target.
        val cbCls = XpBridge.findClassOrNull(CLS_CLOCK_MONITOR_CALLBACK, cl)
        if (cbCls != null) {
            count += XpBridge.hookAllMethods("sysui.clock_glass_keep", cbCls, "onLockWallpaperChange") { chain ->
                if (shouldPreserveGlassClockOnWallpaperChange(chain.thisObject)) {
                    XpBridge.log("Preserved Glass Clock in KeyguardClockContainer.onLockWallpaperChange")
                    null
                } else {
                    chain.proceed()
                }
            }
        }
        return count
    }

    private fun shouldPreserveGlassClockOnWallpaperChange(callbackObj: Any?): Boolean {
        val ctx = BridgeClient.currentApplication() ?: return false
        if (isHyperPosterActive(ctx)) return true
        // When MiuiWallpaperManager.setSuperWallpaper fires onLockWallpaperChange before
        // WallpaperManager.setWallpaperComponentWithFlags finishes binding, check the
        // MiuiKeyguardWallPaperManager component and constant_template_editor_info as well.
        if (callbackObj != null) {
            val isSuperWpHyperPoster = runCatching {
                val containerField = callbackObj.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }
                val container = containerField.get(callbackObj) ?: return@runCatching false
                val mgrField = container.javaClass.getDeclaredField("mMiuiKeyguardWallPaperManager").apply { isAccessible = true }
                val mgr = mgrField.get(container) ?: return@runCatching false
                val typeField = mgr.javaClass.getDeclaredField("mKeyguardWallpaperType").apply { isAccessible = true }
                val wpType = typeField.get(mgr) as? String
                if (wpType != "super_wallpaper") return@runCatching false

                val miuiMgrField = mgr.javaClass.getDeclaredField("mMiuiWallpaperManager").apply { isAccessible = true }
                val miuiMgr = miuiMgrField.get(mgr)
                if (miuiMgr != null) {
                    val comp = runCatching {
                        miuiMgr.javaClass.getMethod("getMiuiWallpaperComponent", Int::class.javaPrimitiveType)
                            .invoke(miuiMgr, 2) as? android.content.ComponentName
                    }.getOrNull()
                    if (comp?.packageName == HyperPosterContract.PACKAGE_NAME) return@runCatching true
                }
                val editorInfo = android.provider.Settings.Secure.getString(
                    ctx.contentResolver,
                    "constant_template_editor_info",
                )
                editorInfo?.contains("\"originResourcePath\":\"${HyperPosterContract.SUPER_WALLPAPER_ID}\"") == true
            }.getOrDefault(false)
            if (isSuperWpHyperPoster) return true
        }
        return false
    }

    private fun hookKeyguardWallpaperManager(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_KG_WP_MANAGER, cl) ?: run {
            XpBridge.warn("MiuiKeyguardWallPaperManager not found")
            return 0
        }
        var count = 0
        count += XpBridge.hookAllMethods("sysui.wp_ratio", cls, "updateKeyguardWallpaperRatio") { chain ->
            val ratio = chain.args.getOrNull(0) as? Float
            val dur = (chain.args.getOrNull(1) as? Number)?.toLong() ?: 0L
            val now = android.os.SystemClock.uptimeMillis()
            if (ratio != null && keyguardShowing && !inSleepOrDoze && !isBiometricUnlockInProgress() &&
                isDeviceInteractive() && (now - unlockCommittedMs >= 800L)
            ) {
                if (!bouncerShowing || ratio >= 0.9f) {
                    BridgeClient.onKeyguardRatio(ratio, dur)
                }
                val tv = foregroundViewRef?.get()
                if (!bouncerShowing && tv != null && (tv.visibility != View.VISIBLE || tv.alpha < 0.99f)) {
                    mainHandler.post { refreshForegroundVisibility() }
                }
            }
            chain.proceed()
        }
        count += XpBridge.hookAllMethods("sysui.wp_state", cls, "updateKeyguardWallpaperState") { chain ->
            val showing = chain.args.getOrNull(0) as? Boolean
            if (showing != null) {
                if (showing && isBiometricUnlockInProgress()) {
                    // Suppress LOCKED re-arm during direct biometric unlock from AOD/screen-off.
                } else if (showing && (inSleepOrDoze || !isDeviceInteractive())) {
                    // SystemUI is pre-arming keyguard during Home -> Sleep; keep foreground hidden
                    // and do NOT inject a LOCKED transition ahead of SLEEP.
                    keyguardShowing = true
                    lastReportedPanelRatio = 0f
                    hideForegroundImmediate()
                } else {
                    onKeyguardVisibility(showing, animated = true, mode = 0, fromFullAod = false)
                }
            }
            chain.proceed()
        }
        count += XpBridge.hookAllMethods("sysui.wp_state_anim", cls, "updateKeyguardWallpaperStateAnim") { chain ->
            val showing = chain.args.getOrNull(0) as? Boolean
            val anim = (chain.args.getOrNull(1) as? Boolean) ?: true
            val mode = (chain.args.getOrNull(2) as? Number)?.toInt() ?: 0
            if (showing != null) {
                if (showing && isBiometricUnlockInProgress()) {
                    // Suppress LOCKED re-arm during direct biometric unlock from AOD/screen-off.
                } else if (showing && (inSleepOrDoze || !isDeviceInteractive())) {
                    keyguardShowing = true
                    lastReportedPanelRatio = 0f
                    hideForegroundImmediate()
                } else {
                    onKeyguardVisibility(showing, animated = anim, mode = mode, fromFullAod = false)
                }
            }
            chain.proceed()
        }
        count += XpBridge.hookAllMethods("sysui.wp_screen_on", cls, "showWallpaperScreenOnAnim") { chain ->
            val screenOn = chain.args.getOrNull(0) as? Boolean
            if (screenOn != null) {
                if (!screenOn) {
                    inSleepOrDoze = true
                    hideForegroundImmediate()
                    BridgeClient.onScreenState(false, "sysui_screen_on")
                    mainHandler.post { refreshForegroundVisibility() }
                } else if (isBiometricUnlockInProgress()) {
                    // Direct biometric unlock from AOD/off-screen: do not detour through LOCKED.
                } else {
                    inSleepOrDoze = false
                    BridgeClient.onScreenState(true, "sysui_screen_on")
                    mainHandler.post { refreshForegroundVisibility() }
                }
            }
            chain.proceed()
        }
        count += XpBridge.hookAllMethods("sysui.wp_unlock", cls, "showWallpaperUnlockAnim") { chain ->
            onKeyguardVisibility(showing = false, animated = true, mode = 1, fromFullAod = false)
            chain.proceed()
        }
        return count
    }

    /**
     * Unlocks HyperOS Full-Screen AOD (`full_screen_aod_support = 1`, "息屏样式 → 和锁屏一致")
     * when HyperPoster is applied as a Super Wallpaper.
     *
     * Note: We intentionally do NOT hook `isMiuiWallpaperComponentUsing()` globally (which other
     * MIUI wallpaper-apply flows rely on). Inside `MiuiFullAodManager`, setting
     * `isWallpaperTypeSupport = true` when HyperPoster is active bypasses both bit 2
     * (`super_wallpaper`) and bit 4 (`!isMiuiWallpaperComponentUsing()`) without interfering with
     * applying any wallpaper.
     */
    private fun hookFullAodManager(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_FULL_AOD_MGR, cl) ?: run {
            XpBridge.warn("MiuiFullAodManager not found")
            return 0
        }
        val ctxField = findFieldUp(cls, "mContext")
        val wpTypeSupportField = findFieldUp(cls, "isWallpaperTypeSupport")
        val wpMgrField = findFieldUp(cls, "mMiuiKeyguardWallPaperManager")
        val fullAodEnableMethod = runCatching {
            cls.getDeclaredMethod("fullAodEnable").apply { isAccessible = true }
        }.getOrNull()

        fun ensureHyperPosterFullAodAllowed(mgr: Any?, forceRefreshActive: Boolean) {
            runCatching {
                if (mgr == null) return
                val ctx = (runCatching { ctxField?.get(mgr) as? Context }.getOrNull())
                    ?: BridgeClient.currentApplication()
                    ?: return
                if (!isHyperPosterActiveCached(ctx, forceRefresh = forceRefreshActive)) return
                val wpMgr = runCatching { wpMgrField?.get(mgr) }.getOrNull()
                val isDefaultTheme = runCatching {
                    wpMgr?.javaClass?.getMethod("isDefaultLockScreenTheme")?.invoke(wpMgr) as? Boolean
                }.getOrNull() ?: true
                if (isDefaultTheme) {
                    wpTypeSupportField?.setBoolean(mgr, true)
                }
            }.onFailure {
                XpBridge.warn("ensureHyperPosterFullAodAllowed failed", it)
            }
        }

        fun reportFullAodState(mgr: Any?) {
            runCatching {
                if (mgr == null) return
                val enabled = fullAodEnableMethod?.invoke(mgr) as? Boolean ?: return
                BridgeClient.onSystemFullAodMode(enabled)
            }
        }

        var count = 0
        count += XpBridge.hookAllMethods("sysui.fullaod_wp", cls, "onWallpaperChanged") { chain ->
            val res = chain.proceed()
            ensureHyperPosterFullAodAllowed(chain.thisObject, forceRefreshActive = true)
            res
        }
        count += XpBridge.hookAllMethods("sysui.fullaod_settings", cls, "updateSettings") { chain ->
            ensureHyperPosterFullAodAllowed(chain.thisObject, forceRefreshActive = false)
            val res = chain.proceed()
            reportFullAodState(chain.thisObject)
            res
        }
        count += XpBridge.hookAllMethods("sysui.fullaod_enable", cls, "updateFullAodEnable") { chain ->
            val res = chain.proceed()
            reportFullAodState(chain.thisObject)
            res
        }
        count += XpBridge.hookAllMethods("sysui.fullaod_scale", cls, "isWallpaperScaleEnable") { chain ->
            val isHp = runCatching {
                val ctx = (ctxField?.get(chain.thisObject) as? Context) ?: BridgeClient.currentApplication()
                ctx != null && isHyperPosterActiveCached(ctx, forceRefresh = false)
            }.getOrDefault(false)
            if (isHp) {
                false
            } else {
                chain.proceed()
            }
        }
        return count
    }

    private fun isHyperPosterActiveCached(ctx: Context, forceRefresh: Boolean): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (!forceRefresh && now - cachedHyperPosterCheckMs < 1500L) {
            return cachedHyperPosterActive
        }
        val active = isHyperPosterActive(ctx)
        cachedHyperPosterActive = active
        cachedHyperPosterCheckMs = now
        return active
    }

    /**
     * Hooks `KeyguardPanelViewController` Full-AOD linkage animations so that:
     *  1) Entering AOD (`linkageViewAnim$default(..., show=false, ...)`) synchronously hides our
     *     foreground TextureView BEFORE the first frame of SystemUI's AOD transition.
     *  2) `doDeductedImageScaleAnim(...)` scales `keyguard_foreground_layer` (0.95 <-> 1.00) even
     *     when `isWallpaperScaleEnable()` is false; we cancel that parent scale on our TextureView
     *     with an exact inverse scale around the same pivot so foreground never drifts or ghosts.
     */
    private fun hookKeyguardPanelAnims(cl: ClassLoader): Int {
        val cls = XpBridge.findClassOrNull(CLS_KG_PANEL_VC, cl) ?: return 0
        val kpvcBouncerField = findFieldUp(cls, "keyguardBouncerShowing")
        var count = 0
        count += XpBridge.hookAllMethods("sysui.kpvc_linkage", cls, "linkageViewAnim\$default") { chain ->
            val show = chain.args.getOrNull(1) as? Boolean
            val ctx = foregroundViewRef?.get()?.context ?: BridgeClient.currentApplication()
            if (ctx != null && isHyperPosterActiveCached(ctx, forceRefresh = false)) {
                if (show == false) {
                    inSleepOrDoze = true
                    bouncerShowing = false
                    mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
                    hideForegroundImmediate()
                } else if (show == true && !isBiometricUnlockInProgress()) {
                    inSleepOrDoze = false
                    mainHandler.post {
                        ensureForegroundLayerMounted()
                        refreshForegroundVisibility()
                    }
                }
            }
            chain.proceed()
        }
        count += XpBridge.hookAllMethods("sysui.kpvc_deducted_scale", cls, "doDeductedImageScaleAnim") { chain ->
            val res = chain.proceed()
            val ctx = foregroundViewRef?.get()?.context ?: BridgeClient.currentApplication()
            if (ctx != null && isHyperPosterActiveCached(ctx, forceRefresh = false)) {
                compensateForegroundParentScale()
            }
            res
        }
        count += XpBridge.hookAllMethods("sysui.kpvc_bouncer_exp", cls, "updateKeyguardElementsExpansion") { chain ->
            val self = chain.thisObject
            if (self != null && kpvcBouncerField != null) {
                val showing = runCatching { kpvcBouncerField.get(self) as? Boolean }.getOrNull()
                if (showing != null && showing != bouncerShowing) {
                    onBouncerVisibilityChanged(showing, source = "kpvc_exp")
                }
            }
            chain.proceed()
        }
        // HyperOS Full-Screen AOD applies a heavy 50%–80% SurfaceFlinger wallpaper black scrim
        // intended for static wallpapers without a native SLEEP state. HyperPoster scenes already
        // dim themselves in SLEEP (CAML contentsMultiplyColor / shader wake curve), so soften the
        // system scrim to <= 25% when HyperPoster is active to avoid crushing AOD brightness.
        count += XpBridge.hookAllMethods("sysui.kpvc_wp_black", cls, "doWallpaperBlackAnim") { chain ->
            val show = chain.args.getOrNull(0) as? Boolean
            val rawBlack = chain.args.getOrNull(1) as? Float
            val ctx = foregroundViewRef?.get()?.context ?: BridgeClient.currentApplication()
            if (show == false && rawBlack != null && rawBlack > 0.01f &&
                ctx != null && isHyperPosterActiveCached(ctx, forceRefresh = false)
            ) {
                val softened = (rawBlack * 0.35f).coerceIn(0f, 0.25f)
                val newArgs = chain.args.toTypedArray()
                newArgs[1] = softened
                chain.proceed(newArgs)
            } else {
                chain.proceed()
            }
        }
        return count
    }

    private fun hookKeyguardLifecycle(cl: ClassLoader): Int {
        var count = 0
        val ksCls = XpBridge.findClassOrNull(CLS_KG_SERVICE, cl)
        if (ksCls != null) {
            count += XpBridge.hookAllMethods("sysui.ks_sleep", ksCls, "onStartedGoingToSleep") { chain ->
                keyguardShowing = true
                inSleepOrDoze = true
                bouncerShowing = false
                biometricUnlockActiveMs = 0L
                mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
                mainHandler.removeCallbacks(biometricRefreshRunnable)
                // Hide foreground synchronously / at front of main queue BEFORE sleep IPC so
                // SystemUI's AOD fade-out can never leave a lagging double-image over WallpaperService.
                hideForegroundImmediate()
                BridgeClient.onScreenState(false, "ks_sleep")
                mainHandler.post {
                    ensureForegroundLayerMounted()
                    refreshForegroundVisibility()
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.ks_wake", ksCls, "onStartedWakingUp") { chain ->
                if (isBiometricUnlockInProgress()) {
                    // Mirror Xiaomi's MiuiKeyguardWallPaperManager$10.onStartedWakingUp():
                    // when waking directly via fingerprint/biometric unlock, skip LOCKED transition
                    // so the poster animates directly SLEEP -> UNLOCK without a mid-flight jump.
                    XpBridge.log("ks_wake suppressed during biometric unlock")
                } else {
                    inSleepOrDoze = false
                    BridgeClient.onScreenState(true, "ks_wake")
                    mainHandler.post {
                        ensureForegroundLayerMounted()
                        refreshForegroundVisibility()
                    }
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.ks_wake_done", ksCls, "onFinishedWakingUp") { chain ->
                if (keyguardShowing && !isBiometricUnlockInProgress()) {
                    inSleepOrDoze = false
                    mainHandler.post {
                        ensureForegroundLayerMounted()
                        refreshForegroundVisibility()
                    }
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.ks_screen_on", ksCls, "onScreenTurnedOn") { chain ->
                if (keyguardShowing && !isBiometricUnlockInProgress()) {
                    inSleepOrDoze = false
                    mainHandler.post {
                        ensureForegroundLayerMounted()
                        refreshForegroundVisibility()
                    }
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.ks_exit", ksCls, "startKeyguardExitAnimation") { chain ->
                onKeyguardVisibility(showing = false, animated = true, mode = 1, fromFullAod = false)
                chain.proceed()
            }
        }
        val exitInj = XpBridge.findClassOrNull(CLS_KG_EXIT_INJ, cl)
        if (exitInj != null) {
            count += XpBridge.hookAllMethods(
                "sysui.ks_exit_aod",
                exitInj,
                "startKeyguardExitAnimationByInteractiveOrFullAODUnlockAnimation",
            ) { chain ->
                onKeyguardVisibility(showing = false, animated = true, mode = 4, fromFullAod = true)
                chain.proceed()
            }
        }
        return count
    }

    private fun hookBiometricUnlock(cl: ClassLoader): Int {
        var count = 0

        // 1) AOSP / HyperOS BiometricUnlockController:
        //    - onBiometricAuthenticated fires BEFORE startWakeAndUnlock / PowerManager.wakeUp;
        //      latching direct-unlock here prevents ambient_mode(false)/cmd_wake from flashing LOCKED.
        //    - startWakeAndUnlock(int mode, ...): mode 1/2/6 = direct AOD/screen-off unlocks.
        val aospBioCls = XpBridge.findClassOrNull(CLS_AOSP_BIOMETRIC_UNLOCK, cl)
        if (aospBioCls != null) {
            count += XpBridge.hookAllMethods("sysui.aosp_bio_auth", aospBioCls, "onBiometricAuthenticated") { chain ->
                if (inSleepOrDoze || !isDeviceInteractive()) {
                    biometricUnlockActiveMs = android.os.SystemClock.uptimeMillis()
                    hideForegroundImmediate()
                    onKeyguardVisibility(showing = false, animated = true, mode = 1, fromFullAod = true)
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.aosp_bio_unlock", aospBioCls, "startWakeAndUnlock") { chain ->
                val mode = (chain.args.getOrNull(0) as? Number)?.toInt() ?: 0
                val isDirectWakeUnlock = mode == 1 || mode == 2 || mode == 6 ||
                    ((mode == 5 || mode == 7 || mode == 8) && (inSleepOrDoze || !isDeviceInteractive()))
                if (isDirectWakeUnlock) {
                    biometricUnlockActiveMs = android.os.SystemClock.uptimeMillis()
                    hideForegroundImmediate()
                    // Commit UNLOCK BEFORE chain.proceed() so it beats synchronous wake/ratio IPCs.
                    onKeyguardVisibility(showing = false, animated = true, mode = mode, fromFullAod = true)
                }
                chain.proceed()
            }
        }

        // 2) HyperOS MiuiBiometricUnlockController.biometricUnlock(...)
        val bioCls = XpBridge.findClassOrNull(CLS_BIOMETRIC_UNLOCK, cl)
        if (bioCls != null) {
            val bioFlagField = findFieldUp(bioCls, "mBiometricUnlock")
            val bioScreenOffField = findFieldUp(bioCls, "mBiometricUnlockInScreenOff")
            biometricUnlockField = bioFlagField

            count += XpBridge.hookAllMethods("sysui.bio_unlock", bioCls, "biometricUnlock") { chain ->
                val self = chain.thisObject
                if (self != null) {
                    biometricControllerRef = WeakReference(self)
                }
                val preFromSleep = inSleepOrDoze || !isDeviceInteractive() || runCatching {
                    self != null && (bioScreenOffField?.get(self) as? Boolean == true)
                }.getOrDefault(false)
                if (preFromSleep) {
                    biometricUnlockActiveMs = android.os.SystemClock.uptimeMillis()
                    scheduleBiometricForegroundRecovery()
                    hideForegroundImmediate()
                    // Direct fingerprint unlock from AOD/screen-off: commit UNLOCK BEFORE chain.proceed()
                    // so it always precedes synchronous onStartedWakingUp / showWallpaperScreenOnAnim calls.
                    onKeyguardVisibility(showing = false, animated = true, mode = 5, fromFullAod = true)
                }
                val res = chain.proceed()
                if (!preFromSleep) {
                    val postFromScreenOff = runCatching {
                        self != null && (bioScreenOffField?.get(self) as? Boolean == true)
                    }.getOrDefault(false)
                    if (postFromScreenOff) {
                        biometricUnlockActiveMs = android.os.SystemClock.uptimeMillis()
                        scheduleBiometricForegroundRecovery()
                        hideForegroundImmediate()
                        onKeyguardVisibility(showing = false, animated = true, mode = 5, fromFullAod = true)
                    }
                }
                res
            }
        }

        return count
    }

    private fun isBiometricUnlockInProgress(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - biometricUnlockActiveMs < 1400L) return true
        // When already awake on an interactive lockscreen (e.g. Face Unlock configured to stay on
        // lockscreen), never let a lingering mBiometricUnlock flag mute swipe tracking or depth.
        if (keyguardShowing && !inSleepOrDoze && isDeviceInteractive()) return false
        val ctrl = biometricControllerRef?.get() ?: return false
        return runCatching { biometricUnlockField?.get(ctrl) as? Boolean == true }.getOrDefault(false)
    }

    private fun hookNotificationPanelSwipe(cl: ClassLoader): Int {
        var count = 0

        // Primary 120Hz drag/fling expansion bus in HyperOS 4.0:
        // ShadeExpansionStateManager.onPanelExpansionChanged(float fraction, boolean expanded, boolean tracking)
        val shadeMgrCls = XpBridge.findClassOrNull(CLS_SHADE_EXPANSION, cl)
        if (shadeMgrCls != null) {
            count += XpBridge.hookAllMethods("sysui.shade_exp", shadeMgrCls, "onPanelExpansionChanged") { chain ->
                val res = chain.proceed()
                val frac = chain.args.getOrNull(0) as? Float
                val tracking = (chain.args.getOrNull(2) as? Boolean) ?: true
                if (frac != null && keyguardShowing) {
                    emitUnlockRatio(1f - frac, tracking)
                }
                res
            }
        }

        // Secondary backup directly on NotificationPanelViewController (HyperOS 4.0 signatures)
        val panelCls = XpBridge.findClassOrNull(CLS_NOTIF_PANEL, cl)
        if (panelCls != null) {
            val barStateField = findFieldUp(panelCls, "mBarState")
            val trackingField = findFieldUp(panelCls, "mTracking")
            val maxHeightMethod = runCatching {
                panelCls.getDeclaredMethod("getMaxPanelHeight\$1").apply { isAccessible = true }
            }.getOrNull()

            count += XpBridge.hookAllMethods("sysui.panel_bouncer", panelCls, "setBouncerShowing") { chain ->
                val showing = chain.args.getOrNull(0) as? Boolean
                if (showing != null) {
                    onBouncerVisibilityChanged(showing, source = "npvc_bouncer")
                }
                chain.proceed()
            }
            count += XpBridge.hookAllMethods("sysui.panel_frac", panelCls, "setExpandedFraction") { chain ->
                val res = chain.proceed()
                val self = chain.thisObject
                val frac = chain.args.getOrNull(0) as? Float
                if (self != null && frac != null && isKeyguardBarState(self, barStateField)) {
                    val tracking = runCatching { trackingField?.get(self) as? Boolean }.getOrNull() ?: true
                    emitUnlockRatio(1f - frac, tracking)
                }
                res
            }
            count += XpBridge.hookAllMethods("sysui.panel_h", panelCls, "setExpandedHeight") { chain ->
                val res = chain.proceed()
                val self = chain.thisObject
                val h = chain.args.getOrNull(0) as? Float
                if (self != null && h != null && isKeyguardBarState(self, barStateField)) {
                    val maxH = runCatching { (maxHeightMethod?.invoke(self) as? Number)?.toFloat() }.getOrNull()
                        ?: (containerRef?.get()?.resources?.displayMetrics?.heightPixels?.toFloat() ?: 0f)
                    if (maxH > 100f) {
                        val frac = (h / maxH).coerceIn(0f, 1f)
                        val tracking = runCatching { trackingField?.get(self) as? Boolean }.getOrNull() ?: true
                        emitUnlockRatio(1f - frac, tracking)
                    }
                }
                res
            }
        }
        return count
    }

    private fun isKeyguardBarState(panel: Any, barStateField: java.lang.reflect.Field?): Boolean {
        val state = runCatching { barStateField?.get(panel) as? Int }.getOrNull()
        // StatusBarState.KEYGUARD == 1
        return state == 1
    }

    private fun scheduleBiometricForegroundRecovery() {
        mainHandler.removeCallbacks(biometricRefreshRunnable)
        mainHandler.postDelayed(biometricRefreshRunnable, 1500L)
    }

    private fun onBouncerVisibilityChanged(showing: Boolean, source: String) {
        if (bouncerShowing == showing) return
        bouncerShowing = showing
        mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
        val now = android.os.SystemClock.uptimeMillis()
        if (showing) {
            if (!keyguardShowing || inSleepOrDoze || !isDeviceInteractive() || (now - unlockCommittedMs < 800L)) {
                return
            }
            // Entering password/PIN bouncer: hide lockscreen depth and glide smoothly to desktop
            // (Unlock) pose so the wallpaper never snaps back to Locked, and subsequent PIN/fp
            // unlock continues seamlessly onto Home.
            hideForegroundImmediate()
            lastReportedPanelRatio = 1f
            BridgeClient.onKeyguardRatio(1f, 260L)
            XpBridge.log("Bouncer entered ($source) -> target desktop pose")
        } else {
            // Exiting bouncer: wait briefly (60ms) so an authentic PIN unlock's keyguard exit
            // signal wins without a backward twitch; if still locked, spring back to LOCKED.
            if (keyguardShowing && !inSleepOrDoze && !isBiometricUnlockInProgress() &&
                isDeviceInteractive() && (now - unlockCommittedMs >= 800L)
            ) {
                mainHandler.postDelayed(bouncerCancelReturnRunnable, 60L)
            }
        }
    }

    private fun emitUnlockRatio(rawRatio: Float, tracking: Boolean) {
        if (!keyguardShowing || !isDeviceInteractive()) return
        if (tracking && rawRatio > 0.02f) {
            // Screen is already interactive and user is actively dragging up on keyguard;
            // clear any lagging sleep/doze or biometric-unlock latch so manual drag tracking
            // is never dropped (e.g. Face Unlock staying on lockscreen).
            inSleepOrDoze = false
            biometricUnlockActiveMs = 0L
        } else if (inSleepOrDoze || isBiometricUnlockInProgress()) {
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - unlockCommittedMs < 800L) return
        // While primary bouncer (PIN/password) is open, NotificationPanelViewController resets its
        // own expandedFraction back to 1.0 (rawRatio = 0.0); block that reset so the wallpaper
        // stays smoothly in the desktop (Unlock) pose until either unlocked or cancelled.
        if (bouncerShowing) return
        val unlockRatio = rawRatio.coerceIn(0f, 1f)
        if (kotlin.math.abs(unlockRatio - lastReportedPanelRatio) < 0.002f) return
        lastReportedPanelRatio = unlockRatio
        // Follow both finger drag AND SystemUI's 120Hz fling curve 1:1 (durationMs = 0L) for
        // intermediate values so fling frames < 0.5 never yank the wallpaper back toward LOCKED;
        // send spring-settle duration only when settling back onto the LOCKED rest endpoint.
        val durationMs = if (!tracking && unlockRatio <= 0.01f) 220L else 0L
        BridgeClient.onKeyguardRatio(unlockRatio, durationMs)
        if (keyguardShowing) {
            val tv = foregroundViewRef?.get()
            if (tv != null && (tv.visibility != View.VISIBLE || tv.alpha < 0.99f)) {
                mainHandler.post {
                    refreshForegroundVisibility()
                }
            }
        }
    }

    private fun isDeviceInteractive(context: Context? = null): Boolean {
        val ctx = context ?: foregroundViewRef?.get()?.context ?: BridgeClient.currentApplication() ?: return true
        val pm = runCatching { ctx.getSystemService(PowerManager::class.java) }.getOrNull() ?: return true
        return pm.isInteractive
    }

    private fun hideForegroundImmediate() {
        val applyHide = Runnable {
            foregroundViewRef?.get()?.let { tv ->
                if (tv.alpha != 0f) {
                    tv.alpha = 0f
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyHide.run()
        } else {
            mainHandler.postAtFrontOfQueue(applyHide)
        }
    }

    private fun compensateForegroundParentScale() {
        val tv = foregroundViewRef?.get() ?: return
        val parent = tv.parent as? View ?: return
        val sx = parent.scaleX
        val sy = parent.scaleY
        if (kotlin.math.abs(sx - 1f) > 0.0005f || kotlin.math.abs(sy - 1f) > 0.0005f) {
            if (sx > 0.1f && sy > 0.1f) {
                tv.pivotX = parent.pivotX
                tv.pivotY = parent.pivotY
                tv.scaleX = 1f / sx
                tv.scaleY = 1f / sy
            }
        } else if (tv.scaleX != 1f || tv.scaleY != 1f) {
            tv.scaleX = 1f
            tv.scaleY = 1f
        }
    }

    private fun findFieldUp(cls: Class<*>, name: String): java.lang.reflect.Field? {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun onKeyguardVisibility(showing: Boolean, animated: Boolean, mode: Int, fromFullAod: Boolean) {
        keyguardShowing = showing
        if (!showing) {
            inSleepOrDoze = false
            bouncerShowing = false
            mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
            mainHandler.removeCallbacks(biometricRefreshRunnable)
            unlockCommittedMs = android.os.SystemClock.uptimeMillis()
            lastReportedPanelRatio = 1f
            // Synchronously hide foreground TextureView pixels WITHOUT setting View.GONE:
            // keeping TextureView mounted avoids destroying its SurfaceTexture & relayouting
            // NotificationShadeWindow mid-unlock (which otherwise causes a 1-frame flash on OLED).
            hideForegroundImmediate()
        } else {
            bouncerShowing = false
            mainHandler.removeCallbacks(bouncerCancelReturnRunnable)
            lastReportedPanelRatio = 0f
        }
        BridgeClient.onKeyguardState(showing, animated, mode, fromFullAod)
        if (showing) {
            mainHandler.post {
                ensureForegroundLayerMounted()
                refreshForegroundVisibility()
            }
        }
    }

    private fun onClockContainerAttached(container: View) {
        containerRef = WeakReference(container)
        val appCtx = container.context.applicationContext
        BridgeClient.init(appCtx, HyperPosterContract.PROCESS_SYSTEMUI, "$lastSummary attached")
        ensureForegroundLayerMounted()
        refreshForegroundVisibility()
    }

    private fun removeAllForegroundViews() {
        val fgLayer = locateForegroundLayer()
        if (fgLayer != null) {
            for (i in fgLayer.childCount - 1 downTo 0) {
                val child = fgLayer.getChildAt(i)
                if (child?.tag == HyperPosterContract.TAG_FOREGROUND_VIEW) {
                    fgLayer.removeViewAt(i)
                }
            }
        }
        foregroundViewRef = null
        handedOverTexture = null
        handedOverW = 0
        handedOverH = 0
        activeSurface?.let { runCatching { it.release() } }
        activeSurface = null
    }

    private fun ensureForegroundLayerMounted(forceRecreate: Boolean = false) {
        val fgLayer = locateForegroundLayer() ?: run {
            XpBridge.warn("keyguard_foreground_layer ViewGroup not found yet")
            return
        }
        val layerCtx = fgLayer.context

        val currentOwned = foregroundViewRef?.get()
        if (!forceRecreate && currentOwned != null && currentOwned.parent === fgLayer) {
            if (currentOwned.isAvailable) {
                handOverSurface(currentOwned.surfaceTexture, currentOwned.width, currentOwned.height)
            }
            return
        }

        // Remove any stale/duplicate TextureViews (e.g. from a previous LSPosed hot-reload or
        // dead HyperPoster process) so the new TextureView gets a fresh, clean SurfaceTexture
        // with zero stale foreground pixels and zero BufferQueue producer conflicts.
        removeAllForegroundViews()

        val tv = TextureView(layerCtx).apply {
            tag = HyperPosterContract.TAG_FOREGROUND_VIEW
            isOpaque = false
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = if (shouldShowForeground(context)) View.VISIBLE else View.GONE
            alpha = if (shouldExposeForegroundAlpha(context)) 1f else 0f
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    XpBridge.log("FG TextureView available ${width}x$height")
                    handOverSurface(st, width, height)
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    handOverSurface(st, width, height)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    XpBridge.log("FG TextureView destroyed")
                    BridgeClient.clearForegroundSurface()
                    handedOverTexture = null
                    handedOverW = 0
                    handedOverH = 0
                    activeSurface?.let { runCatching { it.release() } }
                    activeSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
        }

        fgLayer.addView(
            tv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        foregroundViewRef = WeakReference(tv)
        syncNativeDeductedForeground(fgLayer)
        BridgeClient.updateHeartbeat("$lastSummary fgLayer=MOUNTED")
        XpBridge.log("Mounted HyperPoster foreground TextureView inside keyguard_foreground_layer")
    }

    private fun syncNativeDeductedForeground(fgLayer: ViewGroup? = locateForegroundLayer()) {
        val layer = fgLayer ?: return
        val id = layer.resources.getIdentifier(
            "deducted_image_view",
            "id",
            HyperPosterContract.PROCESS_SYSTEMUI,
        )
        if (id == 0) return
        val deducted = layer.findViewById<View>(id) ?: return
        if (isHyperPosterActive(layer.context)) {
            // Suppress MIUI's leftover static cutout foreground (crop_subject) even if
            // SystemUI re-shows or animates it (e.g. when Glass Clock / lockscreen editor updates).
            deducted.clipBounds = emptyClipRect
            deducted.alpha = 0f
            if (deducted.visibility != View.GONE) {
                deducted.visibility = View.GONE
            }
        } else {
            if (deducted.clipBounds == emptyClipRect) {
                deducted.clipBounds = null
                deducted.alpha = 1f
            }
        }
    }

    private fun restoreNativeDeductedForeground() {
        val layer = locateForegroundLayer() ?: return
        val id = layer.resources.getIdentifier(
            "deducted_image_view",
            "id",
            HyperPosterContract.PROCESS_SYSTEMUI,
        )
        if (id == 0) return
        val deducted = layer.findViewById<View>(id) ?: return
        if (deducted.clipBounds == emptyClipRect) {
            deducted.clipBounds = null
            deducted.alpha = 1f
        }
    }

    private fun locateForegroundLayer(): ViewGroup? {
        val container = containerRef?.get()
        if (container != null) {
            val id = container.resources.getIdentifier(
                "keyguard_foreground_layer",
                "id",
                HyperPosterContract.PROCESS_SYSTEMUI,
            )
            if (id != 0) {
                val found = container.rootView?.findViewById<View>(id) as? ViewGroup
                if (found != null) return found
            }
        }
        // Fallback after LSPosed hot-reload when onAttachedToWindow has already fired earlier:
        // scan WindowManagerGlobal.mViews inside SystemUI to locate keyguard_foreground_layer.
        return runCatching {
            val wmgCls = Class.forName("android.view.WindowManagerGlobal")
            val wmg = wmgCls.getMethod("getInstance").invoke(null)
            val mViewsField = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }
            val views = mViewsField.get(wmg) as? List<*> ?: return@runCatching null
            for (v in views) {
                val root = v as? View ?: continue
                val id = root.resources.getIdentifier(
                    "keyguard_foreground_layer",
                    "id",
                    HyperPosterContract.PROCESS_SYSTEMUI,
                )
                if (id != 0) {
                    val found = root.findViewById<View>(id) as? ViewGroup
                    if (found != null) return@runCatching found
                }
            }
            null
        }.getOrNull()
    }

    private fun handOverSurface(st: SurfaceTexture?, width: Int, height: Int) {
        if (st == null || width <= 0 || height <= 0) return
        val existing = activeSurface
        if (st === handedOverTexture && width == handedOverW && height == handedOverH &&
            existing != null && existing.isValid
        ) {
            return
        }
        val prev = activeSurface
        activeSurface = null
        if (prev != null) {
            runCatching { prev.release() }
        }
        val newSurface = Surface(st)
        activeSurface = newSurface
        handedOverTexture = st
        handedOverW = width
        handedOverH = height
        BridgeClient.setForegroundSurface(newSurface, width, height)
    }

    private fun refreshForegroundVisibility() {
        syncNativeDeductedForeground()
        val tv = foregroundViewRef?.get() ?: return
        val keepMounted = shouldShowForeground(tv.context)
        val targetVis = if (keepMounted) View.VISIBLE else View.GONE
        if (tv.visibility != targetVis) {
            tv.visibility = targetVis
            if (keepMounted && tv.isAvailable) {
                handOverSurface(tv.surfaceTexture, tv.width, tv.height)
            }
        }
        val targetAlpha = if (keepMounted && shouldExposeForegroundAlpha(tv.context)) 1f else 0f
        if (tv.alpha != targetAlpha) {
            tv.alpha = targetAlpha
        }
        compensateForegroundParentScale()
    }

    private fun isHyperPosterActive(context: Context): Boolean {
        val wm = runCatching { WallpaperManager.getInstance(context) }.getOrNull() ?: return false
        val lockInfo = runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK) }.getOrNull()
        if (lockInfo?.packageName == HyperPosterContract.PACKAGE_NAME) return true
        val sysInfo = runCatching { wm.wallpaperInfo }.getOrNull()
        return sysInfo?.packageName == HyperPosterContract.PACKAGE_NAME
    }

    private fun shouldShowForeground(context: Context): Boolean =
        isHyperPosterActive(context)

    private fun shouldExposeForegroundAlpha(context: Context): Boolean =
        keyguardShowing &&
            !inSleepOrDoze &&
            !bouncerShowing &&
            !isBiometricUnlockInProgress() &&
            isDeviceInteractive(context) &&
            isHyperPosterActive(context)
}
