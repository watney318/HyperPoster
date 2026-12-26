package com.hyper.poster.ipc

import android.app.KeyguardManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.util.Log
import android.view.Surface
import com.hyper.poster.HyperPosterEngineHub

/**
 * Exported AIDL bridge receiving real-time keyguard progress, state transitions, and the
 * foreground depth Surface from HyperPoster's LSPosed hooks inside SystemUI and miwallpaper.
 */
class HyperPosterBridgeService : Service() {

    private val allowedPackages = setOf(
        HyperPosterContract.PACKAGE_NAME,
        HyperPosterContract.PROCESS_SYSTEMUI,
        HyperPosterContract.PROCESS_MIWALLPAPER,
        "com.miui.aod",
        "android",
    )

    private val binder = object : IHyperPosterBridge.Stub() {
        override fun onKeyguardRatioChanged(ratio: Float, durationMs: Long) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.onKeyguardRatio(ratio, durationMs, source = "$caller:ratio")
        }

        override fun onKeyguardStateChanged(
            showing: Boolean,
            animated: Boolean,
            mode: Int,
            fromFullAod: Boolean,
        ) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.onKeyguardState(
                showing = showing,
                animated = animated,
                mode = mode,
                fromFullAod = fromFullAod,
                source = "$caller:state",
            )
        }

        override fun onScreenStateChanged(screenOn: Boolean, wakeupReason: String?) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.onScreenState(screenOn, wakeupReason, source = "$caller:screen")
        }

        override fun onFullAodChanged(fullAod: Boolean) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.onFullAod(fullAod, source = "$caller:aod")
        }

        override fun onSystemFullAodModeChanged(enabled: Boolean) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.onSystemFullAodModeChanged(enabled, source = "$caller:full_aod_mode")
        }

        override fun setMusicCoverOverride(active: Boolean, imageFd: ParcelFileDescriptor?) {
            val caller = verifyCaller()
            if (caller == null) {
                runCatching { imageFd?.close() }
                return
            }
            HyperPosterEngineHub.setMusicCoverOverride(active, imageFd, source = "$caller:music_cover")
        }

        override fun setLockShadeSurface(surface: Surface?, width: Int, height: Int) {
            verifyCaller() ?: run {
                surface?.release()
                return
            }
            HyperPosterEngineHub.setLockShadeSurface(surface, width, height)
        }

        override fun onLockShadeProgress(active: Boolean, progress: Float, settledOpen: Boolean) {
            val caller = verifyCaller() ?: return
            val flag = if (!active) {
                settledOpen || isDeviceSleepingOrKeyguardLocked()
            } else {
                settledOpen
            }
            HyperPosterEngineHub.onLockShadeProgress(
                active = active,
                progress = progress,
                settledOpen = flag,
                source = "$caller:lockshade",
            )
        }

        override fun onLockShadeSurfaceVisibility(visibilityMode: Int) {
            verifyCaller() ?: return
            HyperPosterEngineHub.onLockShadeSurfaceVisibility(visibilityMode)
        }

        override fun setForegroundSurface(surface: Surface?, width: Int, height: Int) {
            verifyCaller() ?: run {
                surface?.release()
                return
            }
            HyperPosterEngineHub.setForegroundSurface(surface, width, height)
        }

        override fun clearForegroundSurface() {
            verifyCaller() ?: return
            HyperPosterEngineHub.setForegroundSurface(null, 0, 0)
        }

        override fun reportHookHeartbeat(processName: String?, detail: String?) {
            val caller = verifyCaller() ?: return
            HyperPosterEngineHub.recordHeartbeat(
                processName = processName ?: caller,
                detail = detail ?: "ready",
            )
        }

        override fun getEngineStatusJson(): String {
            verifyCaller() ?: return "{\"error\":\"unauthorized\"}"
            return HyperPosterEngineHub.buildStatusJson()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun isDeviceSleepingOrKeyguardLocked(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) return true
        val km = getSystemService(KeyguardManager::class.java)
        return km?.isKeyguardLocked == true
    }

    private fun verifyCaller(): String? {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID || uid == Process.ROOT_UID || uid == Process.SHELL_UID) {
            return packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid:$uid"
        }
        val pkgs = packageManager.getPackagesForUid(uid) ?: emptyArray()
        val matched = pkgs.firstOrNull { it in allowedPackages }
        if (matched == null) {
            Log.w(TAG, "Rejected unauthorized bridge caller uid=$uid pkgs=${pkgs.joinToString()}")
        }
        return matched
    }

    companion object {
        private const val TAG = "HyperPoster-Bridge"
    }
}
