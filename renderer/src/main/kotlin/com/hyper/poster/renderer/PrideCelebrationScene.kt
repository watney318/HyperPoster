package com.hyper.poster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import com.hyper.poster.caml.SpringScalar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Native full-resolution vector interactive wallpaper faithfully recreating Apple's
 * iOS "Pride Celebration" (彩虹 · 欢庆彩屑) — hundreds of vibrant 11-color Progress Pride
 * rounded confetti dashes arranged in a sweeping organic S-wave across a crisp Light (white)
 * or Dark (OLED black) canvas.
 *
 * Rendered directly with hardware-accelerated Skia vector primitives at the display's native
 * physical resolution (zero low-res bitmap scaling, 120Hz spring physics, 0% idle GPU).
 */
class PrideCelebrationScene : PosterScene {

    private data class ConfettiDash(
        val lockX: Float,       // normalized 0..1
        val lockY: Float,       // normalized 0..1
        val sleepX: Float,
        val sleepY: Float,
        val unlockX: Float,
        val unlockY: Float,
        val lengthFrac: Float,  // relative to viewport width
        val widthFrac: Float,   // relative to viewport width
        val lockAngleDeg: Float,
        val sleepAngleDeg: Float,
        val unlockAngleDeg: Float,
        val lightColor: Int,
        val darkColor: Int,
        val depth: Float,       // 0 = back, 1 = front (drives draw order & gyro parallax)
        val phaseDelay: Float,  // 0..0.32 staggered organic bloom wave
    )

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dimPaint = Paint().apply { style = Paint.Style.FILL }

    private val wakeSpring = SpringScalar(initialValue = 1f, mass = 1.1f, stiffness = 92f, damping = 18.5f)
    private val unlockSpring = SpringScalar(initialValue = 0f, mass = 1.0f, stiffness = 185f, damping = 24f)
    private val darkSpring = SpringScalar(initialValue = 0f, mass = 1.0f, stiffness = 180f, damping = 26f)

    @Volatile
    private var currentState: PosterState = PosterState.LOCKED

    @Volatile
    private var currentAppearance: PosterAppearance = PosterAppearance.LIGHT

    @Volatile
    private var gyroPitch: Float = 0f

    @Volatile
    private var gyroRoll: Float = 0f

    @Volatile
    private var gyroEnabled: Boolean = true

    @Volatile
    private var aodDimAmount: Float = 0f

    private val dashes: List<ConfettiDash> = buildConfettiField()

    override fun onStateTransition(state: PosterState, appearance: PosterAppearance, immediate: Boolean) {
        currentState = state
        currentAppearance = appearance
        val targetWake = if (state == PosterState.SLEEP) 0f else 1f
        val targetUnlock = if (state == PosterState.UNLOCK) 1f else 0f
        val targetDark = if (appearance == PosterAppearance.DARK) 1f else 0f

        if (state == PosterState.SLEEP) {
            wakeSpring.stiffness = 82f
            wakeSpring.damping = 18.5f
        } else {
            wakeSpring.stiffness = 96f
            wakeSpring.damping = 18.0f
        }

        if (immediate) {
            wakeSpring.snapTo(targetWake)
            unlockSpring.snapTo(targetUnlock)
            darkSpring.snapTo(targetDark)
        } else {
            wakeSpring.setTarget(targetWake)
            unlockSpring.setTarget(targetUnlock)
            darkSpring.setTarget(targetDark)
        }
    }

    override fun onScrubUnlockRatio(ratio: Float, appearance: PosterAppearance, dtSec: Float) {
        currentAppearance = appearance
        wakeSpring.snapTo(1f)
        unlockSpring.snapTo(ratio.coerceIn(0f, 1f))
        darkSpring.snapTo(if (appearance == PosterAppearance.DARK) 1f else 0f)
    }

    override fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {
        gyroPitch = pitchNormalized.coerceIn(-1f, 1f)
        gyroRoll = rollNormalized.coerceIn(-1f, 1f)
    }

    override fun setGyroEnabled(enabled: Boolean) {
        gyroEnabled = enabled
        if (!enabled) {
            gyroPitch = 0f
            gyroRoll = 0f
        }
    }

    override fun setAodDimAmount(dimAmount: Float) {
        aodDimAmount = dimAmount.coerceIn(0f, 0.85f)
    }

    override fun hasForegroundContent(snapshot: PosterRenderSnapshot): Boolean = false

