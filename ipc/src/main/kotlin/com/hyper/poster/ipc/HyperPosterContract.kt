package com.hyper.poster.ipc

object HyperPosterContract {
    const val PACKAGE_NAME = "com.hyper.poster"
    const val WALLPAPER_SERVICE_CLASS = "com.hyper.poster.wallpaper.HyperPosterWallpaperService"
    const val BRIDGE_SERVICE_CLASS = "com.hyper.poster.ipc.HyperPosterBridgeService"
    const val BRIDGE_ACTION = "com.hyper.poster.action.BIND_BRIDGE"
    const val ACTION_APPLY_SUPER_WALLPAPER = "com.hyper.poster.action.APPLY_SUPER_WALLPAPER"

    const val SUPER_WALLPAPER_ID = "hyperposter"
    const val SUPER_WALLPAPER_TITLE = "HyperPoster"
    const val SUPER_WALLPAPER_SUMMARY = "iOS 多状态交互壁纸引擎 (Stage 1)"

    const val PROCESS_SYSTEMUI = "com.android.systemui"
    const val PROCESS_MIWALLPAPER = "com.miui.miwallpaper"
    const val PROCESS_MIUI_AOD = "com.miui.aod"

    const val TAG_FOREGROUND_VIEW = "hyperposter_fg_surface"
}
