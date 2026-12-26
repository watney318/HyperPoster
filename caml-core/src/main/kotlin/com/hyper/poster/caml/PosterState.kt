package com.hyper.poster.caml

enum class PosterState {
    SLEEP,
    LOCKED,
    UNLOCK,
}

enum class PosterAppearance {
    LIGHT,
    DARK,
}

data class PosterRenderSnapshot(
    val state: PosterState = PosterState.LOCKED,
    val appearance: PosterAppearance = PosterAppearance.DARK,
    /** Continuous stage scalar: -1.0 = SLEEP (AOD), 0.0 = LOCKED, +1.0 = UNLOCK (Home). */
    val stageValue: Float = 0f,
    /** Raw swipe ratio forwarded from SystemUI [0.0..1.0]. */
    val rawUnlockRatio: Float = 0f,
    /** Whether finger/gesture drag is currently driving the ratio directly. */
    val interactiveDrag: Boolean = false,
    /** AOD burn-in shift pixels from ACTION_AOD_OFFSET. */
    val aodOffsetX: Int = 0,
    val aodOffsetY: Int = 0,
    /** Diagnostic metadata for Stage 1 verification. */
    val foregroundAttached: Boolean = false,
    val showForegroundOverlay: Boolean = true,
    val showTelemetryHud: Boolean = true,
    /**
     * Foreground depth-layer split alpha [0..1] managed by the renderer:
     *  - 0.0: merged single-surface mode on WallpaperService (SLEEP, SLEEP<->LOCKED motion, UNLOCK)
     *  - 0..1: smooth stationary handoff onto SystemUI's keyguard_foreground_layer
     *  - 1.0: full split clock-sandwich mode on settled LOCKED screen
     */
    val fgOverlayAlpha: Float = 0f,
    /** True only after fgOverlayAlpha has reached 1.0 and latched onto the foreground TextureView. */
    val fgSplitSettled: Boolean = false,
    /**
     * When true (live wallpaper), keep drawing Floating.ca onto the WallpaperService background
     * surface even after [fgSplitSettled] becomes true. HyperOS lockscreen notification blur
     * (`BLUR_MODE_WINDOW`) only samples SurfaceFlinger layers behind the NotificationShade window,
     * so omitting Floating.ca from WallpaperService causes notifications to blur only the background.
     */
    val keepForegroundOnBackground: Boolean = true,
    val measuredFps: Float = 0f,
    val lastSignalSource: String = "init",
)