    override fun hasSignificantTransitionMotion(): Boolean =
        !wakeSpring.isSettled || !unlockSpring.isSettled || !darkSpring.isSettled

    override fun step(dtSec: Float): Boolean {
        val dt = dtSec.coerceIn(0f, 0.05f)
        val a = wakeSpring.step(dt)
        val b = unlockSpring.step(dt)
        val c = darkSpring.step(dt)
        return a || b || c
    }

    override fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot) {
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()

        val wake = wakeSpring.value.coerceIn(0f, 1f)
        val unlock = unlockSpring.value.coerceIn(0f, 1f)
        val darkT = darkSpring.value.coerceIn(0f, 1f)

        // Pure crisp Apple White in Light mode (dimmed gently in Sleep), pure OLED Black in Dark mode
        val lightBgVal = lerp(196f, 250f, wake)
        val bgV = (lightBgVal * (1f - darkT)).roundToInt().coerceIn(0, 255)
        canvas.drawColor(Color.rgb(bgV, bgV, if (darkT < 0.5f) (bgV + 2).coerceAtMost(255) else bgV))

        val awakeParallax = wake * (if (gyroEnabled) 1f else 0f)
        val baseRoll = gyroRoll * w * 0.042f * awakeParallax
        val basePitch = gyroPitch * h * 0.024f * awakeParallax

        for (d in dashes) {
            // Staggered organic per-dash wake progress
            val localWake = ((wake - d.phaseDelay * 0.45f) / (1f - d.phaseDelay * 0.45f)).coerceIn(0f, 1f)
            val wEase = smoothstep(localWake)
            val uEase = smoothstep(unlock)

            // Interpolate Sleep -> Locked -> Unlock position
            val nx0 = lerp(d.sleepX, d.lockX, wEase)
            val ny0 = lerp(d.sleepY, d.lockY, wEase)
            val nx = lerp(nx0, d.unlockX, uEase)
            val ny = lerp(ny0, d.unlockY, uEase)

            val depthFactor = (d.depth - 0.35f) * 1.4f
            val cx = nx * w + baseRoll * depthFactor
            val cy = ny * h + basePitch * depthFactor

            val ang0 = lerp(d.sleepAngleDeg, d.lockAngleDeg, wEase)
            val ang = lerp(ang0, d.unlockAngleDeg, uEase)
            val rad = (ang * PI / 180.0).toFloat()

            val scale = lerp(0.72f, 1.0f, wEase) * lerp(1.0f, 1.08f, uEase)
            val halfLen = (d.lengthFrac * w * scale) * 0.5f
            val strokeW = (d.widthFrac * w * scale).coerceAtLeast(2f)

            val dx = cos(rad) * halfLen
            val dy = sin(rad) * halfLen

            val color = blendArgb(d.lightColor, d.darkColor, darkT)
            val baseAlpha = lerp(if (darkT > 0.5f) 0.42f else 0.55f, 1.0f, wEase) * lerp(1.0f, 0.96f, uEase)

            strokePaint.color = color
            strokePaint.alpha = (baseAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            strokePaint.strokeWidth = strokeW
            canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, strokePaint)
        }

        // Subtle OLED AOD dim scrim at deep SLEEP in Dark mode
        val aodFactor = (1f - wake).coerceIn(0f, 1f)
        if (aodFactor > 0.02f && aodDimAmount > 0.01f && darkT > 0.3f) {
            dimPaint.color = Color.argb((aodFactor * darkT * aodDimAmount * 255f).roundToInt().coerceIn(0, 180), 0, 0, 0)
            canvas.drawRect(0f, 0f, w, h, dimPaint)
        }
    }

    override fun drawForeground(
        canvas: Canvas,
        width: Int,
        height: Int,
        snapshot: PosterRenderSnapshot,
        clearCanvas: Boolean,
    ) {
        if (clearCanvas) {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        }
    }

    private fun buildConfettiField(): List<ConfettiDash> {
        val rng = Random(20230517)
        val list = ArrayList<ConfettiDash>(360)

        // Apple Progress Pride 11-band palette (ordered from inner concave spine -> outer vibrant crest)
        // Each entry: Pair(lightModeColor, darkModeColor)
        val spineDark = Color.rgb(20, 20, 24) to Color.rgb(242, 244, 248)
        val brown = Color.rgb(126, 78, 46) to Color.rgb(162, 106, 68)
        val pink = Color.rgb(245, 166, 194) to Color.rgb(255, 174, 204)
        val sky = Color.rgb(112, 198, 240) to Color.rgb(116, 208, 255)
        val whiteNeutral = Color.rgb(228, 232, 238) to Color.rgb(250, 250, 252)
        val purple = Color.rgb(138, 72, 186) to Color.rgb(172, 92, 242)
        val blue = Color.rgb(32, 118, 224) to Color.rgb(46, 142, 255)
        val green = Color.rgb(52, 196, 88) to Color.rgb(56, 218, 102)
        val yellow = Color.rgb(252, 214, 34) to Color.rgb(255, 226, 48)
        val orange = Color.rgb(248, 122, 30) to Color.rgb(255, 134, 36)
        val red = Color.rgb(238, 48, 42) to Color.rgb(255, 58, 52)

        // Band progression from concave left/bottom edge to exuberant right/top edge,
        // matching the exact color zoning in the official Apple Pride Celebration screenshot!
        val upperBands = listOf(
            spineDark, brown, pink, sky, whiteNeutral, purple, blue, green, yellow, orange, red,
        )
        val lowerSplashBands = listOf(
            red, orange, yellow, green, sky, pink, blue, purple, brown, spineDark,
        )

        // 1. Main sweeping S-wave crest (top-center-right -> curving left at y=0.35 -> sweeping down-right at y=0.62)
        //    Matches the exact dense overlapping confetti plume in the user's screenshot!
        val mainCount = 340
        for (i in 0 until mainCount) {
            val t = i.toFloat() / (mainCount - 1).toFloat() // 0 = top (y=-0.04) .. 1 = waist-tail (y=0.72)
            val yBase = -0.04f + t * 0.74f
            // Iconic S-curve centerline matching the screenshot:
            // starts around x=0.58 at top, bows LEFT to x=0.38 near y=0.30, sweeps RIGHT to x=0.62 near y=0.58
            val centerX = 0.56f - 0.20f * sin(t * PI.toFloat() * 1.48f - 0.35f) + 0.06f * t
            // Derivative dx/dy gives tangent orientation along the sweeping wave
            val slopeX = -0.20f * 1.48f * PI.toFloat() * cos(t * PI.toFloat() * 1.48f - 0.35f) * 0.22f
            val bandU = rng.nextFloat() // 0 = left spine (black/brown), 1 = right outer plume (green/yellow/orange/red)

            // Wider lush plume in upper half (0..0.45), tighter sculpted waist near 0.55..0.70
            val plumeWidth = lerp(0.68f, 0.28f, smoothstep((t - 0.35f) / 0.45f))
            val spreadX = (bandU - 0.36f) * plumeWidth + (rng.nextFloat() - 0.5f) * 0.08f
            val lx = centerX + spreadX
            val ly = yBase + (rng.nextFloat() - 0.5f) * 0.045f

            // Pick color systematically across bandU so colors cluster naturally into flowing rainbow bands!
            val colorIdx = ((bandU * (upperBands.size - 1)) + (rng.nextFloat() - 0.5f) * 1.15f)
                .roundToInt().coerceIn(0, upperBands.lastIndex)
            val (lc, dc) = upperBands[colorIdx]

            // Larger bolder dashes in upper-center behind clock, sleeker tighter dashes toward waist
            val sizeBoost = lerp(1.32f, 0.58f, smoothstep((t - 0.18f) / 0.62f))
            val len = (0.082f + rng.nextFloat() * 0.10f) * sizeBoost
            val wid = (0.026f + rng.nextFloat() * 0.020f) * sizeBoost

            // Dash orientation follows the sweeping wave + organic flutter
            val lockDeg = -28f + slopeX * 36f + (bandU - 0.5f) * 26f + (rng.nextFloat() - 0.5f) * 26f
            val sleepDeg = lockDeg * 0.72f
            val unlockDeg = lockDeg + (if (lx < 0.5f) -22f else 22f) + (rng.nextFloat() - 0.5f) * 18f

            // Sleep: gently gathered inward along the spine
            val sx = lerp(centerX, lx, 0.78f)
            val sy = ly + 0.025f

            // Unlock: joyful radial outward expansion keeping lush colorful framing around Home icons!
            val outDx = lx - 0.50f
            val outDy = ly - 0.46f
            val dist = kotlin.math.hypot(outDx.toDouble(), outDy.toDouble()).toFloat().coerceAtLeast(0.05f)
            val burst = 0.075f + 0.095f * (1f - dist.coerceIn(0f, 0.7f))
            val ux = lx + (outDx / dist) * burst + (rng.nextFloat() - 0.5f) * 0.03f
            val uy = ly + (outDy / dist) * burst * 0.70f + (rng.nextFloat() - 0.5f) * 0.025f

            val depth = rng.nextFloat()
            list.add(
                ConfettiDash(
                    lockX = lx, lockY = ly,
                    sleepX = sx, sleepY = sy,
                    unlockX = ux, unlockY = uy,
                    lengthFrac = len, widthFrac = wid,
                    lockAngleDeg = lockDeg, sleepAngleDeg = sleepDeg, unlockAngleDeg = unlockDeg,
                    lightColor = lc, darkColor = dc,
                    depth = depth,
                    phaseDelay = (t * 0.24f + rng.nextFloat() * 0.08f).coerceIn(0f, 0.32f),
                ),
            )
        }

        // 2. Lower exuberant confetti spray (bottom 35% of screen: y = 0.64..1.03,
        //    dense vibrant warm red/orange/yellow/green/cyan splash fanning down-left & bottom-center!)
        val splashCount = 125
        for (i in 0 until splashCount) {
            val t = rng.nextFloat()
            val ly = 0.64f + t * 0.39f
            // Sweeps from mid-left/center down across the bottom edge
            val bandU = rng.nextFloat()
            val lx = 0.08f + bandU * 0.84f + (rng.nextFloat() - 0.5f) * 0.08f
            // Higher density toward left-center (red/orange/yellow) & soft taper toward right edge (pastel blue/pink)
            val colorBias = (bandU * 0.78f + (1f - t) * 0.22f).coerceIn(0f, 1f)
            val colorIdx = (colorBias * (lowerSplashBands.size - 1) + (rng.nextFloat() - 0.5f) * 1.6f)
                .roundToInt().coerceIn(0, lowerSplashBands.lastIndex)
            val (lc, dc) = lowerSplashBands[colorIdx]

            val len = 0.042f + rng.nextFloat() * 0.068f
            val wid = 0.012f + rng.nextFloat() * 0.014f
            val lockDeg = 55f + (bandU - 0.5f) * 48f + (rng.nextFloat() - 0.5f) * 32f
            val sleepDeg = lockDeg * 0.8f
            val unlockDeg = lockDeg + (rng.nextFloat() - 0.5f) * 34f

            val sx = lerp(0.45f, lx, 0.82f)
            val sy = ly - 0.03f
            val ux = lx + (lx - 0.5f) * 0.28f
            val uy = ly + 0.08f + rng.nextFloat() * 0.06f

            list.add(
                ConfettiDash(
                    lockX = lx, lockY = ly,
                    sleepX = sx, sleepY = sy,
                    unlockX = ux, unlockY = uy,
                    lengthFrac = len, widthFrac = wid,
                    lockAngleDeg = lockDeg, sleepAngleDeg = sleepDeg, unlockAngleDeg = unlockDeg,
                    lightColor = lc, darkColor = dc,
                    depth = rng.nextFloat(),
                    phaseDelay = (0.12f + t * 0.20f).coerceIn(0f, 0.32f),
                ),
            )
        }

        // Draw back-to-front by depth so layering is rich and consistent
        list.sortBy { it.depth }
        return list
    }

    companion object {
        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
        private fun smoothstep(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        private fun blendArgb(c0: Int, c1: Int, t: Float): Int {
            val u = t.coerceIn(0f, 1f)
            val r = (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * u).roundToInt()
            val g = (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * u).roundToInt()
            val b = (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * u).roundToInt()
            return Color.rgb(r, g, b)
        }

        fun renderThumbnailBitmap(
            width: Int = 180,
            height: Int = 390,
            appearance: PosterAppearance = PosterAppearance.LIGHT,
        ): Bitmap {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val scene = PrideCelebrationScene()
            try {
                scene.setGyroEnabled(false)
                scene.onStateTransition(PosterState.LOCKED, appearance, immediate = true)
                val snap = PosterRenderSnapshot(
                    state = PosterState.LOCKED,
                    appearance = appearance,
                    stageValue = 0f,
                    foregroundAttached = false,
                    showForegroundOverlay = false,
                    showTelemetryHud = false,
                )
                scene.drawBackground(canvas, width, height, snap)
            } finally {
                scene.dispose()
            }
            return bmp
        }
    }
}
