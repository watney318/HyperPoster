package com.hyper.poster

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterState
import com.hyper.poster.ipc.HyperPosterContract
import com.hyper.poster.renderer.DualSurfaceRenderer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class ChannelDiagnostics(
    val wallpaperEngineActive: Boolean = false,
    val foregroundAttached: Boolean = false,
    val foregroundWidth: Int = 0,
    val foregroundHeight: Int = 0,
    val currentState: PosterState = PosterState.LOCKED,
    val appearance: PosterAppearance = PosterAppearance.DARK,
    val lastRatio: Float = 0f,
    val lastSignalSource: String = "init",
    val systemUiHookStatus: String = "未收到心跳",
    val miWallpaperHookStatus: String = "未收到心跳",
    val aodEditorHookStatus: String = "未收到心跳（请在 LSPosed 勾选 息屏与锁屏编辑）",
    val showForegroundOverlay: Boolean = true,
    val showTelemetryHud: Boolean = true,
    val gyroEnabled: Boolean = true,
    val homeWallpaperZoomEnabled: Boolean = true,
    val systemFullAodEnabled: Boolean = false,
    val recentLogs: List<String> = emptyList(),
)

/**
 * In-process hub bridging [com.hyper.poster.ipc.HyperPosterBridgeService],
 * [com.hyper.poster.wallpaper.HyperPosterWallpaperService], and [MainActivity].
 */
object HyperPosterEngineHub {
    private const val PREFS_NAME = "hyperposter_prefs"
    private const val KEY_SHOW_FG = "show_fg_overlay"
    private const val KEY_SHOW_HUD = "show_telemetry_hud"
    private const val KEY_GYRO_ENABLED = "gyro_parallax_enabled"
    private const val KEY_HOME_ZOOM_ENABLED = "home_wallpaper_zoom_enabled"
    private const val MAX_LOG_LINES = 40

    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var prefs: SharedPreferences? = null
    private var liveRenderer: DualSurfaceRenderer? = null
    private var enginePolicyListener: ((state: PosterState, gyroEnabled: Boolean, homeZoomEnabled: Boolean) -> Unit)? = null
    private var pendingForegroundSurface: Surface? = null
    private var pendingFgWidth: Int = 0
    private var pendingFgHeight: Int = 0
    private var pendingShadeSurface: Surface? = null
    private var pendingShadeWidth: Int = 0
    private var pendingShadeHeight: Int = 0
    private var pendingMusicCoverActive: Boolean = false
    private var pendingMusicCoverBitmap: Bitmap? = null
    private val coverDecodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperPoster-CoverDecode").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val coverOverrideSeq = AtomicLong(0L)

    @Volatile
    private var systemUiHookActive: Boolean = false

    private val _diagnostics = MutableStateFlow(ChannelDiagnostics())
    val diagnostics: StateFlow<ChannelDiagnostics> = _diagnostics

    fun init(context: Context) {
        val deviceCtx = context.createDeviceProtectedStorageContext()
        val sp = deviceCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        val showFg = sp.getBoolean(KEY_SHOW_FG, true)
        val showHud = sp.getBoolean(KEY_SHOW_HUD, true)
        val gyroEnabled = sp.getBoolean(KEY_GYRO_ENABLED, true)
        val homeZoomEnabled = sp.getBoolean(KEY_HOME_ZOOM_ENABLED, true)
        _diagnostics.update {
            it.copy(
                showForegroundOverlay = showFg,
                showTelemetryHud = showHud,
                gyroEnabled = gyroEnabled,
                homeWallpaperZoomEnabled = homeZoomEnabled,
            )
        }
    }

    fun registerLiveRenderer(
        renderer: DualSurfaceRenderer,
        onEnginePolicyChanged: ((state: PosterState, gyroEnabled: Boolean, homeZoomEnabled: Boolean) -> Unit)? = null,
    ) {
        val diag: ChannelDiagnostics
        synchronized(lock) {
            liveRenderer = renderer
            enginePolicyListener = onEnginePolicyChanged
            diag = _diagnostics.value
            renderer.setOptions(
                diag.showForegroundOverlay,
                diag.showTelemetryHud,
                0f,
                diag.gyroEnabled,
            )
            val surf = pendingForegroundSurface
            if (surf != null && surf.isValid) {
                renderer.setForegroundSurface(surf, pendingFgWidth, pendingFgHeight)
                pendingForegroundSurface = null
            }
            val shadeSurf = pendingShadeSurface
            if (shadeSurf != null && shadeSurf.isValid) {
                renderer.setLockShadeSurface(shadeSurf, pendingShadeWidth, pendingShadeHeight)
                pendingShadeSurface = null
            }
            if (pendingMusicCoverActive && pendingMusicCoverBitmap?.isRecycled == false) {
                renderer.setMusicCoverOverride(true, pendingMusicCoverBitmap)
            }
        }
        onEnginePolicyChanged?.invoke(diag.currentState, diag.gyroEnabled, diag.homeWallpaperZoomEnabled)
        _diagnostics.update { it.copy(wallpaperEngineActive = true) }
        appendLog("WallpaperEngine: live renderer attached")
    }

