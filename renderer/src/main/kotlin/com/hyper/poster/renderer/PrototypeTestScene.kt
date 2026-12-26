package com.hyper.poster.renderer

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

interface PosterScene {
    fun onStateTransition(state: PosterState, appearance: PosterAppearance, immediate: Boolean) {}
    fun onScrubUnlockRatio(ratio: Float, appearance: PosterAppearance, dtSec: Float) {}
    fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {}
    fun setGyroEnabled(enabled: Boolean) {}
    fun setAodDimAmount(dimAmount: Float) {}
    /** Pre-decodes image assets off the render thread to avoid first-frame wake hitches. */
    fun preloadAssets() {}
    /** Returns false when foreground surface has nothing to draw, skipping redundant GPU passes. */
    fun hasForegroundContent(snapshot: PosterRenderSnapshot): Boolean = true
    /** Returns true while geometric state-transition springs still have noticeable motion. */
    fun hasSignificantTransitionMotion(): Boolean = false
    /** Advances internal scene animations (e.g. CAML springs & keyframes). Returns true if another frame is needed. */
    fun step(dtSec: Float): Boolean = false
    fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot)
    fun drawForeground(
        canvas: Canvas,
        width: Int,
        height: Int,
        snapshot: PosterRenderSnapshot,
        clearCanvas: Boolean = true,
    )
    fun dispose() {}
}

/**
 * Stage 1 channel verification scene.
 *
 * Renders a synchronized geometric peak + orbital ring system split across two surfaces:
 *  - Background surface (WallpaperService, below lockscreen clock): sky gradient, orbital rings,
 *    lower mountain body, and compact telemetry HUD.
 *  - Foreground surface (SystemUI keyguard_foreground_layer, ABOVE lockscreen clock): upper
 *    crystalline peak crest that overlaps the bottom portion of the lockscreen clock in exact
 *    lockstep with the background layer so zero-tear sync and depth occlusion are immediately visible.
 */
class PrototypeTestScene : PosterScene {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val peakFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val peakStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val peakPath = Path()
    private val crestPath = Path()
    private val hudRect = RectF()
    private val dimPaint = Paint()

    @Volatile
    private var gyroPitch: Float = 0f

    @Volatile
    private var gyroRoll: Float = 0f

    @Volatile
    private var aodDimAmount: Float = 0f

    override fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {
        gyroPitch = pitchNormalized.coerceIn(-1f, 1f)
        gyroRoll = rollNormalized.coerceIn(-1f, 1f)
    }

    override fun setAodDimAmount(dimAmount: Float) {
        aodDimAmount = dimAmount.coerceIn(0f, 0.85f)
    }

    private data class SceneMetrics(
        val cx: Float,
        val peakApexY: Float,
        val peakBaseY: Float,
        val peakHalfWidth: Float,
        val ringCenterY: Float,
        val ringRadius: Float,
        val aodFactor: Float,   // 1 at SLEEP (-1), 0 at LOCKED (0) and UNLOCK (+1)
        val homeFactor: Float,  // 0 at SLEEP/LOCKED, 1 at UNLOCK (+1)
        val fgAlpha: Float,     // Foreground crest opacity (fades out cleanly on unlock)
    )

