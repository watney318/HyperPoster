package com.hyper.poster.wallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.ipc.HyperPosterContract

object SuperWallpaperApplier {

    val wallpaperComponent: ComponentName = ComponentName(
        HyperPosterContract.PACKAGE_NAME,
        HyperPosterContract.WALLPAPER_SERVICE_CLASS,
    )

    fun isCurrentlyActive(context: Context): Boolean {
        val wm = runCatching { WallpaperManager.getInstance(context) }.getOrNull() ?: return false
        val lockInfo = runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK) }.getOrNull()
        if (lockInfo?.packageName == HyperPosterContract.PACKAGE_NAME) return true
        val sysInfo = runCatching { wm.wallpaperInfo }.getOrNull()
        return sysInfo?.packageName == HyperPosterContract.PACKAGE_NAME
    }

    fun currentWallpaperSummary(context: Context): String {
        val wm = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
            ?: return "未知"
        val info = runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK) }.getOrNull()
            ?: runCatching { wm.wallpaperInfo }.getOrNull()
            ?: return "静态壁纸 / 系统默认"
        return "${info.packageName}/${info.serviceName.substringAfterLast('.')}"
    }

    /**
     * Triggers `MiuiWallpaperManager.setSuperWallpaper(HyperPosterWallpaperService, ...)` inside
     * `com.miui.miwallpaper` via our LSPosed hook, applying HyperPoster as a genuine HyperOS
     * super_wallpaper (unlocking fullscreen AOD + lock + home in one tap).
     */
    fun applyAsSuperWallpaperDirect(context: Context) {
        val intent = Intent(HyperPosterContract.ACTION_APPLY_SUPER_WALLPAPER).apply {
            setPackage(HyperPosterContract.PROCESS_MIWALLPAPER)
        }
        context.sendBroadcast(intent)
        HyperPosterEngineHub.appendLog("Sent ACTION_APPLY_SUPER_WALLPAPER -> com.miui.miwallpaper")
    }

    /** Opens HyperOS Theme Manager's exact Super Wallpaper list page. */
    fun openHyperOsSuperWallpaperSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("theme://zhuti.xiaomi.com/superwallpaperlist")),
            Intent().setClassName(
                "com.android.thememanager",
                "com.android.thememanager.activity.SuperWallpaperListActivity",
            ),
            Intent().setClassName(
                "com.android.thememanager",
                "com.android.thememanager.activity.SuperWallpaperListPickerActivity",
            ),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) {
                HyperPosterEngineHub.appendLog(
                    "Opened SuperWallpaper list: ${intent.dataString ?: intent.component?.className}",
                )
                return true
            }
        }
        HyperPosterEngineHub.appendLog("No SuperWallpaper list activity resolved")
        return false
    }

    /** Fallback: opens Android's live wallpaper chooser list (not blocked by LiveWallpaperChange). */
    fun openLiveWallpaperChooser(context: Context): Boolean {
        return runCatching {
            val intent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            HyperPosterEngineHub.appendLog("Opened ACTION_LIVE_WALLPAPER_CHOOSER")
            true
        }.getOrElse { err ->
            HyperPosterEngineHub.appendLog("openLiveWallpaperChooser failed: ${err.message}")
            false
        }
    }
}
