package com.hyper.poster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import com.hyper.poster.caml.SpringScalar
import kotlin.math.roundToInt

/**
 * Native full-resolution vector interactive wallpaper faithfully recreating Apple's
 * iOS "Pride Woven Ribbon" (彩虹 · 立体编织) — two bold interlocking diagonal 11-stripe
 * Progress Pride silk ribbons crossing in 3D relief with a soft cast shadow over pure OLED black.
 *
 * Rendered natively in Skia Hardware Canvas at full physical screen resolution:
 *  - SLEEP (AOD): Ribbons narrow subtly and dim calmly on pure OLED black with per-stripe stagger.
 *  - LOCKED: Crisp, lush interlocking V/X ribbon fold with soft 3D crossing cast shadow & satin sheen.
 *  - UNLOCK (1:1 finger-scrubbable): Ribbons smoothly glide and expand apart diagonally with live
 *    3D depth parallax between front and back ribbons.
 */
class PrideWovenRibbonScene : PosterScene {

    private val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dimPaint = Paint().apply { style = Paint.Style.FILL }

    private val wakeSpring = SpringScalar(initialValue = 1f, mass = 1.1f, stiffness = 86f, damping = 18.0f)
    private val unlockSpring = SpringScalar(initialValue = 0f, mass = 1.0f, stiffness = 175f, damping = 24f)

    @Volatile
    private var gyroPitch: Float = 0f

    @Volatile
    private var gyroRoll: Float = 0f

    @Volatile
    private var gyroEnabled: Boolean = true

    @Volatile
    private var aodDimAmount: Float = 0f

    // Exact 11-stripe Apple Progress Pride ribbon palette (order matching the official iOS screenshot!)
    private val stripeColors = intArrayOf(
        Color.rgb(232, 46, 44),   // Red
        Color.rgb(245, 130, 32),  // Orange
        Color.rgb(247, 211, 44),  // Yellow
        Color.rgb(58, 182, 76),   // Green
        Color.rgb(34, 120, 212),  // Blue
        Color.rgb(124, 62, 166),  // Purple
        Color.rgb(112, 70, 42),   // Brown
        Color.rgb(30, 30, 34),    // Black / Deep Charcoal
        Color.rgb(122, 200, 238), // Light Blue
        Color.rgb(242, 168, 196), // Soft Pink
        Color.rgb(242, 243, 246), // Pure White
    )

    override fun onStateTransition(state: PosterState, appearance: PosterAppearance, immediate: Boolean) {
        val targetWake = if (state == PosterState.SLEEP) 0f else 1f
        val targetUnlock = if (state == PosterState.UNLOCK) 1f else 0f

        wakeSpring.stiffness = if (state == PosterState.SLEEP) 78f else 90f
        wakeSpring.damping = 18.2f

        if (immediate) {
            wakeSpring.snapTo(targetWake)
            unlockSpring.snapTo(targetUnlock)
        } else {
            wakeSpring.setTarget(targetWake)
            unlockSpring.setTarget(targetUnlock)
        }
    }

    override fun onScrubUnlockRatio(ratio: Float, appearance: PosterAppearance, dtSec: Float) {
        wakeSpring.snapTo(1f)
        unlockSpring.snapTo(ratio.coerceIn(0f, 1f))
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
        !wakeSpring.isSettled || !unlockSpring.isSettled

    override fun step(dtSec: Float): Boolean {
        val dt = dtSec.coerceIn(0f, 0.05f)
        val a = wakeSpring.step(dt)
        val b = unlockSpring.step(dt)
        return a || b
    }

    override fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot) {
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()

        // Pure OLED black canvas
        canvas.drawColor(Color.BLACK)

        val wake = wakeSpring.value.coerceIn(0f, 1f)
        val unlock = unlockSpring.value.coerceIn(0f, 1f)
        val wEase = smoothstep(wake)
        val uEase = smoothstep(unlock)

        val awakeParallax = wake * (if (gyroEnabled) 1f else 0f)
        val rollPx = gyroRoll * w * 0.032f * awakeParallax
        val pitchPx = gyroPitch * h * 0.018f * awakeParallax

        // Total ribbon band thickness (11 crisp flush stripes)
        val bandTotalW = w * lerp(0.84f, 1.04f, wEase) * lerp(1.0f, 1.12f, uEase)
        val ribbonLen = h * 2.2f

        // 1. BACK RIBBON (sweeping from upper-right -> middle-left, passing UNDER front ribbon)
        //    Matches exact orientation in user's official iOS screenshot (~ -43 deg)
        val backCx = w * lerp(0.44f, 0.38f, uEase) - rollPx * 0.65f
        val backCy = h * lerp(0.27f, 0.20f, uEase) - pitchPx * 0.55f
        val backAngle = lerp(-40f, -43.5f, wEase) - uEase * 5.5f
        drawRibbon(
            canvas = canvas,
            cx = backCx,
            cy = backCy,
            angleDeg = backAngle,
            ribbonLen = ribbonLen,
            bandTotalW = bandTotalW,
            wake = wake,
            unlock = uEase,
            isFront = false,
            brightnessMul = lerp(0.34f, 0.90f, wEase) * lerp(1.0f, 0.88f, uEase),
        )

        // 2. FRONT RIBBON (sweeping from middle-left -> lower-right, crossing OVER back ribbon!)
        //    Matches exact orientation in user's official iOS screenshot (~ +43 deg)
        val frontCx = w * lerp(0.38f, 0.44f, uEase) + rollPx * 1.15f
        val frontCy = h * lerp(0.67f, 0.74f, uEase) + pitchPx * 0.85f
        val frontAngle = lerp(40f, 43.5f, wEase) + uEase * 5.5f

        // Soft 3D cast shadow projected by front ribbon onto back ribbon at the crossing
        drawCrossingShadow(
            canvas = canvas,
            cx = frontCx,
            cy = frontCy,
            angleDeg = frontAngle,
            ribbonLen = ribbonLen,
            bandTotalW = bandTotalW,
            alpha = wEase * 0.74f,
        )

        drawRibbon(
            canvas = canvas,
            cx = frontCx,
            cy = frontCy,
            angleDeg = frontAngle,
            ribbonLen = ribbonLen,
            bandTotalW = bandTotalW,
            wake = wake,
            unlock = uEase,
            isFront = true,
            brightnessMul = lerp(0.40f, 1.00f, wEase) * lerp(1.0f, 0.92f, uEase),
        )

        // Subtle OLED AOD safety dim scrim at deep SLEEP
        val aodFactor = (1f - wake).coerceIn(0f, 1f)
        if (aodFactor > 0.02f && aodDimAmount > 0.01f) {
            dimPaint.color = Color.argb((aodFactor * aodDimAmount * 0.75f * 255f).roundToInt().coerceIn(0, 180), 0, 0, 0)
            canvas.drawRect(0f, 0f, w, h, dimPaint)
        }
    }