    private fun computeMetrics(width: Int, height: Int, s: PosterRenderSnapshot): SceneMetrics {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val stage = s.stageValue.coerceIn(-1.2f, 1.2f)
        val aodFactor = (-stage).coerceIn(0f, 1f)
        val homeFactor = stage.coerceIn(0f, 1f)

        val awakeFactor = 1f - aodFactor
        val parallaxX = gyroRoll * w * 0.025f * awakeFactor
        val parallaxY = gyroPitch * h * 0.015f * awakeFactor
        val cx = w * 0.5f + parallaxX

        // Peak apex sits right across the lower portion of HyperOS's lockscreen clock (~22.5% height)
        // in LOCKED state, descends gently in AOD (~30.5%), and smoothly opens upward on UNLOCK.
        val apexRatio = lerp(lerp(0.225f, 0.305f, aodFactor), 0.175f, homeFactor)
        val peakApexY = h * apexRatio + parallaxY
        val peakBaseY = h * lerp(lerp(0.68f, 0.72f, aodFactor), 0.76f, homeFactor) + parallaxY
        val peakHalfWidth = w * lerp(lerp(0.46f, 0.36f, aodFactor), 0.56f, homeFactor)

        val ringCenterY = h * lerp(lerp(0.41f, 0.46f, aodFactor), 0.37f, homeFactor) - parallaxY * 0.6f
        val ringRadius = w * lerp(lerp(0.34f, 0.25f, aodFactor), 0.42f, homeFactor)

        // Foreground crest stays vivid on LOCKED, dims gracefully in AOD, and fades out cleanly
        // as unlock progresses past 0.85 so it never lingers over home screen icons.
        val fgAlpha = ((1f - homeFactor * 1.15f).coerceIn(0f, 1f)) *
            lerp(1f, 0.42f, aodFactor) *
            s.fgOverlayAlpha.coerceIn(0f, 1f)

        return SceneMetrics(
            cx = cx,
            peakApexY = peakApexY,
            peakBaseY = peakBaseY,
            peakHalfWidth = peakHalfWidth,
            ringCenterY = ringCenterY,
            ringRadius = ringRadius,
            aodFactor = aodFactor,
            homeFactor = homeFactor,
            fgAlpha = fgAlpha,
        )
    }

