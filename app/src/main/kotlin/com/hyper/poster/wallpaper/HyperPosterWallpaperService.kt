package com.hyper.poster.wallpaper

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterState
import com.hyper.poster.renderer.DualSurfaceRenderer
import com.hyper.poster.renderer.GyroParallaxController
import com.hyper.poster.renderer.PrototypeTestScene
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone HyperOS Super Wallpaper engine hosting [DualSurfaceRenderer].
 *
 * Implements both the official HyperOS SuperWallpaper signal contract (onAmbientModeChanged,
 * ACTION_AOD_OFFSET, com.android.systemui.SCREEN_ON, event_started_going_to_sleep, USER_PRESENT)
 * and receives real-time 120Hz unlockRatio + foreground Surface handover through [HyperPosterEngineHub].
 */
class HyperPosterWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = HyperPosterEngine()

    private inner class HyperPosterEngine : Engine() {
        private val renderer = DualSurfaceRenderer(
            initialScene = com.hyper.poster.library.PosterLibraryRepository.createActiveScene(),
            onDiagnosticError = { msg -> HyperPosterEngineHub.appendLog(msg) },
            onEffectiveStateChanged = { state ->
                if (!isPreview) {
                    HyperPosterEngineHub.onEffectiveStateChanged(state)
                }
            },
        )
        private val gyroController = GyroParallaxController(this@HyperPosterWallpaperService) { pitch, roll ->
            renderer.setGyroTilt(pitch, roll)
        }
        @Volatile
        private var engineVisible = false
        @Volatile
        private var lastPosterState = PosterState.LOCKED
        @Volatile
        private var gyroEnabled = true
        @Volatile
        private var homeZoomEnabled = true
        @Volatile
        private var surfaceAttached = false
        @Volatile
        private var engineDestroyed = false
        private val mainHandler = Handler(Looper.getMainLooper())
        private var lastAppliedSystemZoom: Boolean? = null
        private var cachedSessionField: Field? = null
        private var cachedWindowField: Field? = null
        private var cachedSetZoomMethod: Method? = null
        private var receiverRegistered = false
        private var usingMiuiScreenOn = false

        private val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isPreview) return
                val action = intent?.action ?: return
                when (action) {
                    ACTION_MIUI_SCREEN_ON -> {
                        usingMiuiScreenOn = true
                        val way = intent.getStringExtra("wakeupWay")
                            ?: intent.getStringExtra("wakeupReason")
                        HyperPosterEngineHub.onScreenState(true, way, source = "sysui_bcast")
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        if (!usingMiuiScreenOn) {
                            HyperPosterEngineHub.onScreenState(true, null, source = "android_screen_on")
                        }
                    }
                    ACTION_GOING_TO_SLEEP, Intent.ACTION_SCREEN_OFF -> {
                        HyperPosterEngineHub.onScreenState(false, null, source = "screen_off")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        HyperPosterEngineHub.onKeyguardState(
                            showing = false,
                            animated = true,
                            mode = 0,
                            fromFullAod = false,
                            source = "user_present",
                        )
                    }
                    ACTION_AOD_OFFSET -> {
                        // HyperOS AODUpdatePositionController broadcasts the absolute screen Y of
                        // the AOD clock (e.g. [0, 300..1200, 0]), NOT a relative wallpaper shift.
                        // Record for diagnostics only; never translate full-screen CAML canvas by it.
                        val arr = intent.getIntArrayExtra("action_aod_offset")
                        if (arr != null && arr.size >= 2) {
                            HyperPosterEngineHub.appendLog("AOD clock anchor ignored: (${arr[0]}, ${arr[1]})")
                        }
                    }
                }
            }
        }

        /**
         * Matches hidden @SystemApi `WallpaperService.Engine.shouldZoomOutWallpaper()Z` at runtime
         * so WindowManager does not apply an extra out-of-sync zoom on top of our dual-surface animation.
         */
        @Suppress("unused")
        fun shouldZoomOutWallpaper(): Boolean = false

        override fun onZoomChanged(zoom: Float) {
            // Handled exclusively by our unified DualSurfaceRenderer state machine.
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            syncAppearance(resources.configuration)
            setOffsetNotificationsEnabled(true)

            if (!isPreview) {
                HyperPosterEngineHub.registerLiveRenderer(renderer) { state, gyroOn, homeZoomOn ->
                    lastPosterState = state
                    gyroEnabled = gyroOn
                    homeZoomEnabled = homeZoomOn
                    updateGyroActiveState()
                    scheduleSystemZoomSync()
                }
                registerSuperWallpaperReceivers()
                syncInitialDeviceState()
            } else {
                renderer.transitionTo(PosterState.LOCKED, source = "preview", immediate = true)
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            surfaceAttached = true
            val dm = resources.displayMetrics
            val frame = holder.surfaceFrame
            val w = frame.width().coerceAtLeast(dm.widthPixels)
            val h = frame.height().coerceAtLeast(dm.heightPixels)
            renderer.attachBackground(holder, w, h, dm.widthPixels, dm.heightPixels)
            if (!isPreview) {
                syncSystemZoomOnMain(force = true)
                // Re-apply after Engine.updateSurface() finishes in case framework resets it post-callback.
                mainHandler.post { syncSystemZoomOnMain(force = true) }
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            val dm = resources.displayMetrics
            if (!isPreview) {
                HyperPosterEngineHub.appendLog("BG SurfaceChanged raw=${width}x$height vp=${dm.widthPixels}x${dm.heightPixels}")
            }
            renderer.attachBackground(holder, width, height, dm.widthPixels, dm.heightPixels)
        }

        override fun onOffsetsChanged(
            xOffset: Float,
            yOffset: Float,
            xOffsetStep: Float,
            yOffsetStep: Float,
            xPixelOffset: Int,
            yPixelOffset: Int,
        ) {
            super.onOffsetsChanged(xOffset, yOffset, xOffsetStep, yOffsetStep, xPixelOffset, yPixelOffset)
            renderer.onWallpaperOffset(xOffset)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            surfaceAttached = false
            renderer.detachBackground()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            engineVisible = visible
            renderer.setVisible(visible)
            updateGyroActiveState()
            if (visible && !isPreview) {
                scheduleSystemZoomSync()
            }
        }

        /**
         * Matches hidden @SystemApi `WallpaperService.Engine.onAmbientModeChanged(ZJ)V` at runtime
         * when HyperOS AOD activates super wallpaper ambient mode.
         */
        @Suppress("unused")
        fun onAmbientModeChanged(inAmbientMode: Boolean, animationDuration: Long) {
            if (isPreview) return
            HyperPosterEngineHub.onFullAod(inAmbientMode, source = "ambient_mode")
            if (inAmbientMode) {
                sendAodClockAvoidanceHint()
            }
        }

        override fun onCommand(
            action: String?,
            x: Int,
            y: Int,
            z: Int,
            extras: Bundle?,
            resultRequested: Boolean,
        ): Bundle? {
            if (!isPreview && action != null) {
                when (action) {
                    "android.wallpaper.goingtosleep" -> {
                        HyperPosterEngineHub.onFullAod(true, source = "cmd_sleep")
                    }
                    "android.wallpaper.wakingup" -> {
                        val km = getSystemService(KeyguardManager::class.java)
                        val reason = if (km?.isKeyguardLocked == false) "fp_cmd_wake" else null
                        HyperPosterEngineHub.onScreenState(true, reason, source = "cmd_wake")
                    }
                    "android.wallpaper.keyguardgoingaway" -> {
                        HyperPosterEngineHub.onKeyguardState(
                            showing = false,
                            animated = true,
                            mode = 0,
                            fromFullAod = false,
                            source = "cmd_unlock",
                        )
                    }
                }
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onDestroy() {
            engineDestroyed = true
            surfaceAttached = false
            mainHandler.removeCallbacksAndMessages(null)
            if (!isPreview) {
                applySystemWallpaperZoom(false, force = true)
            }
            gyroController.setActive(false)
            if (!isPreview) {
                unregisterSuperWallpaperReceivers()
                HyperPosterEngineHub.unregisterLiveRenderer(renderer)
            }
            renderer.destroy()
            super.onDestroy()
        }

        private fun updateGyroActiveState() {
            val shouldRun = !isPreview && engineVisible && gyroEnabled && lastPosterState != PosterState.SLEEP
            gyroController.setActive(shouldRun)
        }

        private fun scheduleSystemZoomSync() {
            if (isPreview || engineDestroyed) return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                syncSystemZoomOnMain(force = false)
            } else {
                mainHandler.post { syncSystemZoomOnMain(force = false) }
            }
        }

        /**
         * Dynamically toggles WindowManager's `WindowState.mShouldScaleWallpaper` so HyperOS's
         * `MiuiWallpaperSurfaceAnimation` runs native 120Hz hardware spring zoom-out when opening
         * apps from Home (`PosterState.UNLOCK`), while strictly disabling WMS scaling on Lockscreen
         * and AOD (`LOCKED` / `SLEEP`) so dual-surface depth layers stay 1:1 aligned.
         */
        private fun syncSystemZoomOnMain(force: Boolean) {
            if (isPreview || engineDestroyed || !surfaceAttached) return
            val desired = homeZoomEnabled && lastPosterState == PosterState.UNLOCK
            applySystemWallpaperZoom(desired, force = force)
        }

        private fun applySystemWallpaperZoom(enabled: Boolean, force: Boolean) {
            if (!force && lastAppliedSystemZoom == enabled) return
            ensureHiddenApiExemptions()
            val result = runCatching {
                val sessionField = cachedSessionField
                    ?: WallpaperService.Engine::class.java.getDeclaredField("mSession").apply {
                        isAccessible = true
                    }.also { cachedSessionField = it }
                val windowField = cachedWindowField
                    ?: WallpaperService.Engine::class.java.getDeclaredField("mWindow").apply {
                        isAccessible = true
                    }.also { cachedWindowField = it }

                val session = sessionField.get(this) ?: return
                val windowObj = windowField.get(this) ?: return
                val windowBinder: IBinder = when (windowObj) {
                    is IBinder -> windowObj
                    is IInterface -> windowObj.asBinder()
                    else -> error("Unexpected mWindow type: ${windowObj.javaClass.name}")
                }
                val method = cachedSetZoomMethod
                    ?: findSetShouldZoomOutMethod(session.javaClass)?.also { cachedSetZoomMethod = it }
                    ?: error("setShouldZoomOutWallpaper(IBinder, boolean) not found on ${session.javaClass.name}")
                method.invoke(session, windowBinder, enabled)
            }
            if (result.isSuccess) {
                if (lastAppliedSystemZoom != enabled) {
                    lastAppliedSystemZoom = enabled
                    HyperPosterEngineHub.appendLog("SystemZoomOut -> $enabled (state=$lastPosterState)")
                }
            } else {
                val err = result.exceptionOrNull()?.let { it.cause ?: it }
                Log.w(TAG, "setShouldZoomOutWallpaper($enabled) failed", err)
                HyperPosterEngineHub.appendLog(
                    "SystemZoomOut($enabled) failed: ${err?.javaClass?.simpleName}:${err?.message}",
                )
            }
        }

        private fun findSetShouldZoomOutMethod(sessionClass: Class<*>): Method? {
            runCatching {
                return sessionClass.getMethod(
                    "setShouldZoomOutWallpaper",
                    IBinder::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }
            }
            var cur: Class<*>? = sessionClass
            while (cur != null) {
                cur.declaredMethods.firstOrNull { m ->
                    m.name == "setShouldZoomOutWallpaper" &&
                        m.parameterCount == 2 &&
                        m.parameterTypes[0] == IBinder::class.java &&
                        m.parameterTypes[1] == Boolean::class.javaPrimitiveType
                }?.let {
                    it.isAccessible = true
                    return it
                }
                cur = cur.superclass
            }
            return null
        }

        fun onConfigUpdated(config: Configuration) {
            syncAppearance(config)
        }

        private fun syncAppearance(config: Configuration) {
            val isDark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val appearance = if (isDark) PosterAppearance.DARK else PosterAppearance.LIGHT
            renderer.setAppearance(appearance)
            if (!isPreview) {
                HyperPosterEngineHub.onAppearanceChanged(appearance)
            }
        }

        private fun syncInitialDeviceState() {
            val pm = getSystemService(PowerManager::class.java)
            val km = getSystemService(KeyguardManager::class.java)
            val initialState = when {
                pm?.isInteractive == false -> PosterState.SLEEP
                km?.isKeyguardLocked == true -> PosterState.LOCKED
                else -> PosterState.UNLOCK
            }
            lastPosterState = initialState
            renderer.transitionTo(initialState, source = "init_state", immediate = true)
            updateGyroActiveState()
        }

        private fun sendAodClockAvoidanceHint() {
            runCatching {
                val intent = Intent(ACTION_AOD_INIT_POSITION).apply {
                    putExtra("aod_position", 0)
                }
                sendBroadcast(intent)
            }
        }

        private fun registerSuperWallpaperReceivers() {
            if (receiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(ACTION_MIUI_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(ACTION_GOING_TO_SLEEP)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(ACTION_AOD_OFFSET)
            }
            ContextCompat.registerReceiver(
                this@HyperPosterWallpaperService,
                stateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
            receiverRegistered = true
        }

        private fun unregisterSuperWallpaperReceivers() {
            if (!receiverRegistered) return
            runCatching { unregisterReceiver(stateReceiver) }
            receiverRegistered = false
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        HyperPosterEngineHub.onAppearanceChanged(
            if (isDark) PosterAppearance.DARK else PosterAppearance.LIGHT,
        )
        Log.d(TAG, "Configuration updated: dark=$isDark")
    }

    companion object {
        private const val TAG = "HyperPoster-WP"
        private const val ACTION_MIUI_SCREEN_ON = "com.android.systemui.SCREEN_ON"
        private const val ACTION_GOING_TO_SLEEP = "event_started_going_to_sleep"
        private const val ACTION_AOD_OFFSET = "miui.miwallpaper.action.ACTION_AOD_OFFSET"
        private const val ACTION_AOD_INIT_POSITION = "com.miui.miwallpaper.aod_init_positon"
        private val hiddenApiExempted = AtomicBoolean(false)

        private fun ensureHiddenApiExemptions() {
            if (hiddenApiExempted.compareAndSet(false, true)) {
                runCatching {
                    HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/service/wallpaper/WallpaperService\$Engine;",
                        "Landroid/view/IWindowSession;",
                    )
                }
            }
        }
    }
}