    fun unregisterLiveRenderer(renderer: DualSurfaceRenderer) {
        synchronized(lock) {
            if (liveRenderer === renderer) {
                liveRenderer = null
                enginePolicyListener = null
            }
        }
        _diagnostics.update { it.copy(wallpaperEngineActive = false, foregroundAttached = false) }
        appendLog("WallpaperEngine: live renderer detached")
    }

    fun switchActiveScene(scene: com.hyper.poster.renderer.PosterScene, label: String) {
        synchronized(lock) {
            liveRenderer?.setScene(scene)
        }
        appendLog("Switched live wallpaper scene -> $label")
    }

    fun setOptions(
        showForeground: Boolean,
        showHud: Boolean,
        gyroEnabled: Boolean = _diagnostics.value.gyroEnabled,
        homeWallpaperZoomEnabled: Boolean = _diagnostics.value.homeWallpaperZoomEnabled,
    ) {
        prefs?.edit()
            ?.putBoolean(KEY_SHOW_FG, showForeground)
            ?.putBoolean(KEY_SHOW_HUD, showHud)
            ?.putBoolean(KEY_GYRO_ENABLED, gyroEnabled)
            ?.putBoolean(KEY_HOME_ZOOM_ENABLED, homeWallpaperZoomEnabled)
            ?.apply()
        val listener: ((PosterState, Boolean, Boolean) -> Unit)?
        val state: PosterState
        synchronized(lock) {
            liveRenderer?.setOptions(showForeground, showHud, 0f, gyroEnabled)
            listener = enginePolicyListener
            state = _diagnostics.value.currentState
        }
        _diagnostics.update {
            it.copy(
                showForegroundOverlay = showForeground,
                showTelemetryHud = showHud,
                gyroEnabled = gyroEnabled,
                homeWallpaperZoomEnabled = homeWallpaperZoomEnabled,
            )
        }
        listener?.invoke(state, gyroEnabled, homeWallpaperZoomEnabled)
    }

    /**
     * When SystemUI hooks are active, ignore late unfiltered mirrored signals from
     * `com.miui.miwallpaper` (`MiuiKeyguardWallpaperRemoteService`) so they cannot bypass
     * SystemUI's sleep/biometric guards; keep them only as a fallback if SystemUI is unhooked.
     */
    private fun isRedundantMiWallpaperMirror(source: String): Boolean =
        systemUiHookActive && source.startsWith("${HyperPosterContract.PROCESS_MIWALLPAPER}:")

    fun onKeyguardRatio(ratio: Float, durationMs: Long, source: String) {
        if (isRedundantMiWallpaperMirror(source)) return
        synchronized(lock) {
            liveRenderer?.onUnlockRatio(ratio, durationMs, source)
        }
        _diagnostics.update {
            it.copy(lastRatio = ratio, lastSignalSource = source)
        }
    }

    fun onKeyguardState(showing: Boolean, animated: Boolean, mode: Int, fromFullAod: Boolean, source: String) {
        if (isRedundantMiWallpaperMirror(source)) return
        val target = if (showing) PosterState.LOCKED else PosterState.UNLOCK
        synchronized(lock) {
            // Always animate lock <-> unlock transitions smoothly via damped spring so entering Home
            // never visually pops even when SystemUI dispatches animated=false.
            liveRenderer?.transitionTo(target, source = source, immediate = false)
        }
        _diagnostics.update {
            it.copy(
                lastRatio = if (showing) 0f else 1f,
                lastSignalSource = source,
            )
        }
        appendLog("$source -> state=$target anim=$animated mode=$mode fromAod=$fromFullAod")
    }

    fun onScreenState(screenOn: Boolean, wakeupReason: String?, source: String) {
        if (isRedundantMiWallpaperMirror(source)) return
        val isFp = wakeupReason != null && (
            wakeupReason.contains("fp", ignoreCase = true) ||
                wakeupReason.contains("fingerprint", ignoreCase = true) ||
                wakeupReason.contains("biometric", ignoreCase = true) ||
                wakeupReason.contains("gxzw", ignoreCase = true) ||
                wakeupReason.contains("fod", ignoreCase = true)
            )
        val target = when {
            !screenOn -> PosterState.SLEEP
            isFp -> PosterState.UNLOCK
            else -> PosterState.LOCKED
        }
        synchronized(lock) {
            liveRenderer?.transitionTo(target, source = source)
        }
        _diagnostics.update {
            it.copy(
                lastRatio = if (target == PosterState.LOCKED) 0f else it.lastRatio,
                lastSignalSource = source,
            )
        }
        appendLog("$source -> screenOn=$screenOn reason=${wakeupReason ?: "-"} => $target")
    }