    override fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot) {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = computeMetrics(width, height, snapshot)
        val isDark = snapshot.appearance == PosterAppearance.DARK

        // 1. Dynamic sky backdrop across SLEEP -> LOCKED -> UNLOCK
        val sleepTop = Color.rgb(3, 5, 10)
        val sleepBot = Color.rgb(6, 10, 20)
        val lockTop = if (isDark) Color.rgb(15, 22, 54) else Color.rgb(52, 92, 186)
        val lockBot = if (isDark) Color.rgb(42, 24, 78) else Color.rgb(120, 168, 232)
        val homeTop = if (isDark) Color.rgb(10, 44, 62) else Color.rgb(44, 148, 178)
        val homeBot = if (isDark) Color.rgb(16, 84, 92) else Color.rgb(148, 214, 212)

        val topColor = lerpColor(lerpColor(lockTop, sleepTop, m.aodFactor), homeTop, m.homeFactor)
        val botColor = lerpColor(lerpColor(lockBot, sleepBot, m.aodFactor), homeBot, m.homeFactor)

        bgPaint.shader = LinearGradient(0f, 0f, 0f, h, topColor, botColor, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        bgPaint.shader = null

        // 2. Ambient aurora radial glow behind peak
        val glowAlpha = (lerp(lerp(180f, 70f, m.aodFactor), 210f, m.homeFactor)).toInt().coerceIn(0, 255)
        val glowCore = if (m.homeFactor > 0.35f) {
            Color.argb(glowAlpha, 72, 235, 220)
        } else {
            Color.argb(glowAlpha, 126, 140, 255)
        }
        glowPaint.shader = RadialGradient(
            m.cx,
            m.ringCenterY,
            m.ringRadius * 1.45f,
            intArrayOf(glowCore, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(m.cx, m.ringCenterY, m.ringRadius * 1.45f, glowPaint)
        glowPaint.shader = null

        // 3. Concentric orbital rings reacting continuously to stageValue
        val ringAlpha = lerp(lerp(145f, 55f, m.aodFactor), 115f, m.homeFactor).toInt().coerceIn(0, 255)
        ringPaint.strokeWidth = w * 0.0045f
        for (i in 0..2) {
            val r = m.ringRadius * (0.72f + i * 0.28f)
            ringPaint.color = Color.argb((ringAlpha * (1f - i * 0.24f)).toInt(), 215, 232, 255)
            canvas.drawCircle(m.cx, m.ringCenterY, r, ringPaint)
        }

        // Orbiting progress marker dot (visualizes 1:1 unlockRatio sweep cleanly)
        val angleRad = (-PI / 2.0 + snapshot.stageValue.toDouble() * PI * 0.75)
        val dotX = m.cx + (cos(angleRad) * m.ringRadius).toFloat()
        val dotY = m.ringCenterY + (sin(angleRad) * m.ringRadius).toFloat()
        glowPaint.color = Color.argb(lerp(235f, 110f, m.aodFactor).toInt(), 255, 255, 255)
        canvas.drawCircle(dotX, dotY, w * 0.014f, glowPaint)

        // 4. Full crystalline mountain body (behind clock; foreground draws matching crest on top!)
        buildPeakPath(peakPath, m.cx, m.peakApexY, m.peakBaseY, m.peakHalfWidth)
        val peakTopColor = lerpColor(
            if (isDark) Color.rgb(66, 86, 168) else Color.rgb(92, 130, 214),
            Color.rgb(20, 28, 52),
            m.aodFactor,
        )
        val peakBotColor = lerpColor(
            if (isDark) Color.rgb(16, 20, 44) else Color.rgb(36, 56, 114),
            Color.rgb(5, 8, 16),
            m.aodFactor,
        )
        peakFillPaint.shader = LinearGradient(
            m.cx,
            m.peakApexY,
            m.cx,
            m.peakBaseY,
            peakTopColor,
            peakBotColor,
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(peakPath, peakFillPaint)
        peakFillPaint.shader = null

        peakStrokePaint.strokeWidth = w * 0.005f
        peakStrokePaint.color = Color.argb(lerp(185f, 75f, m.aodFactor).toInt(), 182, 214, 255)
        canvas.drawPath(peakPath, peakStrokePaint)

        // 5. OLED AOD dimming scrim
        if (m.aodFactor > 0.01f && aodDimAmount > 0.01f) {
            dimPaint.color = Color.argb((m.aodFactor * aodDimAmount * 255f).toInt().coerceIn(0, 220), 0, 0, 0)
            canvas.drawRect(0f, 0f, w, h, dimPaint)
        }

        // 6. Compact diagnostic HUD pill near bottom of screen (Stage 1 verification)
        if (snapshot.showTelemetryHud && m.aodFactor < 0.85f) {
            drawTelemetryHud(canvas, w, h, snapshot)
        }
    }

    override fun hasForegroundContent(snapshot: PosterRenderSnapshot): Boolean =
        snapshot.foregroundAttached && snapshot.showForegroundOverlay && snapshot.fgOverlayAlpha > 0.004f

    override fun drawForeground(
        canvas: Canvas,
        width: Int,
        height: Int,
        snapshot: PosterRenderSnapshot,
        clearCanvas: Boolean,
    ) {
        if (clearCanvas) {
            // Must clear transparent every frame so previous crest positions never leave trails.
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        }
        if (!snapshot.showForegroundOverlay || snapshot.fgOverlayAlpha <= 0.004f) return

        val m = computeMetrics(width, height, snapshot)
        if (m.fgAlpha <= 0.008f) return

        val w = width.toFloat()
        val alphaInt = (m.fgAlpha * 255f).toInt().coerceIn(0, 255)
        val isDark = snapshot.appearance == PosterAppearance.DARK

        // Draw ONLY the upper 34% crest of the exact same peak geometry so it cleanly occludes
        // the bottom half of the HyperOS lockscreen clock while leaving the top of the digits visible.
        val crestFraction = 0.34f
        val crestCutY = lerp(m.peakApexY, m.peakBaseY, crestFraction)
        val crestHalfW = m.peakHalfWidth * crestFraction

        buildPeakPath(crestPath, m.cx, m.peakApexY, crestCutY, crestHalfW)

        val crestTop = if (isDark) {
            Color.argb(alphaInt, 116, 152, 255)
        } else {
            Color.argb(alphaInt, 146, 186, 255)
        }
        val crestBot = if (isDark) {
            Color.argb((alphaInt * 0.94f).toInt(), 44, 58, 128)
        } else {
            Color.argb((alphaInt * 0.94f).toInt(), 70, 102, 184)
        }
        peakFillPaint.shader = LinearGradient(
            m.cx,
            m.peakApexY,
            m.cx,
            crestCutY,
            crestTop,
            crestBot,
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(crestPath, peakFillPaint)
        peakFillPaint.shader = null

        // Bright crystalline rim highlight on the occluding edges
        peakStrokePaint.strokeWidth = w * 0.0065f
        peakStrokePaint.color = Color.argb((alphaInt * 0.92f).toInt(), 224, 242, 255)
        canvas.drawLine(m.cx - crestHalfW, crestCutY, m.cx, m.peakApexY, peakStrokePaint)
        canvas.drawLine(m.cx, m.peakApexY, m.cx + crestHalfW, crestCutY, peakStrokePaint)

        // Subtle label inside the occluding crest confirming it is drawn on the Foreground Surface
        hudTextPaint.textSize = w * 0.026f
        hudTextPaint.color = Color.argb((alphaInt * 0.85f).toInt(), 240, 248, 255)
        canvas.drawText(
            "FG DEPTH",
            m.cx,
            lerp(m.peakApexY, crestCutY, 0.72f),
            hudTextPaint,
        )
    }

    private fun buildPeakPath(path: Path, cx: Float, apexY: Float, baseY: Float, halfW: Float) {
        path.reset()
        path.moveTo(cx, apexY)
        path.lineTo(cx + halfW, baseY)
        path.lineTo(cx - halfW, baseY)
        path.close()
    }

    private fun drawTelemetryHud(canvas: Canvas, w: Float, h: Float, s: PosterRenderSnapshot) {
        val pillW = w * 0.84f
        val pillH = h * 0.068f
        val left = (w - pillW) * 0.5f
        val top = h * 0.815f
        hudRect.set(left, top, left + pillW, top + pillH)

        hudBgPaint.color = Color.argb(130, 8, 12, 24)
        canvas.drawRoundRect(hudRect, pillH * 0.35f, pillH * 0.35f, hudBgPaint)

        val stateLabel = when (s.state) {
            PosterState.SLEEP -> "SLEEP/AOD"
            PosterState.LOCKED -> "LOCKED"
            PosterState.UNLOCK -> "UNLOCK"
        }
        val fgTag = if (s.foregroundAttached) "FG:ON" else "FG:OFF"
        val line1 = "HyperPoster · $stateLabel · $fgTag · ${s.measuredFps.toInt()}fps"
        val line2 = String.format(
            "stage=%.2f  ratio=%.2f  src=%s  aod=(%d,%d)",
            s.stageValue,
            s.rawUnlockRatio,
            s.lastSignalSource,
            s.aodOffsetX,
            s.aodOffsetY,
        )

        hudTextPaint.textSize = w * 0.031f
        hudTextPaint.color = Color.argb(240, 240, 246, 255)
        canvas.drawText(line1, w * 0.5f, top + pillH * 0.42f, hudTextPaint)

        hudTextPaint.textSize = w * 0.025f
        hudTextPaint.color = Color.argb(200, 180, 206, 240)
        canvas.drawText(line2, w * 0.5f, top + pillH * 0.78f, hudTextPaint)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun lerpColor(c0: Int, c1: Int, t: Float): Int {
        val clamped = t.coerceIn(0f, 1f)
        val a = lerp(Color.alpha(c0).toFloat(), Color.alpha(c1).toFloat(), clamped).toInt()
        val r = lerp(Color.red(c0).toFloat(), Color.red(c1).toFloat(), clamped).toInt()
        val g = lerp(Color.green(c0).toFloat(), Color.green(c1).toFloat(), clamped).toInt()
        val b = lerp(Color.blue(c0).toFloat(), Color.blue(c1).toFloat(), clamped).toInt()
        return Color.argb(a, r, g, b)
    }
}
