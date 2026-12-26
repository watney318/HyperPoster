package com.hyper.poster.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.hyper.poster.ipc.HyperPosterContract
import com.hyper.poster.ipc.IHyperPosterBridge

/**
 * Process-local resilient Binder client connecting hooked processes (SystemUI / miwallpaper)
 * to HyperPoster's standalone [com.hyper.poster.ipc.HyperPosterBridgeService].
 *
 * All data calls are oneway AIDL so SystemUI / miwallpaper never block on HyperPoster.
 */
object BridgeClient {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var processName: String = "unknown"

    @Volatile
    private var bridge: IHyperPosterBridge? = null

    @Volatile
    private var bindingInProgress: Boolean = false

    @Volatile
    private var lastBindAttemptMs: Long = 0L

    @Volatile
    private var lastHeartbeatDetail: String? = null

    @Volatile
    private var cachedSystemFullAodMode: Boolean? = null

    @Volatile
    private var cachedSurface: Surface? = null

    @Volatile
    private var cachedSurfaceW: Int = 0

    @Volatile
    private var cachedSurfaceH: Int = 0

    @Volatile
    private var onReconnectedCallback: (() -> Unit)? = null

    @Volatile
    private var onDisconnectedCallback: (() -> Unit)? = null

    @Volatile
    private var needsRecreateOnConnect: Boolean = false

    @Volatile
    private var retired: Boolean = false

    private val reconnectRunnable = Runnable { ensureBound() }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bindingInProgress = false
            if (retired) {
                appContext?.let { runCatching { it.unbindService(this) } }
                return
            }
            val iface = IHyperPosterBridge.Stub.asInterface(service)
            bridge = iface
            XpBridge.log("Bridge connected from $processName")
            flushCachedState(iface)
            if (needsRecreateOnConnect) {
                needsRecreateOnConnect = false
                mainHandler.post { if (!retired) onReconnectedCallback?.invoke() }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindingInProgress = false
            bridge = null
            cachedSurface = null
            cachedSurfaceW = 0
            cachedSurfaceH = 0
            if (retired) return
            needsRecreateOnConnect = true
            XpBridge.log("Bridge disconnected in $processName")
            mainHandler.post { if (!retired) onDisconnectedCallback?.invoke() }
        }

        override fun onBindingDied(name: ComponentName?) {
            bindingInProgress = false
            bridge = null
            cachedSurface = null
            cachedSurfaceW = 0
            cachedSurfaceH = 0
            if (retired) return
            needsRecreateOnConnect = true
            mainHandler.post { if (!retired) onDisconnectedCallback?.invoke() }
            scheduleReconnect()
        }
    }

    fun setConnectionCallbacks(onReconnected: (() -> Unit)?, onDisconnected: (() -> Unit)?) {
        onReconnectedCallback = onReconnected
        onDisconnectedCallback = onDisconnected
    }

    fun init(context: Context, procName: String, heartbeatDetail: String) {
        retired = false
        appContext = context.applicationContext ?: context
        processName = procName
        lastHeartbeatDetail = heartbeatDetail
        ensureBound()
    }

    fun updateHeartbeat(detail: String) {
        lastHeartbeatDetail = detail
        val b = bridge
        if (b != null) {
            runCatching { b.reportHookHeartbeat(processName, detail) }
        } else {
            ensureBound()
        }
    }

    fun onKeyguardRatio(ratio: Float, durationMs: Long) {
        val b = bridge ?: run {
            ensureBound()
            return
        }
        runCatching { b.onKeyguardRatioChanged(ratio, durationMs) }
    }

    fun onKeyguardState(showing: Boolean, animated: Boolean, mode: Int, fromFullAod: Boolean) {
        val b = bridge ?: run {
            ensureBound()
            return
        }
        runCatching { b.onKeyguardStateChanged(showing, animated, mode, fromFullAod) }
    }

    fun onScreenState(screenOn: Boolean, wakeupReason: String? = null) {
        val b = bridge ?: run {
            ensureBound()
            return
        }
        runCatching { b.onScreenStateChanged(screenOn, wakeupReason) }
    }

    fun onSystemFullAodMode(enabled: Boolean) {
        cachedSystemFullAodMode = enabled
        val b = bridge ?: run {
            ensureBound()
            return
        }
        runCatching { b.onSystemFullAodModeChanged(enabled) }
    }

    fun setForegroundSurface(surface: Surface?, width: Int, height: Int) {
        cachedSurface = surface
        cachedSurfaceW = width
        cachedSurfaceH = height
        val b = bridge ?: run {
            ensureBound()
            return
        }
        runCatching {
            if (surface != null && surface.isValid && width > 0 && height > 0) {
                b.setForegroundSurface(surface, width, height)
            } else {
                b.clearForegroundSurface()
            }
        }.onFailure {
            XpBridge.warn("setForegroundSurface IPC failed", it)
        }
    }

    fun clearForegroundSurface() {
        cachedSurface = null
        cachedSurfaceW = 0
        cachedSurfaceH = 0
        val b = bridge ?: return
        runCatching { b.clearForegroundSurface() }
    }

    fun unbind() {
        retired = true
        mainHandler.removeCallbacks(reconnectRunnable)
        onReconnectedCallback = null
        onDisconnectedCallback = null
        val ctx = appContext
        if (ctx != null && (bridge != null || bindingInProgress)) {
            runCatching { ctx.unbindService(connection) }
        }
        bridge = null
        bindingInProgress = false
    }

    fun currentApplication(): Context? =
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getDeclaredMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()

    private fun ensureBound() {
        if (retired || bridge != null || bindingInProgress) return
        val ctx = appContext ?: currentApplication()?.also { appContext = it } ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastBindAttemptMs < 1500L) return
        lastBindAttemptMs = now
        bindingInProgress = true

        val intent = Intent(HyperPosterContract.BRIDGE_ACTION).apply {
            setClassName(HyperPosterContract.PACKAGE_NAME, HyperPosterContract.BRIDGE_SERVICE_CLASS)
        }
        val ok = runCatching {
            ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure {
            XpBridge.warn("bindService failed in $processName", it)
        }.getOrDefault(false)
        if (!ok) {
            bindingInProgress = false
        }
    }

    private fun flushCachedState(iface: IHyperPosterBridge) {
        lastHeartbeatDetail?.let { detail ->
            runCatching { iface.reportHookHeartbeat(processName, detail) }
        }
        cachedSystemFullAodMode?.let { enabled ->
            runCatching { iface.onSystemFullAodModeChanged(enabled) }
        }
        val surf = cachedSurface
        if (surf != null && surf.isValid && cachedSurfaceW > 0 && cachedSurfaceH > 0) {
            runCatching { iface.setForegroundSurface(surf, cachedSurfaceW, cachedSurfaceH) }
        }
    }

    private fun scheduleReconnect() {
        if (retired) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, 2000L)
    }
}