    fun onFullAod(fullAod: Boolean, source: String) {
        val target = if (fullAod) PosterState.SLEEP else PosterState.LOCKED
        synchronized(lock) {
            liveRenderer?.transitionTo(target, source = source)
        }
        _diagnostics.update {
            it.copy(
                lastRatio = if (target == PosterState.LOCKED) 0f else it.lastRatio,
                lastSignalSource = source,
            )
        }
        appendLog("$source -> fullAod=$fullAod => $target")
    }

    fun onSystemFullAodModeChanged(enabled: Boolean, source: String) {
        val prev = _diagnostics.value.systemFullAodEnabled
        _diagnostics.update { it.copy(systemFullAodEnabled = enabled) }
        if (prev != enabled) {
            appendLog("$source -> systemFullAodEnabled=$enabled")
        }
    }

    /** Called by [DualSurfaceRenderer] only when a state transition is actually accepted. */
    fun onEffectiveStateChanged(state: PosterState) {
        val listener: ((PosterState, Boolean, Boolean) -> Unit)?
        val gyroOn: Boolean
        val homeZoomOn: Boolean
        synchronized(lock) {
            listener = enginePolicyListener
            gyroOn = _diagnostics.value.gyroEnabled
            homeZoomOn = _diagnostics.value.homeWallpaperZoomEnabled
        }
        _diagnostics.update { it.copy(currentState = state) }
        listener?.invoke(state, gyroOn, homeZoomOn)
    }

    fun onAodOffset(offsetX: Int, offsetY: Int) {
        synchronized(lock) {
            liveRenderer?.setAodOffset(offsetX, offsetY)
        }
        appendLog("ACTION_AOD_OFFSET -> ($offsetX, $offsetY)")
    }

    fun onAppearanceChanged(appearance: PosterAppearance) {
        synchronized(lock) {
            liveRenderer?.setAppearance(appearance)
        }
        _diagnostics.update { it.copy(appearance = appearance) }
    }

    fun setMusicCoverOverride(active: Boolean, imageFd: ParcelFileDescriptor?, source: String) {
        val seq = coverOverrideSeq.incrementAndGet()
        if (!active || imageFd == null) {
            runCatching { imageFd?.close() }
            synchronized(lock) {
                pendingMusicCoverActive = false
                pendingMusicCoverBitmap = null
                liveRenderer?.setMusicCoverOverride(false, null)
            }
            appendLog("$source -> musicCover=OFF")
            return
        }
        coverDecodeExecutor.execute {
            val bmp = try {
                BitmapFactory.decodeFileDescriptor(imageFd.fileDescriptor)
            } catch (t: Throwable) {
                appendLog("$source -> decode failed: ${t.message}")
                null
            } finally {
                runCatching { imageFd.close() }
            }
            if (seq != coverOverrideSeq.get()) {
                return@execute
            }
            if (bmp == null) {
                synchronized(lock) {
                    pendingMusicCoverActive = false
                    pendingMusicCoverBitmap = null
                    liveRenderer?.setMusicCoverOverride(false, null)
                }
                return@execute
            }
            synchronized(lock) {
                if (seq != coverOverrideSeq.get()) return@synchronized
                pendingMusicCoverActive = true
                pendingMusicCoverBitmap = bmp
                liveRenderer?.setMusicCoverOverride(true, bmp)
            }
            appendLog("$source -> musicCover=ON (${bmp.width}x${bmp.height})")
        }
    }

    fun setForegroundSurface(surface: Surface?, width: Int, height: Int) {
        val valid = surface != null && surface.isValid && width > 0 && height > 0
        synchronized(lock) {
            val renderer = liveRenderer
            if (renderer != null) {
                pendingForegroundSurface?.let { runCatching { it.release() } }
                pendingForegroundSurface = null
                renderer.setForegroundSurface(if (valid) surface else null, width, height)
            } else {
                pendingForegroundSurface?.let { runCatching { it.release() } }
                pendingForegroundSurface = if (valid) surface else null
                pendingFgWidth = width
                pendingFgHeight = height
            }
        }
        _diagnostics.update {
            it.copy(
                foregroundAttached = valid,
                foregroundWidth = if (valid) width else 0,
                foregroundHeight = if (valid) height else 0,
            )
        }
        appendLog(if (valid) "FG Surface attached (${width}x$height)" else "FG Surface cleared")
    }