    private fun drawRibbon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        angleDeg: Float,
        ribbonLen: Float,
        bandTotalW: Float,
        wake: Float,
        unlock: Float,
        isFront: Boolean,
        brightnessMul: Float,
    ) {
        val count = stripeColors.size
        val stripeH = bandTotalW / count.toFloat()
        val halfTotal = bandTotalW * 0.5f
        val halfLen = ribbonLen * 0.5f

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angleDeg)

        for (i in 0 until count) {
            // Subtle per-stripe staggered longitudinal glide on wake & unlock (silk threads settling!)
            val idxNorm = i.toFloat() / (count - 1).toFloat()
            val localWake = smoothstep(((wake - idxNorm * 0.22f) / 0.78f).coerceIn(0f, 1f))
            val wakeSlide = (1f - localWake) * (if (isFront) -1f else 1f) * (halfLen * 0.14f) * (0.4f + idxNorm)
            val unlockSlide = unlock * (if (i % 2 == 0) 1f else -1f) * (bandTotalW * 0.045f)

            val top = -halfTotal + i * stripeH - 0.75f
            val bottom = top + stripeH + 1.5f
            val baseCol = stripeColors[i]
            val r = (Color.red(baseCol) * brightnessMul).roundToInt().coerceIn(0, 255)
            val g = (Color.green(baseCol) * brightnessMul).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(baseCol) * brightnessMul).roundToInt().coerceIn(0, 255)

            stripePaint.color = Color.rgb(r, g, b)
            canvas.drawRect(-halfLen + wakeSlide + unlockSlide, top, halfLen + wakeSlide + unlockSlide, bottom, stripePaint)
        }

        // Subtle cylindrical silk-ribbon specular gradient across the full 11-stripe ribbon width
        val sheenAlpha = (brightnessMul * 44f).roundToInt().coerceIn(0, 56)
        val shadeAlpha = (brightnessMul * 58f).roundToInt().coerceIn(0, 72)
        sheenPaint.shader = LinearGradient(
            0f, -halfTotal, 0f, halfTotal,
            intArrayOf(
                Color.argb(shadeAlpha, 0, 0, 0),
                Color.argb(sheenAlpha, 255, 255, 255),
                Color.argb(0, 255, 255, 255),
                Color.argb((shadeAlpha * 0.85f).roundToInt(), 0, 0, 0),
            ),
            floatArrayOf(0.0f, 0.22f, 0.60f, 1.0f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(-halfLen, -halfTotal, halfLen, halfTotal, sheenPaint)
        sheenPaint.shader = null

        canvas.restore()
    }

    private fun drawCrossingShadow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        angleDeg: Float,
        ribbonLen: Float,
        bandTotalW: Float,
        alpha: Float,
    ) {
        if (alpha <= 0.01f) return
        val halfTotal = bandTotalW * 0.5f
        val halfLen = ribbonLen * 0.5f
        val shadowSpan = bandTotalW * 0.26f
        val aMax = (alpha * 215f).roundToInt().coerceIn(0, 230)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angleDeg)

        // Upper edge drop-shadow onto the back ribbon
        shadowPaint.shader = LinearGradient(
            0f, -halfTotal - shadowSpan, 0f, -halfTotal + 6f,
            intArrayOf(Color.TRANSPARENT, Color.argb(aMax, 0, 0, 0)),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(-halfLen, -halfTotal - shadowSpan, halfLen, -halfTotal + 6f, shadowPaint)

        // Lower edge subtle ambient occlusion shadow
        shadowPaint.shader = LinearGradient(
            0f, halfTotal - 6f, 0f, halfTotal + shadowSpan * 0.7f,
            intArrayOf(Color.argb((aMax * 0.72f).roundToInt(), 0, 0, 0), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(-halfLen, halfTotal - 6f, halfLen, halfTotal + shadowSpan * 0.7f, shadowPaint)
        shadowPaint.shader = null
        canvas.restore()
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

    companion object {
        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
        private fun smoothstep(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        fun renderThumbnailBitmap(
            width: Int = 180,
            height: Int = 390,
        ): Bitmap {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val scene = PrideWovenRibbonScene()
            try {
                scene.setGyroEnabled(false)
                scene.onStateTransition(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
                val snap = PosterRenderSnapshot(
                    state = PosterState.LOCKED,
                    appearance = PosterAppearance.DARK,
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
