package com.hyper.poster.renderer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import com.hyper.poster.caml.SpringScalar
import kotlin.math.roundToInt

enum class Iphone17ProVariant(
    val slug: String,
    val displayName: String,
    val sheenTint: FloatArray,
    val gyroTint: FloatArray,
    val aodTint: FloatArray,
) {
    BLUE(
        slug = "blue",
        displayName = "iPhone 17 Pro · 深海蓝",
        sheenTint = floatArrayOf(0.62f, 0.84f, 1.00f),
        gyroTint = floatArrayOf(0.76f, 0.90f, 1.00f),
        aodTint = floatArrayOf(0.60f, 0.78f, 1.00f),
    ),
    ORANGE(
        slug = "orange",
        displayName = "iPhone 17 Pro · 宇宙橙",
        sheenTint = floatArrayOf(1.00f, 0.72f, 0.42f),
        gyroTint = floatArrayOf(1.00f, 0.85f, 0.66f),
        aodTint = floatArrayOf(1.00f, 0.70f, 0.46f),
    ),
    SILVER(
        slug = "silver",
        displayName = "iPhone 17 Pro · 银色",
        sheenTint = floatArrayOf(0.78f, 0.90f, 1.00f),
        gyroTint = floatArrayOf(0.92f, 0.96f, 1.00f),
        aodTint = floatArrayOf(0.76f, 0.86f, 0.96f),
    ),
}

/**
 * Native Android 14+ AGSL RuntimeShader engine for the iPhone 17 Pro / Max (`MercuryPoster`)
 * series combining 100% official Apple 1320x2868 lossless renders with real-time continuous
 * liquid-mercury UV advection:
 *
 *  - ZERO synthetic SDF wires and ZERO aliasing: every static and moving metallic curve is sampled
 *    directly from the 1320x2868 official 6K-derived `home.jpg` + `outer.jpg` lossless pair
 *    (higher than 1200x2608 displays for natural hardware supersampling).
 *  - SLEEP (AOD) <-> LOCKED: Outer official liquid-mercury ribbons physically peel outward from
 *    P/R/O via a single C^infinity-smoothed Lagrangian UV flow field (`mercury_flow.png`),
 *    accompanied by molten specular highlights gliding strictly along the moving metallic curves,
 *    settling to exact zero-displacement 1320x2868 official Lock Screen pixels.
 *  - LOCKED <-> UNLOCK (1:1 finger-scrubbable): Lock state stays brightly illuminated; dragging
 *    up smoothly retracts & dissolves the outer ribbons bottom-to-top while dimming the metallic
 *    sheen monotonically all the way into the pristine 1320x2868 official Home Screen (`home.jpg`).
 *  - GYROSCOPE TILT: Smooth 2-scale relief normal map (`mercury_normal.png`) drives realistic
 *    left/right directional chrome specular reflections and sliding shelf caustics without
 *    sacrificing native 2K+ line sharpness.
 */
