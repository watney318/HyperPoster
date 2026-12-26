package com.hyper.poster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import com.hyper.poster.caml.SpringScalar
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified single-VSync dual-surface hardware renderer.
 *
 * Drives both:
 *  1) [backgroundHolder] — the WallpaperService primary surface (behind lockscreen clock), and
 *  2) [foregroundSurface] — the transparent Surface handed over from SystemUI's
 *     keyguard_foreground_layer (in front of lockscreen clock)
 * from a single Choreographer frame callback on a dedicated render thread, guaranteeing zero-tear
 * frame synchronization and zero idle GPU draw calls once springs settle.
 */
class DualSurfaceRenderer(
    initialScene: PosterScene = PrototypeTestScene(),
    private val tag: String = "HyperPoster-Render",
    private val onDiagnosticError: ((String) -> Unit)? = null,
    private val onEffectiveStateChanged: ((PosterState) -> Unit)? = null,
) {
    private var scene: PosterScene = initialScene
    private val renderThread = HandlerThread("HyperPoster-Render", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val renderHandler = Handler(renderThread.looper)
    private val preloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperPoster-Preload").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val destroyed = AtomicBoolean(false)

    @Volatile
    private var choreographer: Choreographer? = null

    private var backgroundHolder: SurfaceHolder? = null
    private var bgWidth: Int = 0
    private var bgHeight: Int = 0
    private var viewportWidth: Int = 0
    private var viewportHeight: Int = 0
    private var xOffset: Float = 0f

    private var foregroundSurface: Surface? = null
    private var fgWidth: Int = 0
    private var fgHeight: Int = 0

    // Dedicated unlocked LockShade surface handed over from HyperMusicCover's MCLockShadeBackdrop.
    // While active, DualSurfaceRenderer schedules at most ONE surface per VSync based on
    // shadeVisibilityMode (0 = hidden/primed -> desktop backgroundHolder only if visible;
    // 1 = blending/priming or 2 = opaque -> shadeSurface only), eliminating 2x GPU load.
    private var shadeSurface: Surface? = null
    private var shadeWidth: Int = 0
    private var shadeHeight: Int = 0
    private var shadeActive: Boolean = false
    private var shadeSettledOpen: Boolean = false
    private var shadeProgress: Float = 0f
    private var shadeVisibilityMode: Int = SHADE_VIS_UNKNOWN
    private var shadePrimed: Boolean = false
    private var shadeHighRefreshVoted: Boolean = false

    // Coalesces high-frequency 120Hz LockShade progress IPCs so slow frames never accumulate
    // redundant onScrubUnlockRatio() backlog on renderHandler.
    private val shadeSignalLock = Any()
    private var hasPendingShadeProgress: Boolean = false
    private var pendingShadeActive: Boolean = false
    private var pendingShadeProgress: Float = 0f
    private var pendingShadeSettledOpen: Boolean = false
    private var pendingShadeSource: String = "lockshade"
    private val drainShadeProgressRunnable = Runnable { drainPendingShadeProgress() }

    private var visible: Boolean = false
    private var frameScheduled: Boolean = false
    private var lastFrameNanos: Long = 0L
    private var smoothedFps: Float = 0f
    private var highRefreshVoteActive: Boolean = false
    private var fgHighRefreshVoted: Boolean = false
    private var fgClearFramesRemaining: Int = 2
    private var transitionKeepAliveUntilNanos: Long = 0L

    // Single-surface vs dual-surface foreground depth handoff state:
    //  - Kept at 0 during SLEEP, SLEEP<->LOCKED motion, UNLOCK->LOCKED motion, active unlock swipe
    //    drag, and UNLOCK so WallpaperService draws Background + Floating unified on one surface
    //    (zero 2-window ghosting).
    //  - Smoothly ramps 0 -> 1 over ~120ms once LOCKED motion AND SystemUI's Full-AOD parent scale
    //    window settle to restore clock occlusion; WallpaperService keeps drawing Floating.ca
    //    underneath so HyperOS cross-window notification blur (`BLUR_MODE_WINDOW`) includes depth.
    private var fgOverlayAlpha: Float = 0f
    private var fgLatchFrames: Int = 0
    private var wakeFromSleepPendingFgSplit: Boolean = false
    private var fgSplitEarliestNanos: Long = 0L

    // Deferred wake start & brief LOCKED coalescing:
    //  1) When transitioning SLEEP -> LOCKED (whether hidden or visible in Full-Screen AOD),
    //     hold the SLEEP pose for a brief coalescing window (~110ms) so a closely-following
    //     fingerprint UNLOCK signal upgrades directly to SLEEP -> UNLOCK with zero LOCKED flash.
    //  2) When transitioning UNLOCK -> LOCKED, hold the UNLOCK pose briefly (~80ms) so a
    //     power-button screen-off SLEEP signal arriving right after SystemUI's keyguard pre-arm
    //     collapses cleanly into a single UNLOCK -> SLEEP animation with zero LOCKED detour.
    private var pendingVisibleWakeStart: Boolean = false
    private var pendingVisibleWakeMinLaunchNanos: Long = 0L
    private var pendingVisibleWakeDeadlineNanos: Long = 0L
    private var pendingWakeTargetState: PosterState? = null
    private var pendingWakeSource: String = ""

    private var pendingUnlockToLocked: Boolean = false
    private var pendingUnlockLockLaunchNanos: Long = 0L
    private var pendingUnlockLockSource: String = ""

    // Telemetry for SLEEP -> LOCKED wake smoothness verification
    private var wakeBenchActive: Boolean = false
    private var wakeBenchStartNanos: Long = 0L
    private var wakeBenchFrames: Int = 0
    private var wakeBenchMaxDtMs: Float = 0f

    // Scene state owned exclusively on the render thread.
    private val stageSpring = SpringScalar(initialValue = 0f, mass = 1f, stiffness = 240f, damping = 26f)
    private var currentState: PosterState = PosterState.LOCKED
    private var currentAppearance: PosterAppearance = PosterAppearance.DARK
    private var rawUnlockRatio: Float = 0f
    private var interactiveDrag: Boolean = false
    private var bouncerHoldUnlock: Boolean = false
    private var lastDragRatio: Float = 0f
    private var lastDragNanos: Long = 0L
    private var estimatedDragVelocity: Float = 0f
    private var unlockLatchUntilNanos: Long = 0L
    private var sleepLatchUntilNanos: Long = 0L
    private var aodOffsetX: Int = 0
    private var aodOffsetY: Int = 0
    private var showForegroundOverlay: Boolean = true
    private var showTelemetryHud: Boolean = true
    private var gyroEnabled: Boolean = true
    private var aodDimAmount: Float = 0f
    private var lastSignalSource: String = "init"

    // External music cover override (from HyperMusicCover via IHyperPosterBridge):
    // when active in LOCKED/SLEEP, WallpaperService draws the composed music cover directly on
    // backgroundHolder with smooth enter/exit/track-swap crossfade so HyperOS compositor backdrop
    // (clock blend/glass, notifications) and Full-Screen AOD transition natively with zero borders.
    private var musicCoverOverrideActive: Boolean = false
    private var musicCoverBitmap: Bitmap? = null
    private var musicCoverFromBitmap: Bitmap? = null
    private var musicCoverAlpha: Float = 0f
    private var musicCoverTargetAlpha: Float = 0f
    private var musicCoverFadeStartAlpha: Float = 0f
    private var musicCoverFadeStartNanos: Long = 0L
    private var musicCoverFadeDurationNanos: Long = MUSIC_COVER_FADE_NANOS
    private var musicCoverTrackSwapProgress: Float = 1f
    private var musicCoverTrackSwapStartNanos: Long = 0L
    private val musicCoverPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val musicCoverAodScrimPaint = Paint().apply { style = Paint.Style.FILL }
    private val musicCoverSrcRect = Rect()
    private val musicCoverDstRect = RectF()

    @Volatile
    var latestSnapshot: PosterRenderSnapshot = PosterRenderSnapshot()
        private set

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameScheduled = false
        onDoFrame(frameTimeNanos)
    }

    init {
        renderHandler.post {
            choreographer = Choreographer.getInstance()
        }
        preloadExecutor.execute { runCatching { initialScene.preloadAssets() } }
    }

    fun setScene(newScene: PosterScene) {
        preloadExecutor.execute { runCatching { newScene.preloadAssets() } }
        post {
            val prev = scene
            scene = newScene
            prev.dispose()
            fgClearFramesRemaining = 2
            bouncerHoldUnlock = false
            wakeFromSleepPendingFgSplit = false
            fgSplitEarliestNanos = 0L
            fgOverlayAlpha = if (currentState == PosterState.LOCKED && foregroundSurface?.isValid == true) 1f else 0f
            fgLatchFrames = 0
            newScene.setGyroEnabled(gyroEnabled)
            newScene.setAodDimAmount(aodDimAmount)
            newScene.onStateTransition(currentState, currentAppearance, immediate = true)
            requestRender("scene_switch", forceImmediateFrame = true)
        }
    }

    fun attachBackground(
        holder: SurfaceHolder,
        surfaceWidth: Int,
        surfaceHeight: Int,
        displayWidth: Int = surfaceWidth,
        displayHeight: Int = surfaceHeight,
    ) {
        post {
            backgroundHolder = holder
            bgWidth = surfaceWidth
            bgHeight = surfaceHeight
            viewportWidth = displayWidth.coerceAtLeast(1)
            viewportHeight = displayHeight.coerceAtLeast(1)
            requestRender("bg_attach", forceImmediateFrame = true)
        }
    }

    fun onWallpaperOffset(newXOffset: Float) {
        post {
            val clamped = newXOffset.coerceIn(0f, 1f)
            if (kotlin.math.abs(clamped - xOffset) >= 0.001f) {
                xOffset = clamped
                requestRender("offset", forceImmediateFrame = true)
            }
        }
    }

    fun resizeBackground(width: Int, height: Int) {
        post {
            bgWidth = width
            bgHeight = height
            requestRender("bg_resize", forceImmediateFrame = true)
        }
    }

    fun detachBackground() {
        post {
            backgroundHolder = null
            cancelFrame()
        }
    }

    fun setForegroundSurface(surface: Surface?, width: Int, height: Int) {
        post {
            val previous = foregroundSurface
            if (previous != null && previous !== surface) {
                runCatching { previous.release() }
            }
            foregroundSurface = surface
            fgWidth = width
            fgHeight = height
            fgClearFramesRemaining = 2
            fgHighRefreshVoted = false
            if (surface == null) {
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
            } else if (currentState == PosterState.LOCKED && !wakeFromSleepPendingFgSplit && !pendingVisibleWakeStart && !pendingUnlockToLocked) {
                fgOverlayAlpha = 1f
                fgLatchFrames = 0
            }
            requestRender(if (surface != null) "fg_attach" else "fg_detach", forceImmediateFrame = true)
        }
    }

    fun setLockShadeSurface(surface: Surface?, width: Int, height: Int) {
        post {
            val previous = shadeSurface
            if (previous != null && previous !== surface) {
                runCatching { previous.release() }
            }
            shadeSurface = surface
            shadeWidth = width
            shadeHeight = height
            shadePrimed = false
            shadeHighRefreshVoted = false
            if (surface == null) {
                shadeVisibilityMode = SHADE_VIS_UNKNOWN
                if (shadeActive) {
                    exitShadeModeLocked(restoreUnlock = currentState == PosterState.UNLOCK)
                }
            } else if (shadeActive && surface.isValid && width > 0 && height > 0) {
                requestRender("shade_attach", forceImmediateFrame = true)
            }
        }
    }

    fun setLockShadeSurfaceVisibility(visibilityMode: Int) {
        val clamped = visibilityMode.coerceIn(SHADE_VIS_HIDDEN, SHADE_VIS_OPAQUE)
        post {
            if (shadeVisibilityMode == clamped) return@post
            val prev = shadeVisibilityMode
            shadeVisibilityMode = clamped
            if (shadeActive) {
                // Force an immediate frame when transitioning between desktop <-> shade surfaces
                // so the newly exposed surface reflects the exact current pose with zero lag.
                val needsImmediate = when (clamped) {
                    SHADE_VIS_HIDDEN -> visible
                    SHADE_VIS_BLENDING, SHADE_VIS_OPAQUE -> isShadeRenderable()
                    else -> false
                }
                if (needsImmediate || prev == SHADE_VIS_HIDDEN) {
                    requestRender("shade_vis_$clamped", forceImmediateFrame = true)
                }
            }
        }
    }

    fun onLockShadeProgress(
        active: Boolean,
        progress: Float,
        settledOpen: Boolean,
        source: String = "lockshade",
    ) {
        if (destroyed.get()) return
        val shouldPost: Boolean
        synchronized(shadeSignalLock) {
            pendingShadeActive = active
            pendingShadeProgress = progress
            pendingShadeSettledOpen = settledOpen
            pendingShadeSource = source
            shouldPost = !hasPendingShadeProgress
            hasPendingShadeProgress = true
        }
        if (shouldPost) {
            renderHandler.post(drainShadeProgressRunnable)
        }
    }

    private fun drainPendingShadeProgress() {
        val active: Boolean
        val progress: Float
        val settledOpen: Boolean
        val source: String
        synchronized(shadeSignalLock) {
            if (!hasPendingShadeProgress) return
            hasPendingShadeProgress = false
            active = pendingShadeActive
            progress = pendingShadeProgress
            settledOpen = pendingShadeSettledOpen
            source = pendingShadeSource
        }
        applyLockShadeProgressLocked(active, progress, settledOpen, source)
    }

    private fun applyLockShadeProgressLocked(
        active: Boolean,
        progress: Float,
        settledOpen: Boolean,
        source: String,
    ) {
        if (!active) {
            if (shadeActive) {
                // When active == false, settledOpen carries keepLockedPose (exiting directly
                // into real keyguard / screen-off): keep the LOCKED pose so SLEEP animates
                // smoothly from LOCKED -> SLEEP instead of snapping back to UNLOCK first.
                val keepLockedPose = settledOpen
                exitShadeModeLocked(restoreUnlock = !keepLockedPose && currentState == PosterState.UNLOCK)
            }
            return
        }
        // Real keyguard or AOD always owns the renderer when locked/asleep.
        if (!shadeActive && currentState != PosterState.UNLOCK) {
            return
        }
        val clampedP = progress.coerceIn(0f, 1f)
        val ratio = (1f - clampedP).coerceIn(0f, 1f)
        val wasActive = shadeActive
        val wasSettled = shadeSettledOpen
        shadeActive = true
        shadeProgress = clampedP
        shadeSettledOpen = settledOpen
        lastSignalSource = source
        val now = System.nanoTime()
        transitionKeepAliveUntilNanos = maxOf(transitionKeepAliveUntilNanos, now + 450_000_000L)

        if (settledOpen) {
            if (!wasSettled) {
                stageSpring.snapTo(0f)
                scene.onStateTransition(PosterState.LOCKED, currentAppearance, immediate = !wasActive)
            }
        } else {
            stageSpring.snapTo(ratio)
            scene.onScrubUnlockRatio(ratio, currentAppearance, dtSec = 1f / 120f)
        }
        // Skip scheduling a GPU frame when pulling down over a foreground app (visible == false)
        // while the shade TextureView is still completely hidden (alpha == 0) and already primed.
        if (shadeVisibilityMode == SHADE_VIS_HIDDEN && shadePrimed && !visible && !settledOpen) {
            return
        }
        requestRender("shade_progress", forceImmediateFrame = true)
    }

    private fun exitShadeModeLocked(restoreUnlock: Boolean) {
        shadeActive = false
        shadeSettledOpen = false
        shadeProgress = 0f
        shadeVisibilityMode = SHADE_VIS_UNKNOWN
        shadePrimed = false
        setShadeHighRefreshVote(false)
        clearShadeSurfaceNow()
        if (restoreUnlock) {
            stageSpring.snapTo(1f)
            scene.onStateTransition(PosterState.UNLOCK, currentAppearance, immediate = true)
            if (visible) {
                requestRender("shade_exit_restore", forceImmediateFrame = true)
            }
        }
    }

    fun setVisible(isVisible: Boolean) {
        post {
            visible = isVisible
            if (isVisible) {
                if (pendingVisibleWakeStart) {
                    val now = System.nanoTime()
                    if (pendingWakeTargetState == PosterState.UNLOCK || now >= pendingVisibleWakeMinLaunchNanos) {
                        launchDeferredWakeTransition(now, reason = "visible_trigger")
                        return@post
                    }
                }
                if (!frameScheduled) lastFrameNanos = 0L
                requestRender("visible")
            } else if (System.nanoTime() >= transitionKeepAliveUntilNanos) {
                cancelFrame()
                setHighRefreshRateVote(false)
            }
        }
    }

    private fun isWakeOrAmbientSignal(source: String): Boolean =
        source.contains("screen", ignoreCase = true) ||
            source.contains("wake", ignoreCase = true) ||
            source.contains("aod", ignoreCase = true) ||
            source.contains("ambient", ignoreCase = true) ||
            source.contains("bcast", ignoreCase = true)

    fun transitionTo(state: PosterState, source: String, immediate: Boolean = false) {
        post {
            val now = System.nanoTime()
            // While going to sleep, SystemUI arms the lockscreen by firing updateKeyguardWallpaperState(true);
            // ignore that stale LOCKED re-arm while sleep latch is active so AOD doesn't flicker.
            if (state == PosterState.LOCKED && currentState == PosterState.SLEEP &&
                now < sleepLatchUntilNanos && (source.endsWith(":state") || source == "ambient_mode")
            ) {
                return@post
            }

            // While UNLOCKED (or unlocking via direct fingerprint from AOD), ignore stale wake /
            // ambient-exit / screen-on signals that would otherwise yank UNLOCK back to LOCKED.
            if (state == PosterState.LOCKED && currentState == PosterState.UNLOCK && !immediate) {
                if (isWakeOrAmbientSignal(source) || now < unlockLatchUntilNanos) {
                    return@post
                }
            }

            // If an UNLOCK -> LOCKED sleep-coalescing hold is pending:
            //  - SLEEP cancels the pending LOCKED pre-arm and runs a pure UNLOCK -> SLEEP transition;
            //  - UNLOCK cancels the pending LOCKED and stays unlocked;
            //  - duplicate LOCKED signals keep the existing timer untouched.
            if (pendingUnlockToLocked && !immediate) {
                when (state) {
                    PosterState.SLEEP -> {
                        pendingUnlockToLocked = false
                        pendingUnlockLockLaunchNanos = 0L
                        pendingUnlockLockSource = ""
                        // Fall through with currentState still UNLOCK -> clean UNLOCK -> SLEEP!
                    }
                    PosterState.UNLOCK -> {
                        pendingUnlockToLocked = false
                        pendingUnlockLockLaunchNanos = 0L
                        pendingUnlockLockSource = ""
                        return@post
                    }
                    PosterState.LOCKED -> {
                        return@post
                    }
                }
            }

            // If a deferred/coalescing wake from SLEEP is still holding the SLEEP pose:
            //  - a direct fingerprint UNLOCK upgrades straight to SLEEP -> UNLOCK immediately
            //    (do NOT wait for visible==true, which would flash a dark SLEEP frame first);
            //  - SLEEP cancels the wake hold cleanly;
            //  - duplicate LOCKED wake signals keep the existing coalescing timer untouched.
            if (pendingVisibleWakeStart && !immediate) {
                if (state == PosterState.UNLOCK) {
                    pendingWakeTargetState = PosterState.UNLOCK
                    pendingWakeSource = source
                    pendingVisibleWakeMinLaunchNanos = 0L
                    currentState = PosterState.UNLOCK
                    sleepLatchUntilNanos = 0L
                    unlockLatchUntilNanos = now + 1_100_000_000L
                    rawUnlockRatio = 1f
                    fgOverlayAlpha = 0f
                    fgLatchFrames = 0
                    fgClearFramesRemaining = 2
                    wakeFromSleepPendingFgSplit = false
                    fgSplitEarliestNanos = 0L
                    lastSignalSource = source
                    onEffectiveStateChanged?.invoke(PosterState.UNLOCK)
                    launchDeferredWakeTransition(now, reason = "upgrade_unlock")
                    return@post
                }
                if (state == PosterState.LOCKED) {
                    return@post
                }
                pendingVisibleWakeStart = false
                pendingVisibleWakeMinLaunchNanos = 0L
                pendingWakeTargetState = null
            }

            // Avoid restarting springs or scheduling redundant frames on duplicate wake/sleep signals
            // (e.g. ks_wake + sysui_screen_on + sysui_bcast arriving within 130ms of each other),
            // and never let late LOCKED wake signals abort an active swipe-up drag or bouncer hold.
            if (state == currentState && !immediate) {
                return@post
            }

            // Hold UNLOCK -> LOCKED briefly (~80ms) before committing so that Home -> Power Off
            // (where SystemUI pre-arms keyguard right before goingToSleep) collapses into a clean
            // UNLOCK -> SLEEP transition without flashing a LOCKED -> SLEEP overlay.
            if (currentState == PosterState.UNLOCK && state == PosterState.LOCKED && !immediate) {
                pendingUnlockToLocked = true
                pendingUnlockLockLaunchNanos = now + UNLOCK_TO_LOCKED_COALESCE_NANOS
                pendingUnlockLockSource = source
                transitionKeepAliveUntilNanos = now + 1_200_000_000L
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                wakeFromSleepPendingFgSplit = false
                requestRender("coalesce_unlock_lock", forceImmediateFrame = true)
                return@post
            }

            pendingUnlockToLocked = false
            pendingUnlockLockLaunchNanos = 0L
            pendingUnlockLockSource = ""

            if (shadeActive && state != PosterState.UNLOCK) {
                // Real lockscreen/AOD takes priority immediately over unlocked LockShade.
                shadeActive = false
                shadeSettledOpen = false
                shadeProgress = 0f
                shadeVisibilityMode = SHADE_VIS_UNKNOWN
                shadePrimed = false
                setShadeHighRefreshVote(false)
                clearShadeSurfaceNow()
            }

            val prevState = currentState
            currentState = state
            val wasDragging = interactiveDrag
            interactiveDrag = false
            bouncerHoldUnlock = false
            lastSignalSource = source
            onEffectiveStateChanged?.invoke(state)

            // Hold the SLEEP start pose when transitioning SLEEP -> LOCKED (both when hidden and
            // when visible in Full-Screen AOD) for a 110ms coalescing window so fingerprint UNLOCK
            // signals arriving behind ambient_mode(false) / cmd_wake upgrade directly to
            // SLEEP -> UNLOCK without flashing LOCKED. Direct SLEEP -> UNLOCK starts immediately so
            // the first awake frame never flashes a frozen dark SLEEP pose.
            val needsLockedCoalesce = prevState == PosterState.SLEEP && state == PosterState.LOCKED && !immediate
            if (needsLockedCoalesce) {
                pendingVisibleWakeStart = true
                pendingWakeTargetState = state
                pendingWakeSource = source
                pendingVisibleWakeMinLaunchNanos = now + WAKE_LOCKED_COALESCE_NANOS
                pendingVisibleWakeDeadlineNanos = now + 260_000_000L
                transitionKeepAliveUntilNanos = now + 1_800_000_000L
                sleepLatchUntilNanos = 0L
                unlockLatchUntilNanos = 0L
                rawUnlockRatio = 0f
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                fgClearFramesRemaining = 2
                wakeFromSleepPendingFgSplit = true
                fgSplitEarliestNanos = now + WAKE_LOCKED_COALESCE_NANOS + FG_SPLIT_POST_WAKE_HOLD_NANOS
                setHighRefreshRateVote(true)
                requestRender(source, forceImmediateFrame = true)
                return@post
            }

            pendingVisibleWakeStart = false
            pendingVisibleWakeMinLaunchNanos = 0L
            pendingWakeTargetState = null

            if (!immediate) {
                // Keep VSync loop alive through AOD <-> Lockscreen display state handoff even before
                // WallpaperService.onVisibilityChanged(true) arrives from WindowManager.
                transitionKeepAliveUntilNanos = now + 1_500_000_000L
                setHighRefreshRateVote(true)
            }

            if (prevState == PosterState.SLEEP && state == PosterState.LOCKED && !immediate) {
                wakeBenchActive = true
                wakeBenchStartNanos = now
                wakeBenchFrames = 0
                wakeBenchMaxDtMs = 0f
            } else if (state != PosterState.LOCKED) {
                wakeBenchActive = false
            }

            val targetStage = when (state) {
                PosterState.SLEEP -> {
                    sleepLatchUntilNanos = now + 1_200_000_000L
                    unlockLatchUntilNanos = 0L
                    fgOverlayAlpha = 0f
                    fgLatchFrames = 0
                    fgClearFramesRemaining = 2
                    wakeFromSleepPendingFgSplit = false
                    fgSplitEarliestNanos = 0L
                    -1f
                }
                PosterState.LOCKED -> {
                    sleepLatchUntilNanos = 0L
                    unlockLatchUntilNanos = 0L
                    rawUnlockRatio = 0f
                    if (immediate) {
                        fgOverlayAlpha = 1f
                        fgLatchFrames = if (foregroundSurface?.isValid == true) 2 else 0
                        wakeFromSleepPendingFgSplit = false
                        fgSplitEarliestNanos = 0L
                    } else if (prevState == PosterState.SLEEP) {
                        // Keep unified single-surface rendering throughout SLEEP -> LOCKED motion
                        // to eliminate 2-window TextureView lag ghosting, then crossfade depth in.
                        fgOverlayAlpha = 0f
                        fgLatchFrames = 0
                        fgClearFramesRemaining = 2
                        wakeFromSleepPendingFgSplit = true
                        fgSplitEarliestNanos = now + FG_SPLIT_POST_WAKE_HOLD_NANOS
                    } else {
                        // UNLOCK -> LOCKED also keeps single-surface until motion settles so
                        // foreground never pops ahead of the background spring.
                        fgOverlayAlpha = 0f
                        fgLatchFrames = 0
                        fgClearFramesRemaining = 2
                        wakeFromSleepPendingFgSplit = true
                        fgSplitEarliestNanos = now + FG_SPLIT_POST_UNLOCK_HOLD_NANOS
                    }
                    0f
                }
                PosterState.UNLOCK -> {
                    sleepLatchUntilNanos = 0L
                    // Guard against SystemUI resetting keyguard panel fraction back to 1.0 (ratio=0)
                    // or firing late wake/ambient-off events right after unlock has committed.
                    unlockLatchUntilNanos = now + 1_100_000_000L
                    rawUnlockRatio = 1f
                    // Immediately merge Floating into Background on UNLOCK so NotificationShade
                    // dismissal never causes Floating.ca to disappear and pop back in later.
                    fgOverlayAlpha = 0f
                    fgLatchFrames = 0
                    fgClearFramesRemaining = 2
                    wakeFromSleepPendingFgSplit = false
                    fgSplitEarliestNanos = 0L
                    1f
                }
            }

            configureStageSpring(prevState = prevState, targetState = state)
            if (immediate) {
                stageSpring.snapTo(targetStage)
            } else {
                // Inherit live upward finger fling velocity when committing unlock from a drag!
                val carryVel = if (wasDragging && state == PosterState.UNLOCK) {
                    estimatedDragVelocity.coerceIn(0f, 8f)
                } else {
                    null
                }
                stageSpring.setTarget(targetStage, velocityOverride = carryVel)
            }
            scene.onStateTransition(state, currentAppearance, immediate = immediate)
            estimatedDragVelocity = 0f
            requestRender(source, forceImmediateFrame = true)
        }
    }

    private fun configureStageSpring(prevState: PosterState, targetState: PosterState) {
        val slowSleepLock = targetState == PosterState.SLEEP ||
            (prevState == PosterState.SLEEP && targetState == PosterState.LOCKED)
        stageSpring.mass = 1f
        if (slowSleepLock) {
            stageSpring.stiffness = SLEEP_LOCK_STAGE_STIFFNESS
            stageSpring.damping = SLEEP_LOCK_STAGE_DAMPING
        } else {
            stageSpring.stiffness = DEFAULT_STAGE_STIFFNESS
            stageSpring.damping = DEFAULT_STAGE_DAMPING
        }
    }

    private fun launchDeferredWakeTransition(now: Long, reason: String) {
        val target = pendingWakeTargetState ?: currentState
        pendingVisibleWakeStart = false
        pendingVisibleWakeMinLaunchNanos = 0L
        pendingWakeTargetState = null
        lastFrameNanos = 0L
        transitionKeepAliveUntilNanos = now + 1_500_000_000L
        setHighRefreshRateVote(true)

        val targetStage = when (target) {
            PosterState.SLEEP -> -1f
            PosterState.LOCKED -> {
                wakeBenchActive = true
                wakeBenchStartNanos = now
                wakeBenchFrames = 0
                wakeBenchMaxDtMs = 0f
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                fgClearFramesRemaining = 2
                wakeFromSleepPendingFgSplit = true
                fgSplitEarliestNanos = now + FG_SPLIT_POST_WAKE_HOLD_NANOS
                0f
            }
            PosterState.UNLOCK -> {
                wakeBenchActive = false
                unlockLatchUntilNanos = now + 1_100_000_000L
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                fgClearFramesRemaining = 2
                wakeFromSleepPendingFgSplit = false
                fgSplitEarliestNanos = 0L
                1f
            }
        }
        configureStageSpring(prevState = PosterState.SLEEP, targetState = target)
        stageSpring.setTarget(targetStage)
        scene.onStateTransition(target, currentAppearance, immediate = false)
        onDiagnosticError?.invoke("Deferred wake launch -> $target ($reason, src=$pendingWakeSource)")
        requestRender(reason, forceImmediateFrame = true)
    }

    private fun launchDeferredUnlockToLocked(now: Long) {
        val source = pendingUnlockLockSource.ifBlank { "deferred_lock" }
        pendingUnlockToLocked = false
        pendingUnlockLockLaunchNanos = 0L
        pendingUnlockLockSource = ""
        currentState = PosterState.LOCKED
        sleepLatchUntilNanos = 0L
        unlockLatchUntilNanos = 0L
        rawUnlockRatio = 0f
        interactiveDrag = false
        bouncerHoldUnlock = false
        lastSignalSource = source
        onEffectiveStateChanged?.invoke(PosterState.LOCKED)
        transitionKeepAliveUntilNanos = now + 1_500_000_000L
        fgOverlayAlpha = 0f
        fgLatchFrames = 0
        fgClearFramesRemaining = 2
        wakeFromSleepPendingFgSplit = true
        fgSplitEarliestNanos = now + FG_SPLIT_POST_UNLOCK_HOLD_NANOS
        setHighRefreshRateVote(true)
        configureStageSpring(prevState = PosterState.UNLOCK, targetState = PosterState.LOCKED)
        stageSpring.setTarget(0f)
        scene.onStateTransition(PosterState.LOCKED, currentAppearance, immediate = false)
        requestRender(source, forceImmediateFrame = true)
    }

    /**
     * Driven continuously by SystemUI's ShadeExpansionStateManager / NotificationPanelViewController.
     * Tracks finger 1:1 while actively dragging (preserving instantaneous velocity for release),
     * and hands off smoothly to [stageSpring] once released.
     */
    fun onUnlockRatio(ratio: Float, durationMs: Long, source: String = "sysui_ratio") {
        post {
            val now = System.nanoTime()
            // Strictly block unlock-ratio scrubbing while unlock is latched or outside LOCKED state
            // (SLEEP or UNLOCK).
            if (now < unlockLatchUntilNanos || currentState != PosterState.LOCKED) {
                return@post
            }
            val clamped = ratio.coerceIn(0f, 1f)
            // While a wake-coalescing hold from SLEEP is active:
            //  - ignore idle ratio<=0.02 noise so a closely-following fingerprint UNLOCK still
            //    upgrades cleanly from SLEEP -> UNLOCK without flashing LOCKED;
            //  - immediately break out on a real upward swipe (or bouncer entry) so early drag
            //    tracking never gets dropped.
            if (pendingVisibleWakeStart) {
                if (clamped <= 0.02f) {
                    return@post
                }
                pendingVisibleWakeStart = false
                pendingVisibleWakeMinLaunchNanos = 0L
                pendingWakeTargetState = null
                wakeBenchActive = false
                lastFrameNanos = 0L
                // Leave SLEEP state in the scene so emitters/animations/parallax unfreeze cleanly
                // before scrubbing LOCKED -> UNLOCK (for bouncer durationMs > 16L, the branch below
                // immediately dispatches the UNLOCK transition).
                if (durationMs <= 16L) {
                    scene.onStateTransition(PosterState.LOCKED, currentAppearance, immediate = false)
                }
            }
            // Ignore idle ratio=0 noise while SLEEP -> LOCKED is still gliding toward 0.0.
            if (stageSpring.value < -0.05f && !interactiveDrag && clamped < 0.01f) {
                return@post
            }

            rawUnlockRatio = clamped
            lastSignalSource = source
            transitionKeepAliveUntilNanos = now + 900_000_000L
            setHighRefreshRateVote(true)

            // During active lockscreen swipe-up drag / rebound, temporarily hide the SystemUI
            // foreground TextureView so WallpaperService renders Background + Floating on a single
            // surface without 2-window latency ghosting; smoothly restore once settled back at LOCKED.
            if (clamped > 0.02f) {
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                fgClearFramesRemaining = 2
                wakeFromSleepPendingFgSplit = true
                fgSplitEarliestNanos = now + FG_SPLIT_POST_UNLOCK_HOLD_NANOS
            }

            if (durationMs <= 16L) {
                bouncerHoldUnlock = false
                if (interactiveDrag && lastDragNanos > 0L) {
                    val dt = ((now - lastDragNanos) / 1_000_000_000.0).toFloat()
                    if (dt in 0.002f..0.1f) {
                        val instVel = (clamped - lastDragRatio) / dt
                        estimatedDragVelocity = estimatedDragVelocity * 0.6f + instVel * 0.4f
                    }
                } else {
                    estimatedDragVelocity = 0f
                }
                lastDragRatio = clamped
                lastDragNanos = now
                interactiveDrag = true
                stageSpring.snapTo(clamped, estimatedDragVelocity)
                scene.onScrubUnlockRatio(clamped, currentAppearance, dtSec = 1f / 120f)
            } else {
                val carryVel = if (interactiveDrag) estimatedDragVelocity.coerceIn(-8f, 8f) else null
                interactiveDrag = false
                lastDragNanos = 0L
                val targetUnlock = clamped >= 0.5f
                bouncerHoldUnlock = targetUnlock
                if (targetUnlock) {
                    fgOverlayAlpha = 0f
                    fgLatchFrames = 0
                    fgClearFramesRemaining = 2
                    wakeFromSleepPendingFgSplit = false
                } else {
                    fgOverlayAlpha = 0f
                    fgLatchFrames = 0
                    fgClearFramesRemaining = 2
                    wakeFromSleepPendingFgSplit = true
                    fgSplitEarliestNanos = now + FG_SPLIT_POST_UNLOCK_HOLD_NANOS
                }
                val targetState = if (targetUnlock) PosterState.UNLOCK else PosterState.LOCKED
                configureStageSpring(prevState = PosterState.LOCKED, targetState = targetState)
                stageSpring.setTarget(clamped, velocityOverride = carryVel)
                scene.onStateTransition(
                    targetState,
                    currentAppearance,
                    immediate = false,
                )
            }
            requestRender(source, forceImmediateFrame = true)
        }
    }

    fun setAppearance(appearance: PosterAppearance) {
        post {
            if (currentAppearance != appearance) {
                currentAppearance = appearance
                scene.onStateTransition(currentState, appearance, immediate = false)
                requestRender("appearance", forceImmediateFrame = true)
            }
        }
    }

    fun setAodOffset(offsetX: Int, offsetY: Int) {
        post {
            aodOffsetX = offsetX
            aodOffsetY = offsetY
            requestRender("aod_offset")
        }
    }

    fun setOptions(
        showForeground: Boolean,
        showHud: Boolean,
        aodDimAmount: Float = 0f,
        gyroEnabled: Boolean = true,
    ) {
        post {
            showForegroundOverlay = showForeground
            showTelemetryHud = showHud
            this.gyroEnabled = gyroEnabled
            this.aodDimAmount = aodDimAmount.coerceIn(0f, 0.85f)
            scene.setGyroEnabled(gyroEnabled)
            scene.setAodDimAmount(this.aodDimAmount)
            if (!showForeground) {
                clearForegroundNow()
            }
            requestRender("options", forceImmediateFrame = true)
        }
    }

    fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {
        post {
            val activeForGyro = (visible && currentState != PosterState.SLEEP && !musicCoverOverrideActive) ||
                (shadeActive && shadeSettledOpen && shadeSurface?.isValid == true)
            if (!activeForGyro) return@post
            scene.setGyroTilt(pitchNormalized, rollNormalized)
            requestRender("gyro", forceImmediateFrame = false)
        }
    }

    fun setMusicCoverOverride(active: Boolean, bitmap: Bitmap?) {
        post {
            val now = System.nanoTime()
            val enable = active && bitmap != null && !bitmap.isRecycled
            val wasActive = musicCoverOverrideActive
            val prevBmp = musicCoverBitmap
            val animate = visible && currentState == PosterState.LOCKED

            if (enable) {
                musicCoverOverrideActive = true
                if (wasActive && prevBmp != null && !prevBmp.isRecycled && prevBmp !== bitmap
                    && musicCoverAlpha >= 0.95f && animate
                ) {
                    // Smooth track-change / blur-toggle crossfade between two covers.
                    musicCoverFromBitmap = prevBmp
                    musicCoverBitmap = bitmap
                    musicCoverTrackSwapProgress = 0f
                    musicCoverTrackSwapStartNanos = now
                    musicCoverAlpha = 1f
                    musicCoverTargetAlpha = 1f
                    transitionKeepAliveUntilNanos = maxOf(
                        transitionKeepAliveUntilNanos,
                        now + MUSIC_COVER_SWAP_NANOS + 80_000_000L,
                    )
                } else {
                    musicCoverFromBitmap = null
                    musicCoverBitmap = bitmap
                    musicCoverTrackSwapProgress = 1f
                    if (animate && musicCoverAlpha < 0.996f) {
                        musicCoverFadeStartAlpha = musicCoverAlpha
                        musicCoverTargetAlpha = 1f
                        musicCoverFadeStartNanos = now
                        musicCoverFadeDurationNanos = MUSIC_COVER_FADE_NANOS
                        transitionKeepAliveUntilNanos = maxOf(
                            transitionKeepAliveUntilNanos,
                            now + MUSIC_COVER_FADE_NANOS + 80_000_000L,
                        )
                    } else {
                        musicCoverAlpha = 1f
                        musicCoverTargetAlpha = 1f
                    }
                }
                fgOverlayAlpha = 0f
                fgLatchFrames = 0
                fgClearFramesRemaining = 2
            } else {
                musicCoverOverrideActive = false
                musicCoverFromBitmap = null
                musicCoverTrackSwapProgress = 1f
                if (animate && musicCoverBitmap != null && !musicCoverBitmap!!.isRecycled
                    && musicCoverAlpha > 0.004f
                ) {
                    // Keep musicCoverBitmap until fade-out to super wallpaper completes.
                    musicCoverFadeStartAlpha = musicCoverAlpha
                    musicCoverTargetAlpha = 0f
                    musicCoverFadeStartNanos = now
                    musicCoverFadeDurationNanos = MUSIC_COVER_FADE_NANOS
                    transitionKeepAliveUntilNanos = maxOf(
                        transitionKeepAliveUntilNanos,
                        now + MUSIC_COVER_FADE_NANOS + 80_000_000L,
                    )
                } else {
                    musicCoverAlpha = 0f
                    musicCoverTargetAlpha = 0f
                    musicCoverBitmap = null
                }
                fgClearFramesRemaining = 2
            }
            requestRender(if (enable) "music_cover_on" else "music_cover_off", forceImmediateFrame = true)
        }
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        preloadExecutor.shutdownNow()
        renderHandler.post {
            cancelFrame()
            setHighRefreshRateVote(false)
            setShadeHighRefreshVote(false)
            scene.dispose()
            backgroundHolder = null
            foregroundSurface?.let { runCatching { it.release() } }
            foregroundSurface = null
            shadeSurface?.let { runCatching { it.release() } }
            shadeSurface = null
            renderThread.quitSafely()
        }
    }

    private fun setShadeHighRefreshVote(active: Boolean) {
        if (shadeHighRefreshVoted == active) return
        shadeHighRefreshVoted = active
        val rate = if (active) 120f else 0f
        shadeSurface?.takeIf { it.isValid }?.let { s ->
            runCatching {
                s.setFrameRate(
                    rate,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                )
            }
        }
    }

    private fun setHighRefreshRateVote(active: Boolean) {
        val wantFgVote = active && fgOverlayAlpha > 0.004f
        if (highRefreshVoteActive != active) {
            highRefreshVoteActive = active
            val rate = if (active) 120f else 0f
            backgroundHolder?.surface?.takeIf { it.isValid }?.let { s ->
                runCatching {
                    s.setFrameRate(
                        rate,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                    )
                }
            }
        }
        if (fgHighRefreshVoted != wantFgVote) {
            fgHighRefreshVoted = wantFgVote
            val fgRate = if (wantFgVote) 120f else 0f
            foregroundSurface?.takeIf { it.isValid }?.let { s ->
                runCatching {
                    s.setFrameRate(
                        fgRate,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                    )
                }
            }
        }
    }

    private fun post(block: () -> Unit) {
        if (destroyed.get()) return
        renderHandler.post(block)
    }

    private fun isShadeRenderable(): Boolean {
        val s = shadeSurface
        return shadeActive && s != null && s.isValid && shadeWidth > 0 && shadeHeight > 0
    }

    private fun requestRender(reason: String, forceImmediateFrame: Boolean = false) {
        val keepAlive = System.nanoTime() < transitionKeepAliveUntilNanos
        if (!visible && !isShadeRenderable() && !keepAlive && !forceImmediateFrame &&
            reason != "aod_offset" && reason != "fg_attach"
        ) return
        val ch = choreographer ?: Choreographer.getInstance().also { choreographer = it }
        if (!frameScheduled) {
            frameScheduled = true
            ch.postFrameCallback(frameCallback)
        }
    }

    private fun cancelFrame() {
        if (frameScheduled) {
            choreographer?.removeFrameCallback(frameCallback)
            frameScheduled = false
        }
        lastFrameNanos = 0L
    }

    private fun onDoFrame(frameTimeNanos: Long) {
        val now = System.nanoTime()
        if (pendingUnlockToLocked && now >= pendingUnlockLockLaunchNanos) {
            launchDeferredUnlockToLocked(now)
        }
        if (pendingVisibleWakeStart) {
            val readyForTarget = when (pendingWakeTargetState) {
                PosterState.UNLOCK -> true
                else -> (visible && now >= pendingVisibleWakeMinLaunchNanos) || now >= pendingVisibleWakeDeadlineNanos
            }
            if (readyForTarget) {
                val reason = when {
                    now >= pendingVisibleWakeDeadlineNanos -> "frame_timeout"
                    pendingWakeTargetState == PosterState.UNLOCK -> "frame_unlock"
                    else -> "frame_coalesced"
                }
                launchDeferredWakeTransition(now, reason = reason)
            }
        }

        val dtSec = if (lastFrameNanos == 0L) {
            1f / 120f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
        }
        if (lastFrameNanos != 0L && dtSec > 0f) {
            val instFps = 1f / dtSec
            smoothedFps = if (smoothedFps == 0f) instFps else (smoothedFps * 0.85f + instFps * 0.15f)
            if (wakeBenchActive) {
                val dtMs = dtSec * 1000f
                if (dtMs > wakeBenchMaxDtMs) wakeBenchMaxDtMs = dtMs
            }
        }
        if (wakeBenchActive) {
            wakeBenchFrames++
        }
        lastFrameNanos = frameTimeNanos

        val stillMoving = if (pendingVisibleWakeStart) true else stageSpring.step(dtSec)
        val sceneNeedsMore = if (pendingVisibleWakeStart) false else scene.step(dtSec)

        // Step music cover enter/exit/track-swap crossfade (cubic ease-out, matching static wallpaper feel).
        var musicCoverAnimating = false
        if (kotlin.math.abs(musicCoverAlpha - musicCoverTargetAlpha) > 0.001f) {
            val dur = musicCoverFadeDurationNanos.coerceAtLeast(1L)
            val t = ((now - musicCoverFadeStartNanos).toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            musicCoverAlpha = musicCoverFadeStartAlpha + (musicCoverTargetAlpha - musicCoverFadeStartAlpha) * eased
            if (t >= 1f) {
                musicCoverAlpha = musicCoverTargetAlpha
            } else {
                musicCoverAnimating = true
            }
        }
        if (musicCoverTrackSwapProgress < 1f) {
            val t = ((now - musicCoverTrackSwapStartNanos).toDouble() / MUSIC_COVER_SWAP_NANOS.toDouble())
                .toFloat().coerceIn(0f, 1f)
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            musicCoverTrackSwapProgress = eased
            if (t >= 1f) {
                musicCoverTrackSwapProgress = 1f
                musicCoverFromBitmap = null
            } else {
                musicCoverAnimating = true
            }
        }
        if (!musicCoverOverrideActive && musicCoverAlpha <= 0.001f) {
            musicCoverAlpha = 0f
            musicCoverBitmap = null
            musicCoverFromBitmap = null
        }

        // Unlocked LockShade rendering path: render at most ONE surface per VSync to keep
        // complex super wallpapers within the 8.3ms (120Hz) GPU frame budget:
        //  - SHADE_VIS_HIDDEN (primed, alpha==0): draw desktop backgroundHolder only if visible;
        //    skip shadeSurface to avoid waking SystemUI's RenderThread on an invisible TextureView.
        //  - SHADE_VIS_BLENDING / SHADE_VIS_OPAQUE / shadeSettledOpen: draw shadeSurface only,
        //    skipping backgroundHolder underneath the curtain/opaque shade.
        val shadeSurf = shadeSurface
        val shadeValid = shadeSurf != null && shadeSurf.isValid && shadeWidth > 0 && shadeHeight > 0
        if (shadeActive && (shadeValid || visible)) {
            val shadeSnapshot = PosterRenderSnapshot(
                state = if (shadeSettledOpen) PosterState.LOCKED else PosterState.UNLOCK,
                appearance = currentAppearance,
                stageValue = stageSpring.value,
                rawUnlockRatio = (1f - shadeProgress).coerceIn(0f, 1f),
                interactiveDrag = !shadeSettledOpen,
                aodOffsetX = 0,
                aodOffsetY = 0,
                foregroundAttached = false,
                showForegroundOverlay = false,
                showTelemetryHud = false,
                fgOverlayAlpha = 0f,
                fgSplitSettled = false,
                keepForegroundOnBackground = true,
                measuredFps = smoothedFps,
                lastSignalSource = lastSignalSource,
            )
            latestSnapshot = shadeSnapshot
            val drawShade: Boolean
            val drawBg: Boolean
            when {
                !shadeValid -> {
                    drawShade = false
                    drawBg = visible
                }
                shadeSettledOpen || shadeVisibilityMode == SHADE_VIS_OPAQUE -> {
                    drawShade = true
                    drawBg = false
                }
                shadeVisibilityMode == SHADE_VIS_HIDDEN -> {
                    drawShade = !shadePrimed
                    drawBg = visible && !drawShade
                }
                shadeVisibilityMode == SHADE_VIS_BLENDING -> {
                    drawShade = true
                    drawBg = false
                }
                else -> {
                    // Legacy caller without visibility hints: prime shadeSurface on frame 0, then
                    // drive desktop backgroundHolder during early pull and shadeSurface past 50%.
                    drawShade = !shadePrimed || !visible || shadeProgress >= 0.45f
                    drawBg = visible && !drawShade
                }
            }
            if (drawBg) {
                drawBackgroundFrame(shadeSnapshot, allowMusicCover = false)
            }
            if (drawShade && shadeSurf != null) {
                drawShadeFrame(shadeSurf, shadeWidth, shadeHeight, shadeSnapshot)
                shadePrimed = true
            }
            val anySurfaceActive = drawBg || drawShade
            val shadeNeedsMore = (stillMoving || sceneNeedsMore) && anySurfaceActive
            val wantHighRefresh = shadeNeedsMore || (!shadeSettledOpen && anySurfaceActive)
            setHighRefreshRateVote(drawBg && wantHighRefresh)
            setShadeHighRefreshVote(drawShade && wantHighRefresh)
            if (shadeNeedsMore) {
                frameScheduled = true
                choreographer?.postFrameCallback(frameCallback)
            } else {
                lastFrameNanos = 0L
            }
            return
        }

        val fgSurf = foregroundSurface
        val fgValid = fgSurf != null && fgSurf.isValid && fgWidth > 0 && fgHeight > 0

        // Guard against deduplicated tracking=false at ratio=0 after dragging back down to LOCKED.
        if (interactiveDrag && rawUnlockRatio <= 0.02f && lastDragNanos > 0L &&
            now - lastDragNanos >= 200_000_000L
        ) {
            interactiveDrag = false
            lastDragNanos = 0L
        }

        // Manage stationary foreground depth handoff after SLEEP -> LOCKED, UNLOCK -> LOCKED, or
        // swipe/bouncer rebound settles — AND self-heal whenever LOCKED is stationary with
        // fgOverlayAlpha < 1f so depth can never remain permanently stuck at 0.
        var fgHandoffActive = false
        val canSplitForeground = !pendingVisibleWakeStart &&
            !pendingUnlockToLocked &&
            !bouncerHoldUnlock &&
            !musicCoverOverrideActive &&
            musicCoverAlpha <= 0.004f &&
            currentState == PosterState.LOCKED &&
            fgValid &&
            showForegroundOverlay
        if (canSplitForeground) {
            val atRestLocked = !interactiveDrag &&
                kotlin.math.abs(stageSpring.value) < 0.06f &&
                kotlin.math.abs(stageSpring.velocity) < 0.60f
            val holdElapsed = now >= fgSplitEarliestNanos
            if (wakeFromSleepPendingFgSplit || fgOverlayAlpha < 1f) {
                val motionCalm = atRestLocked && holdElapsed && !scene.hasSignificantTransitionMotion()
                if (motionCalm || (atRestLocked && holdElapsed && !stillMoving && !sceneNeedsMore)) {
                    if (fgOverlayAlpha < 1f) {
                        fgOverlayAlpha = (fgOverlayAlpha + dtSec / 0.08f).coerceAtMost(1f)
                        fgHandoffActive = true
                    } else if (fgLatchFrames < 2) {
                        fgLatchFrames++
                        fgHandoffActive = true
                    } else {
                        wakeFromSleepPendingFgSplit = false
                    }
                } else if (!interactiveDrag && !holdElapsed) {
                    // Keep ticking until the post-wake hold window finishes so fgOverlayAlpha fades in.
                    fgHandoffActive = true
                } else if (interactiveDrag && rawUnlockRatio <= 0.02f) {
                    // Keep ticking briefly until the idle drag timeout clears interactiveDrag.
                    fgHandoffActive = true
                }
            } else if (fgLatchFrames < 2) {
                fgLatchFrames++
                fgHandoffActive = true
            }
        } else {
            fgOverlayAlpha = 0f
            fgLatchFrames = 0
        }

        val fgSplitSettled = fgValid && showForegroundOverlay && fgOverlayAlpha >= 0.996f && fgLatchFrames >= 2

        val snapshot = PosterRenderSnapshot(
            state = currentState,
            appearance = currentAppearance,
            stageValue = stageSpring.value,
            rawUnlockRatio = rawUnlockRatio,
            interactiveDrag = interactiveDrag,
            aodOffsetX = aodOffsetX,
            aodOffsetY = aodOffsetY,
            foregroundAttached = fgValid,
            showForegroundOverlay = showForegroundOverlay,
            showTelemetryHud = showTelemetryHud,
            fgOverlayAlpha = fgOverlayAlpha,
            fgSplitSettled = fgSplitSettled,
            keepForegroundOnBackground = true,
            measuredFps = smoothedFps,
            lastSignalSource = lastSignalSource,
        )
        latestSnapshot = snapshot

        // Draw BOTH surfaces inside the exact same VSync callback; flush 2 consecutive transparent
        // frames onto the foreground TextureView when exiting dual-surface mode so multi-buffered
        // SurfaceTexture queues never retain a stale lockscreen frame.
        val coverShowing = isMusicCoverShowing(snapshot)
        drawBackgroundFrame(snapshot)
        var fgNeedsClearFrame = false
        if (fgValid && fgSurf != null) {
            if (!coverShowing && scene.hasForegroundContent(snapshot)) {
                fgClearFramesRemaining = 2
                drawForegroundFrame(fgSurf, fgWidth, fgHeight, snapshot)
            } else if (fgClearFramesRemaining > 0) {
                clearForegroundNow()
                fgClearFramesRemaining--
                fgNeedsClearFrame = fgClearFramesRemaining > 0
            }
        }

        // Strict event-driven loop: keep animating through AOD -> Lockscreen handoff even before
        // onVisibilityChanged(true) fires, then stop immediately once springs settle (0% idle GPU).
        val keepAlive = System.nanoTime() < transitionKeepAliveUntilNanos
        val wantsMoreFrames = stillMoving ||
            sceneNeedsMore ||
            musicCoverAnimating ||
            fgHandoffActive ||
            fgNeedsClearFrame ||
            pendingVisibleWakeStart ||
            pendingUnlockToLocked
        if (wantsMoreFrames && (visible || keepAlive)) {
            setHighRefreshRateVote(true)
            frameScheduled = true
            choreographer?.postFrameCallback(frameCallback)
        } else {
            lastFrameNanos = 0L
            setHighRefreshRateVote(false)
            if (wakeBenchActive && wakeBenchFrames >= 2) {
                val durMs = ((System.nanoTime() - wakeBenchStartNanos) / 1_000_000L).coerceAtLeast(1L)
                val avgFps = (wakeBenchFrames * 1000f / durMs).toInt()
                onDiagnosticError?.invoke(
                    "Wake anim: ${wakeBenchFrames}f in ${durMs}ms (~${avgFps}fps, maxDt=${wakeBenchMaxDtMs.toInt()}ms, vis=$visible)",
                )
            }
            wakeBenchActive = false
        }
    }

    private fun isMusicCoverShowing(snapshot: PosterRenderSnapshot): Boolean {
        val bmp = musicCoverBitmap
        return bmp != null &&
            !bmp.isRecycled &&
            musicCoverAlpha > 0.004f &&
            snapshot.state != PosterState.UNLOCK
    }

    private fun drawCoverBitmapToViewport(canvas: Canvas, bmp: Bitmap, dstW: Int, dstH: Int, alpha: Int) {
        val bw = bmp.width
        val bh = bmp.height
        if (bw <= 0 || bh <= 0 || dstW <= 0 || dstH <= 0 || alpha <= 0) return
        val scale = maxOf(dstW.toFloat() / bw.toFloat(), dstH.toFloat() / bh.toFloat())
        val cropW = (dstW / scale).toInt().coerceIn(1, bw)
        val cropH = (dstH / scale).toInt().coerceIn(1, bh)
        val left = ((bw - cropW) / 2).coerceAtLeast(0)
        val top = ((bh - cropH) / 2).coerceAtLeast(0)
        musicCoverSrcRect.set(left, top, (left + cropW).coerceAtMost(bw), (top + cropH).coerceAtMost(bh))
        musicCoverDstRect.set(0f, 0f, dstW.toFloat(), dstH.toFloat())
        musicCoverPaint.alpha = alpha.coerceIn(0, 255)
        canvas.drawBitmap(bmp, musicCoverSrcRect, musicCoverDstRect, musicCoverPaint)
    }

    private fun drawMusicCoverLayer(
        canvas: Canvas,
        coverBmp: Bitmap,
        dstW: Int,
        dstH: Int,
        snapshot: PosterRenderSnapshot,
    ) {
        val coverAlpha = musicCoverAlpha.coerceIn(0f, 1f)
        if (coverAlpha < 0.996f) {
            // Crossfading between HyperPoster super wallpaper and music cover.
            scene.drawBackground(canvas, dstW, dstH, snapshot)
            drawCoverBitmapToViewport(canvas, coverBmp, dstW, dstH, (coverAlpha * 255f).toInt())
        } else {
            val fromBmp = musicCoverFromBitmap
            val swap = musicCoverTrackSwapProgress.coerceIn(0f, 1f)
            if (swap < 0.996f && fromBmp != null && !fromBmp.isRecycled) {
                drawCoverBitmapToViewport(canvas, fromBmp, dstW, dstH, 255)
                drawCoverBitmapToViewport(canvas, coverBmp, dstW, dstH, (swap * 255f).toInt())
            } else {
                drawCoverBitmapToViewport(canvas, coverBmp, dstW, dstH, 255)
            }
        }
        if (snapshot.state == PosterState.SLEEP && aodDimAmount > 0.005f) {
            val alpha = (aodDimAmount.coerceIn(0f, 0.85f) * 255f).toInt()
            musicCoverDstRect.set(0f, 0f, dstW.toFloat(), dstH.toFloat())
            musicCoverAodScrimPaint.color = Color.argb(alpha, 0, 0, 0)
            canvas.drawRect(musicCoverDstRect, musicCoverAodScrimPaint)
        }
    }

    private fun drawBackgroundFrame(
        snapshot: PosterRenderSnapshot,
        allowMusicCover: Boolean = true,
    ) {
        val holder = backgroundHolder ?: return
        val surface = holder.surface
        if (surface == null || !surface.isValid) return
        val w = bgWidth
        val h = bgHeight
        if (w <= 0 || h <= 0) return

        var canvas: Canvas? = null
        try {
            canvas = holder.lockHardwareCanvas()
            if (canvas != null) {
                val vpW = if (viewportWidth in 1 until w) viewportWidth else w
                val vpH = if (viewportHeight in 1 until h) viewportHeight else h
                val coverBmp = if (allowMusicCover && isMusicCoverShowing(snapshot)) musicCoverBitmap else null
                if (vpW < w || vpH < h) {
                    // Launcher widens the wallpaper surface (e.g. 2400x2400) for home parallax.
                    // Keep scene coordinates strictly locked to the visible physical display
                    // viewport (1080x2400) aligned with WindowManager's xOffset so unlocking from
                    // Lockscreen to Home never jumps in scale.
                    val offsetPx = ((w - vpW) * xOffset).coerceIn(0f, (w - vpW).toFloat())
                    canvas.drawColor(Color.BLACK)
                    canvas.save()
                    canvas.translate(offsetPx, 0f)
                    canvas.clipRect(0f, 0f, vpW.toFloat(), vpH.toFloat())
                    if (coverBmp != null && !coverBmp.isRecycled) {
                        drawMusicCoverLayer(canvas, coverBmp, vpW, vpH, snapshot)
                    } else {
                        scene.drawBackground(canvas, vpW, vpH, snapshot)
                    }
                    canvas.restore()
                } else {
                    if (coverBmp != null && !coverBmp.isRecycled) {
                        drawMusicCoverLayer(canvas, coverBmp, w, h, snapshot)
                    } else {
                        scene.drawBackground(canvas, w, h, snapshot)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(tag, "drawBackgroundFrame failed: ${t.message}")
        } finally {
            if (canvas != null) {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
        }
    }

    private fun drawForegroundFrame(
        surface: Surface,
        w: Int,
        h: Int,
        snapshot: PosterRenderSnapshot,
    ) {
        if (!surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = surface.lockHardwareCanvas()
            if (canvas != null) {
                scene.drawForeground(canvas, w, h, snapshot)
            }
        } catch (t: Throwable) {
            Log.e(tag, "drawForegroundFrame failed: ${t.message}", t)
            onDiagnosticError?.invoke("FG draw failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (canvas != null) {
                runCatching { surface.unlockCanvasAndPost(canvas) }
            }
        }
    }

    private fun clearForegroundNow() {
        val surface = foregroundSurface ?: return
        if (!surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = surface.lockHardwareCanvas()
            canvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        } catch (_: Throwable) {
        } finally {
            if (canvas != null) {
                runCatching { surface.unlockCanvasAndPost(canvas) }
            }
        }
    }

    private fun drawShadeFrame(
        surface: Surface,
        w: Int,
        h: Int,
        snapshot: PosterRenderSnapshot,
    ) {
        if (!surface.isValid || w <= 0 || h <= 0) return
        var canvas: Canvas? = null
        try {
            canvas = surface.lockHardwareCanvas()
            if (canvas != null) {
                scene.drawBackground(canvas, w, h, snapshot)
            }
        } catch (t: Throwable) {
            Log.w(tag, "drawShadeFrame failed: ${t.message}")
        } finally {
            if (canvas != null) {
                runCatching { surface.unlockCanvasAndPost(canvas) }
            }
        }
    }

    private fun clearShadeSurfaceNow() {
        val surface = shadeSurface ?: return
        if (!surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = surface.lockHardwareCanvas()
            canvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        } catch (_: Throwable) {
        } finally {
            if (canvas != null) {
                runCatching { surface.unlockCanvasAndPost(canvas) }
            }
        }
    }

    companion object {
        const val SHADE_VIS_UNKNOWN = -1
        const val SHADE_VIS_HIDDEN = 0
        const val SHADE_VIS_BLENDING = 1
        const val SHADE_VIS_OPAQUE = 2
        private const val WAKE_LOCKED_COALESCE_NANOS = 110_000_000L
        private const val UNLOCK_TO_LOCKED_COALESCE_NANOS = 80_000_000L
        private const val FG_SPLIT_POST_WAKE_HOLD_NANOS = 160_000_000L
        private const val FG_SPLIT_POST_UNLOCK_HOLD_NANOS = 140_000_000L
        private const val DEFAULT_STAGE_STIFFNESS = 240f
        private const val DEFAULT_STAGE_DAMPING = 26f
        private const val SLEEP_LOCK_STAGE_STIFFNESS = 85f
        private const val SLEEP_LOCK_STAGE_DAMPING = 17f
        private const val MUSIC_COVER_FADE_NANOS = 380_000_000L
        private const val MUSIC_COVER_SWAP_NANOS = 260_000_000L
    }
}