    fun setLockShadeSurface(surface: Surface?, width: Int, height: Int) {
        val valid = surface != null && surface.isValid && width > 0 && height > 0
        synchronized(lock) {
            val renderer = liveRenderer
            if (renderer != null) {
                pendingShadeSurface?.let { runCatching { it.release() } }
                pendingShadeSurface = null
                renderer.setLockShadeSurface(if (valid) surface else null, width, height)
            } else {
                pendingShadeSurface?.let { runCatching { it.release() } }
                pendingShadeSurface = if (valid) surface else null
                pendingShadeWidth = width
                pendingShadeHeight = height
            }
        }
        appendLog(if (valid) "LockShade Surface attached (${width}x$height)" else "LockShade Surface cleared")
    }

    fun onLockShadeProgress(active: Boolean, progress: Float, settledOpen: Boolean, source: String) {
        synchronized(lock) {
            liveRenderer?.onLockShadeProgress(active, progress, settledOpen, source)
        }
    }

    fun onLockShadeSurfaceVisibility(visibilityMode: Int) {
        synchronized(lock) {
            liveRenderer?.setLockShadeSurfaceVisibility(visibilityMode)
        }
    }

    fun recordHeartbeat(processName: String, detail: String) {
        if (processName == HyperPosterContract.PROCESS_SYSTEMUI) {
            systemUiHookActive = true
        }
        val stamp = timeFormat.format(Date())
        val summary = "$stamp · $detail"
        _diagnostics.update {
            when (processName) {
                HyperPosterContract.PROCESS_SYSTEMUI -> it.copy(systemUiHookStatus = summary)
                HyperPosterContract.PROCESS_MIWALLPAPER -> it.copy(miWallpaperHookStatus = summary)
                HyperPosterContract.PROCESS_MIUI_AOD -> it.copy(aodEditorHookStatus = summary)
                else -> it
            }
        }
        appendLog("Heartbeat[$processName]: $detail")
    }

    fun appendLog(message: String) {
        val line = "${timeFormat.format(Date())}  $message"
        _diagnostics.update { state ->
            val next = (state.recentLogs + line).takeLast(MAX_LOG_LINES)
            state.copy(recentLogs = next)
        }
    }

    fun clearLogs() {
        _diagnostics.update { it.copy(recentLogs = emptyList()) }
    }

    fun onScopeRestartRequested(targetPackages: Collection<String>, label: String) {
        val stamp = timeFormat.format(Date())
        val pendingText = "$stamp · 正在重启，等待重连…"
        _diagnostics.update { state ->
            var next = state
            if (HyperPosterContract.PROCESS_SYSTEMUI in targetPackages) {
                systemUiHookActive = false
                next = next.copy(
                    systemUiHookStatus = pendingText,
                    foregroundAttached = false,
                    foregroundWidth = 0,
                    foregroundHeight = 0,
                )
            }
            if (HyperPosterContract.PROCESS_MIWALLPAPER in targetPackages) {
                next = next.copy(miWallpaperHookStatus = pendingText)
            }
            if (HyperPosterContract.PROCESS_MIUI_AOD in targetPackages) {
                next = next.copy(aodEditorHookStatus = pendingText)
            }
            next
        }
        appendLog("ScopeRestart: $label")
    }

    fun buildStatusJson(): String {
        val d = _diagnostics.value
        val snap = synchronized(lock) { liveRenderer?.latestSnapshot }
        return buildString {
            append('{')
            append("\"wallpaperActive\":").append(d.wallpaperEngineActive).append(',')
            append("\"foregroundAttached\":").append(d.foregroundAttached).append(',')
            append("\"foregroundSize\":\"").append(d.foregroundWidth).append('x').append(d.foregroundHeight).append("\",")
            append("\"state\":\"").append(d.currentState.name).append("\",")
            append("\"ratio\":").append(d.lastRatio).append(',')
            if (snap != null) {
                append("\"stage\":").append("%.3f".format(Locale.US, snap.stageValue)).append(',')
                append("\"fgAlpha\":").append("%.3f".format(Locale.US, snap.fgOverlayAlpha)).append(',')
                append("\"fgSettled\":").append(snap.fgSplitSettled).append(',')
            }
            append("\"gyroEnabled\":").append(d.gyroEnabled).append(',')
            append("\"homeZoomEnabled\":").append(d.homeWallpaperZoomEnabled).append(',')
            append("\"systemFullAod\":").append(d.systemFullAodEnabled).append(',')
            append("\"musicCoverOverride\":").append(synchronized(lock) { pendingMusicCoverActive }).append(',')
            append("\"systemUi\":\"").append(escapeJson(d.systemUiHookStatus)).append("\",")
            append("\"miWallpaper\":\"").append(escapeJson(d.miWallpaperHookStatus)).append("\",")
            append("\"miuiAod\":\"").append(escapeJson(d.aodEditorHookStatus)).append('"')
            append('}')
        }
    }

    private fun escapeJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"")
}