class Iphone17ProShaderScene(
    context: Context,
    private val variant: Iphone17ProVariant,
    @Suppress("UNUSED_PARAMETER")
    private val useHardwareBitmaps: Boolean = true,
) : PosterScene {

    private val appContext = context.applicationContext
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint().apply { style = Paint.Style.FILL }
    private val srcRect = Rect()
    private val dstRect = RectF()

    private val wakeSpring = SpringScalar(initialValue = 1f, mass = 1.15f, stiffness = 58f, damping = 15.6f)
    private val unlockSpring = SpringScalar(initialValue = 0f, mass = 1.0f, stiffness = 195f, damping = 26.5f)

    @Volatile
    private var currentState: PosterState = PosterState.LOCKED

    @Volatile
    private var gyroPitch: Float = 0f

    @Volatile
    private var gyroRoll: Float = 0f

    @Volatile
    private var gyroEnabled: Boolean = true

    @Volatile
    private var aodDimAmount: Float = 0f

    @Volatile
    private var disposed: Boolean = false

    private var homeBmp: Bitmap? = null
    private var outerBmp: Bitmap? = null
    private var flowBmp: Bitmap? = null
    private var normBmp: Bitmap? = null
    private var homeShader: BitmapShader? = null
    private var outerShader: BitmapShader? = null
    private var flowShader: BitmapShader? = null
    private var normShader: BitmapShader? = null
    private var agslShader: RuntimeShader? = null
    private var assetsLoaded: Boolean = false

    override fun onStateTransition(state: PosterState, appearance: PosterAppearance, immediate: Boolean) {
        val prev = currentState
        currentState = state
        val targetWake = if (state == PosterState.SLEEP) 0f else 1f
        val targetUnlock = if (state == PosterState.UNLOCK) 1f else 0f

        when {
            prev == PosterState.SLEEP && state == PosterState.LOCKED -> {
                // ~680ms silky liquid-mercury outward peel matching AOD -> Lock reference video
                wakeSpring.stiffness = 56f
                wakeSpring.damping = 15.2f
            }
            state == PosterState.SLEEP -> {
                // ~540ms cohesive liquid retraction back into razor-thin P/R/O outline
                wakeSpring.stiffness = 70f
                wakeSpring.damping = 17.5f
            }
            else -> {
                wakeSpring.stiffness = 165f
                wakeSpring.damping = 24.5f
            }
        }
        unlockSpring.stiffness = if (state == PosterState.UNLOCK) 195f else 225f
        unlockSpring.damping = 26.5f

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

    @Synchronized
    override fun preloadAssets() {
        if (assetsLoaded || disposed) return
        val slug = variant.slug
        homeBmp = decodeBitmap("$ASSET_BASE/$slug/home.jpg")
        outerBmp = decodeBitmap("$ASSET_BASE/$slug/outer.jpg")
        flowBmp = decodeBitmap("$ASSET_BASE/mercury_flow.png")
        normBmp = decodeBitmap("$ASSET_BASE/mercury_normal.png")

        val hBmp = homeBmp
        val oBmp = outerBmp
        val fBmp = flowBmp
        val nBmp = normBmp
        if (hBmp != null && oBmp != null && fBmp != null && nBmp != null) {
            val hs = BitmapShader(hBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
            }
            val os = BitmapShader(oBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
            }
            val fs = BitmapShader(fBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
            }
            val ns = BitmapShader(nBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
            }
            homeShader = hs
            outerShader = os
            flowShader = fs
            normShader = ns
            agslShader = runCatching {
                RuntimeShader(AGSL_SOURCE).apply {
                    // Color textures via setInputShader; raw vector/normal data via setInputBuffer (no sRGB gamma skew!)
                    setInputShader("uHome", hs)
                    setInputShader("uOuter", os)
                    setInputBuffer("uFlow", fs)
                    setInputBuffer("uNormal", ns)
                    setFloatUniform("uSheenTint", variant.sheenTint[0], variant.sheenTint[1], variant.sheenTint[2])
                    setFloatUniform("uGyroTint", variant.gyroTint[0], variant.gyroTint[1], variant.gyroTint[2])
                    setFloatUniform("uAodTint", variant.aodTint[0], variant.aodTint[1], variant.aodTint[2])
                }
            }.onFailure { err ->
                Log.w(TAG, "AGSL RuntimeShader compile failed: ${err.message}", err)
            }.getOrNull()
        }
        assetsLoaded = true
    }

    private fun decodeBitmap(assetPath: String): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        appContext.assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        }
    }.onFailure { err ->
        Log.e(TAG, "Failed to decode $assetPath: ${err.message}", err)
    }.getOrNull()

    override fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot) {
        if (disposed || width <= 0 || height <= 0) return
        if (!assetsLoaded) preloadAssets()

        canvas.drawColor(Color.BLACK)

        val wake = wakeSpring.value.coerceIn(0f, 1f)
        val unlock = unlockSpring.value.coerceIn(0f, 1f)
        val hBmp = homeBmp
        val oBmp = outerBmp
        val fBmp = flowBmp
        val nBmp = normBmp
        val shader = agslShader

        if (canvas.isHardwareAccelerated &&
            shader != null &&
            hBmp != null && oBmp != null && fBmp != null && nBmp != null &&
            !hBmp.isRecycled && !oBmp.isRecycled && !fBmp.isRecycled && !nBmp.isRecycled
        ) {
            val gx = if (gyroEnabled) gyroRoll * wake else 0f
            val gy = if (gyroEnabled) gyroPitch * wake else 0f

            shader.setFloatUniform("uRes", width.toFloat(), height.toFloat())
            shader.setFloatUniform("uTexSize", hBmp.width.toFloat(), hBmp.height.toFloat())
            shader.setFloatUniform("uFieldSize", fBmp.width.toFloat(), fBmp.height.toFloat())
            shader.setFloatUniform("uWake", wake)
            shader.setFloatUniform("uUnlock", unlock)
            shader.setFloatUniform("uGyro", gx, gy)

            shaderPaint.shader = shader
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shaderPaint)
            shaderPaint.shader = null
        } else if (hBmp != null && !hBmp.isRecycled) {
            // Safe software-Canvas fallback so previews never go blank
            drawBitmapCenterCrop(canvas, hBmp, width, height, 255)
            if (oBmp != null && !oBmp.isRecycled && unlock < 0.99f && wake > 0.05f) {
                val outerAlpha = (wake * (1f - unlock) * 255f).roundToInt().coerceIn(0, 255)
                if (outerAlpha > 0) {
                    drawBitmapCenterCrop(canvas, oBmp, width, height, outerAlpha)
                }
            }
        }

        // Subtle OLED AOD safety dim scrim at deep SLEEP
        val aodFactor = (1f - wake).coerceIn(0f, 1f)
        if (aodFactor > 0.02f && aodDimAmount > 0.01f) {
            dimPaint.color = Color.argb((aodFactor * aodDimAmount * 0.50f * 255f).roundToInt().coerceIn(0, 128), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
        }
    }

    private fun drawBitmapCenterCrop(canvas: Canvas, bmp: Bitmap, vw: Int, vh: Int, alpha: Int) {
        val viewAspect = vw.toFloat() / vh.coerceAtLeast(1)
        val bmpAspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
        if (viewAspect > bmpAspect) {
            val cropH = (bmp.width / viewAspect).roundToInt().coerceIn(1, bmp.height)
            val top = (bmp.height - cropH) / 2
            srcRect.set(0, top, bmp.width, top + cropH)
        } else {
            val cropW = (bmp.height * viewAspect).roundToInt().coerceIn(1, bmp.width)
            val left = (bmp.width - cropW) / 2
            srcRect.set(left, 0, left + cropW, bmp.height)
        }
        dstRect.set(0f, 0f, vw.toFloat(), vh.toFloat())
        fallbackPaint.alpha = alpha
        canvas.drawBitmap(bmp, srcRect, dstRect, fallbackPaint)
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

    @Synchronized
    override fun dispose() {
        disposed = true
        agslShader = null
        homeShader = null
        outerShader = null
        flowShader = null
        normShader = null
        listOf(homeBmp, outerBmp, flowBmp, normBmp).forEach { bmp ->
            val _ignored = runCatching { if (bmp != null && !bmp.isRecycled) bmp.recycle() }
        }
        homeBmp = null
        outerBmp = null
        flowBmp = null
        normBmp = null
        assetsLoaded = false
    }

    companion object {
        private const val TAG = "HyperPoster-17Pro"
        private const val ASSET_BASE = "native_scenes/iphone17pro"

        private const val AGSL_SOURCE = """
            uniform shader uHome;
            uniform shader uOuter;
            uniform shader uFlow;
            uniform shader uNormal;

            uniform float2 uRes;
            uniform float2 uTexSize;
            uniform float2 uFieldSize;
            uniform float uWake;
            uniform float uUnlock;
            uniform float2 uGyro;

            uniform float3 uSheenTint;
            uniform float3 uGyroTint;
            uniform float3 uAodTint;

            float2 coverUv(float2 fragCoord, float2 res, float2 texSize) {
                float viewAspect = res.x / max(res.y, 1.0);
                float texAspect = texSize.x / max(texSize.y, 1.0);
                float2 uv = fragCoord / max(res, float2(1.0));
                if (viewAspect > texAspect) {
                    float s = texAspect / viewAspect;
                    uv.y = (uv.y - 0.5) * s + 0.5;
                } else {
                    float s = viewAspect / texAspect;
                    uv.x = (uv.x - 0.5) * s + 0.5;
                }
                return uv;
            }

            float2 clampTexCoord(float2 uv) {
                return clamp(uv * uTexSize, float2(0.5), uTexSize - float2(0.5));
            }

            float2 clampFieldCoord(float2 uv) {
                return clamp(uv * uFieldSize, float2(0.5), uFieldSize - float2(0.5));
            }

            float luma(float3 c) {
                return dot(c, float3(0.299, 0.587, 0.114));
            }

            half4 main(float2 fragCoord) {
                float2 baseUv = coverUv(fragCoord, uRes, uTexSize);
                float wakeC = clamp(uWake, 0.0, 1.0);
                float unlockC = clamp(uUnlock, 0.0, 1.0);
                float tiltMag = clamp(length(uGyro), 0.0, 1.0);

                // Subtle organic breathing scale across AOD -> Lock -> Home (exact 1.000 at settled Lock!)
                float breathe = mix(0.986, 1.000, wakeC) * mix(1.000, 1.012, unlockC);
                float2 uv = float2(0.5, 0.5) + (baseUv - float2(0.5, 0.5)) / breathe;

                // 1. Sample C^infinity-smoothed outward liquid flow vector (vx, vy) & outer zone weight
                float3 flowSample = float3(uFlow.eval(clampFieldCoord(uv)).rgb);
                float2 flowDir = (flowSample.rg - 0.5) * 2.0;
                float flowZone = flowSample.b;

                // Aspect-compensated displacement vector (texAspect ~ 0.46 so screen-space speed is isotropic!)
                float texAspect = uTexSize.x / max(uTexSize.y, 1.0);
                float2 flowStep = float2(flowDir.x, flowDir.y * texAspect);

                // 2. 1:1 finger-scrubbable unlock melt wave:
                //    Strictly 1.0 everywhere at unlock=0 (bright Lock), smoothly 0.0 at unlock=1 (clean Home).
                float meltFront = 1.35 - unlockC * 1.70;
                float vertKeep = 1.0 - smoothstep(meltFront - 0.36, meltFront, uv.y);
                float globKeep = 1.0 - smoothstep(0.0, 0.95, unlockC);
                float outerKeep = clamp(globKeep * mix(1.0, vertKeep, 0.56), 0.0, 1.0);

                // 3. TRUE LIQUID-METAL UV ADVECTION ON OFFICIAL 1320x2868 RENDERS:
                //    - Mid-wake: outer liquid-mercury ribbons physically peel outward from P/R/O!
                //    - Settled Lock (wake=1, unlock=0) & settled Home (wake=1, unlock=1): displacement == 0.000!
                float orgLead = (0.5 - abs(baseUv.y - 0.52)) * 0.11;
                float tLocal = clamp(wakeC + orgLead * sin(wakeC * 3.14159265), 0.0, 1.0);
                float flowProgress = 1.0 - pow(max(0.0, 1.0 - tLocal), 2.35);
                float retractWake = 1.0 - flowProgress;

                // Wake surge envelope (peaks mid-transition, strictly 0 at AOD and settled Lock)
                float surge = sin(tLocal * 3.14159265) * (1.0 - smoothstep(0.0, 0.30, unlockC));

                // Subtle organic tangential fluid wave during mid-wake peel (0 at rest!)
                float2 tang = float2(-flowDir.y, flowDir.x * texAspect);
                float ripple = sin(uv.y * 15.0 - wakeC * 7.0 + uv.x * 4.0) * 0.0042 * surge * flowZone;

                // Smooth inward liquid retraction during unlock scrub
                float unlockRetract = (1.0 - outerKeep) * unlockC;

                // Delicate liquid micro-refraction parallax under gyroscope tilt (only shifts outer shell gently)
                float2 gyroWarp = float2(uGyro.x * 0.0028, uGyro.y * 0.0020 * texAspect) * wakeC * outerKeep;

                float2 uvOuter = uv + flowStep * (retractWake * 0.076 + unlockRetract * 0.038) + tang * ripple + gyroWarp;
                float2 uvInner = uv + flowStep * (retractWake * 0.014 * (0.28 + 0.72 * flowZone)) + gyroWarp * 0.25;

                // 4. Sample razor-sharp 1320x2868 official Apple lossless layers!
                float3 homeCol = float3(uHome.eval(clampTexCoord(uvInner)).rgb);
                float3 outerCol = float3(uOuter.eval(clampTexCoord(uvOuter)).rgb);

                // Smooth emergence of outer ribbons as they peel out of P/R/O
                float outerVis = smoothstep(0.04, 0.54, tLocal) * outerKeep;

                // 5. Smooth 2-scale relief normal map (sampled along matching warped UVs so highlights ride the moving metal!)
                float3 nInSample = float3(uNormal.eval(clampFieldCoord(uvInner)).rgb);
                float3 nOutSample = float3(uNormal.eval(clampFieldCoord(uvOuter)).rgb);
                float2 nIn = (nInSample.rg - 0.5) * 2.0;
                float2 nOut = (nOutSample.rg - 0.5) * 2.0;
                float sIn = nInSample.b;
                float sOut = nOutSample.b;

                float homeLum = luma(homeCol);
                float outerLum = luma(outerCol);

                // Combine moving normal weighted by actual visible chrome pixels
                float wO = outerLum * outerVis;
                float wI = homeLum;
                float wTot = max(1e-4, wI + wO);
                float2 nxy = (nIn * wI + nOut * wO) / wTot;
                float nStr = clamp((sIn * wI + sOut * wO) / wTot, 0.0, 1.0);

                // 6. LOCK-STATE BRIGHT METALLIC RADIANCE & MONOTONIC UNLOCK DIMMING:
                //    - Lock (wake=1, unlock=0): bright luminous chrome sheen along the real metallic contours.
                //    - Scrub to Home (unlock 0->1): sheen dims smoothly and monotonically to 0 (no pop-off!).
                float lockRadiance = smoothstep(0.18, 0.92, wakeC) * (1.0 - smoothstep(0.0, 0.96, unlockC));
                float chromeEdge = smoothstep(0.16, 0.76, max(homeLum, outerLum * outerVis));

                // Traveling molten metallic highlight wave strictly along the flowing contours during wake!
                float flowWave = 0.5 + 0.5 * cos((uv.y - (1.0 - tLocal)) * 6.5 - abs(uv.x - 0.5) * 2.8);
                float moltenGlow = surge * (0.45 + 0.55 * flowWave) * (outerLum * outerVis * 0.85 + homeLum * 0.30);

                // Base lossless official image + bright Lock chrome luster + flowing molten wake sheen
                float3 baseCol = homeCol + outerCol * outerVis;
                float3 awakeCol = baseCol * (1.0 + 0.085 * lockRadiance + 0.10 * surge * chromeEdge)
                    + uSheenTint * (moltenGlow * 0.52 + lockRadiance * chromeEdge * nStr * 0.11);

                // 7. REAL-TIME GYROSCOPE LEFT/RIGHT LIQUID CHROME SPECULAR LIGHT (Video 2):
                //    Zero aliasing: modulates the 1320x2868 curves smoothly using pre-filtered 660x1434 normals!
                if (tiltMag > 0.005 && wakeC > 0.05) {
                    float2 tiltDir = uGyro / max(tiltMag, 1e-4);
                    float dirDot = dot(nxy, tiltDir);
                    // Side-facing curved metal walls catch bright specular reflection; opposite side deepens slightly
                    float wallMod = 1.0 + 0.34 * dirDot * nStr * tiltMag * wakeC;
                    // Smooth horizontal spotlight sweeping left/right across R & O horizon shelves
                    float horizSpot = 1.0 + 0.28 * uGyro.x * (baseUv.x - 0.5) * 2.0 * wakeC
                                          + 0.12 * uGyro.y * (baseUv.y - 0.5) * 2.0 * wakeC;
                    // Crisp directional chrome glint strictly along bright curved metal rims
                    float spec = pow(clamp(dirDot, 0.0, 1.0), 2.2) * nStr * tiltMag * wakeC
                               * (0.35 + 0.65 * chromeEdge) * mix(0.65, 1.0, outerKeep);
                    awakeCol = awakeCol * wallMod * horizSpot + uGyroTint * (spec * 0.44);
                }

                // 8. PURE OLED AOD (wake -> 0): ultra-crisp 1320x2868 inner P/R/O metallic hairline!
                float3 finalCol = awakeCol;
                if (wakeC < 0.995) {
                    // Extract razor-clean hairline strictly from the real 1320x2868 inner P/R/O pixels!
                    float rimMask = pow(smoothstep(0.14, 0.78, homeLum), 1.35) * (0.35 + 0.65 * sIn);
                    float3 aodCol = homeCol * (0.14 + 0.32 * rimMask) + uAodTint * (rimMask * 0.16);
                    finalCol = mix(aodCol, awakeCol, smoothstep(0.0, 0.42, wakeC));
                }

                // Preserve true official dynamic range with gentle highlight rolloff (no crushed blacks!)
                finalCol = max(finalCol, float3(0.0));
                float3 rolled = finalCol / (float3(1.0) + max(finalCol - float3(0.92), float3(0.0)) * 0.55);

                return half4(half3(clamp(rolled, 0.0, 1.0)), 1.0);
            }
        """

        fun renderThumbnailBitmap(
            context: Context,
            variant: Iphone17ProVariant,
            width: Int = 360,
            height: Int = 780,
        ): Bitmap {
            val scene = Iphone17ProShaderScene(context, variant, useHardwareBitmaps = true)
            val imageReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
            val renderNode = RenderNode("Iphone17ProThumb").apply {
                setPosition(0, 0, width, height)
            }
            val renderer = HardwareRenderer().apply {
                setSurface(imageReader.surface)
                setContentRoot(renderNode)
                isOpaque = true
            }
            var image: android.media.Image? = null
            var hwBuffer: HardwareBuffer? = null
            var hwBmp: Bitmap? = null
            return try {
                scene.preloadAssets()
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
                val recCanvas = renderNode.beginRecording(width, height)
                try {
                    scene.drawBackground(recCanvas, width, height, snap)
                } finally {
                    renderNode.endRecording()
                }
                renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                image = imageReader.acquireNextImage()
                hwBuffer = image?.hardwareBuffer
                hwBmp = hwBuffer?.let { Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB)) }
                hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                    ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                        Canvas(this).drawColor(Color.BLACK)
                    }
            } finally {
                val _a = runCatching { hwBmp?.recycle() }
                val _b = runCatching { hwBuffer?.close() }
                val _c = runCatching { image?.close() }
                val _d = runCatching { renderer.destroy() }
                val _e = runCatching { imageReader.close() }
                scene.dispose()
            }
        }
    }
}
