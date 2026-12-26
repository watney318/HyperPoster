package com.hyper.poster.ipc;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

/**
 * High-frequency oneway bridge from SystemUI / com.miui.miwallpaper hooks
 * into the standalone HyperPoster rendering process.
 */
interface IHyperPosterBridge {
    /** Continuous lockscreen unlock drag ratio [0.0 = locked, 1.0 = unlocked]. */
    oneway void onKeyguardRatioChanged(float ratio, long durationMs);

    /** Keyguard visibility / transition callback from MiuiKeyguardWallPaperManager / WallpaperServiceController. */
    oneway void onKeyguardStateChanged(boolean showing, boolean animated, int mode, boolean fromFullAod);

    /** Screen on/off signal with optional wakeup reason (e.g. "fp", "android.policy:FINGERPRINT"). */
    oneway void onScreenStateChanged(boolean screenOn, String wakeupReason);

    /** Fullscreen AOD state notification. */
    oneway void onFullAodChanged(boolean fullAod);

    /** Hands over the transparent TextureView Surface mounted in SystemUI's keyguard_foreground_layer. */
    oneway void setForegroundSurface(in Surface surface, int width, int height);

    /** Detaches the foreground depth Surface when keyguard tears down or HyperPoster is inactive. */
    oneway void clearForegroundSurface();

    /** Periodic or one-shot diagnostic heartbeat from hooked processes. */
    oneway void reportHookHeartbeat(String processName, String detail);

    /** Synchronous diagnostic query for the app UI / adb verification. */
    String getEngineStatusJson();

    /** HyperOS system Full-Screen AOD toggle/active state (appended at end to preserve AIDL transaction IDs). */
    oneway void onSystemFullAodModeChanged(boolean enabled);

    /**
     * External music cover override from HyperMusicCover (appended at end to preserve AIDL
     * transaction IDs). When active, WallpaperService renders the provided composed cover bitmap
     * in LOCKED/SLEEP states so compositor backdrop (clock blend/glass, notifications) and Full-AOD
     * sample the music cover natively.
     */
    oneway void setMusicCoverOverride(boolean active, in ParcelFileDescriptor imageFd);

    /**
     * Hands over a TextureView Surface mounted inside HyperMusicCover's unlocked LockShade
     * backdrop window so HyperPoster renders the live super wallpaper directly into the shade
     * (appended at end to preserve AIDL transaction IDs).
     */
    oneway void setLockShadeSurface(in Surface surface, int width, int height);

    /**
     * Drives 120Hz finger- and spring-coupled LockShade pull-down / swipe-up animation on the
     * shade surface (appended at end to preserve AIDL transaction IDs).
     *
     * @param active      true while unlocked LockShade is visible (pulling, settling, open, dismissing)
     * @param progress    normalized shade reveal progress [0.0 = closed/desktop, 1.0 = open/locked]
     * @param settledOpen when active is true: true once settled in OPEN state; when active is false:
     *                    true to keep the LOCKED pose (exiting directly into keyguard / screen-off)
     *                    instead of snapping back to UNLOCK
     */
    oneway void onLockShadeProgress(boolean active, float progress, boolean settledOpen);

    /**
     * Reports coarse visibility state of the LockShade TextureView surface so DualSurfaceRenderer
     * avoids redundant dual-surface rendering and skips invisible offscreen frames (appended at
     * end to preserve AIDL transaction IDs).
     *
     * @param visibilityMode 0 = hidden (alpha == 0, primed), 1 = blending (0 < alpha < 1 or priming),
     *                       2 = opaque (alpha >= 1, completely occluding desktop wallpaper)
     */
    oneway void onLockShadeSurfaceVisibility(int visibilityMode);
}
