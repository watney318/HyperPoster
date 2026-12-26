package com.hyper.poster.renderer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.Log
import com.hyper.poster.caml.CaFilterSpec
import com.hyper.poster.caml.CaLayerNode
import com.hyper.poster.caml.CaPackage
import com.hyper.poster.caml.CaPackageRuntime
import com.hyper.poster.caml.PosterAppearance
import com.hyper.poster.caml.PosterBundle
import com.hyper.poster.caml.PosterRenderSnapshot
import com.hyper.poster.caml.PosterState
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Skia Canvas renderer for native iOS `.tendies` / `.ca` [PosterBundle]s.
 *
 * Stage 3 full feature set:
 *  - PNG / JPEG / WebP / HEIC decoding via ImageDecoder
 *  - CALayer, CATextLayer, CAGradientLayer, CAShapeLayer (SVG path + strokeStart/End),
 *    CAEmitterLayer (live particle pool with SLEEP freeze), CAReplicatorLayer
 *  - CATransform3D (rotation.x/y/z + m34 perspective via Camera)
 *  - CAFilter color matrix (saturation / brightness / contrast) & gaussianBlur approximation
 *  - Dual-layer clock sandwich on Lockscreen/AOD with same-VSync Home screen handover
 *  - Gyroscope parallax (ParameterizedCA wallpaperParallaxGroups + subtle dual-layer depth tilt)
 *  - Configurable OLED AOD dim overlay
 */
class CamlPosterScene(
    val bundle: PosterBundle,
    private val useHardwareBitmaps: Boolean = true,
) : PosterScene {

    private val bgRuntimes: List<CaPackageRuntime> =
        bundle.effectiveBackgroundPackages.map { CaPackageRuntime(it) }
    private val fgRuntimes: List<CaPackageRuntime> =
        bundle.effectiveFloatingPackages.map { CaPackageRuntime(it) }
    private val mirroredBgNodeIds: Map<CaPackage, Set<String>> = bundle.mirroredFloatingBgNodeIds
    private val floatingMirrorsBackground: Boolean = mirroredBgNodeIds.isNotEmpty()
    private val mirroredBgTraverseNodes: Map<CaPackage, Set<CaLayerNode>> = buildMirroredTraverseMap()

    private data class BackgroundTransform(
        val shiftX: Float,
        val shiftY: Float,
        val overscan: Float,
        val tiltXDeg: Float,
        val tiltYDeg: Float,
    )

    private val bitmapCache = ConcurrentHashMap<String, Bitmap>()
    private val missingAssets = ConcurrentHashMap.newKeySet<String>()
    private val pathCache = HashMap<String, Path>()
    private val emitterRuntimes = HashMap<String, EmitterRuntime>()
    private val blurMaskCache = HashMap<Int, BlurMaskFilter>()
    private val staticColorFilterCache = IdentityHashMap<CaLayerNode, ColorMatrixColorFilter>()
    private val staticColorFilterChecked = Collections.newSetFromMap(IdentityHashMap<CaLayerNode, Boolean>())

    private class GradientCacheEntry(
        var bw: Float,
        var bh: Float,
        var flipped: Boolean,
        var alphaByte: Int,
        var shader: Shader,
    )

    private val gradientCache = IdentityHashMap<CaLayerNode, GradientCacheEntry>()
    private val emitterBindings: List<Pair<CaPackageRuntime, CaLayerNode>> = buildList {
        val runtimes = if (floatingMirrorsBackground) bgRuntimes else bgRuntimes + fgRuntimes
        for (rt in runtimes) {
            for (layer in rt.pkg.allLayerIds.values) {
                if (layer.emitter != null) add(rt to layer)
            }
        }
    }

    private val camera3d = Camera()
    private val matrix3d = Matrix()
    private val pathMeasure = PathMeasure()
    private val trimmedPath = Path()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val dimPaint = Paint().apply { style = Paint.Style.FILL }
    private val layerCompositingPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskCompositingPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dstInXfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    private val tempRect = RectF()

    @Volatile
    private var currentAppearance: PosterAppearance = PosterAppearance.DARK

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

    private val hasNativeParallax: Boolean =
        (if (floatingMirrorsBackground) bgRuntimes else bgRuntimes + fgRuntimes)
            .any { it.pkg.parallaxGroups.isNotEmpty() }

    private fun buildMirroredTraverseMap(): Map<CaPackage, Set<CaLayerNode>> {
        if (mirroredBgNodeIds.isEmpty()) return emptyMap()
        val result = HashMap<CaPackage, Set<CaLayerNode>>()
        for ((pkg, allowedIds) in mirroredBgNodeIds) {
            val allowedNodes = Collections.newSetFromMap(IdentityHashMap<CaLayerNode, Boolean>())
            fun collect(node: CaLayerNode): Boolean {
                var matched = node.id in allowedIds
                for (child in node.sublayers) {
                    if (collect(child)) matched = true
                }
                if (matched) allowedNodes.add(node)
                return matched
            }
            collect(pkg.rootLayer)
            if (allowedNodes.isNotEmpty()) {
                result[pkg] = allowedNodes
            }
        }
        return result
    }

    init {
        onStateTransition(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
    }

    override fun onStateTransition(
        state: PosterState,
        appearance: PosterAppearance,
        immediate: Boolean,
    ) {
        currentState = state
        currentAppearance = appearance
        for (rt in bgRuntimes) rt.setState(state, appearance, immediate)
        if (!floatingMirrorsBackground) {
            for (rt in fgRuntimes) rt.setState(state, appearance, immediate)
        }
    }

    override fun onScrubUnlockRatio(ratio: Float, appearance: PosterAppearance, dtSec: Float) {
        currentAppearance = appearance
        for (rt in bgRuntimes) rt.scrubUnlockRatio(ratio, appearance, dtSec)
        if (!floatingMirrorsBackground) {
            for (rt in fgRuntimes) rt.scrubUnlockRatio(ratio, appearance, dtSec)
        }
    }

    override fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {
        gyroPitch = pitchNormalized.coerceIn(-1f, 1f)
        gyroRoll = rollNormalized.coerceIn(-1f, 1f)
        for (rt in bgRuntimes) rt.setGyroTilt(gyroPitch, gyroRoll)
        if (!floatingMirrorsBackground) {
            for (rt in fgRuntimes) rt.setGyroTilt(gyroPitch, gyroRoll)
        }
    }

    override fun setGyroEnabled(enabled: Boolean) {
        gyroEnabled = enabled
        if (!enabled) {
            setGyroTilt(0f, 0f)
        }
    }

    override fun setAodDimAmount(dimAmount: Float) {
        aodDimAmount = dimAmount.coerceIn(0f, 0.85f)
    }

    override fun step(dtSec: Float): Boolean {
        val sleeping = currentState == PosterState.SLEEP
        var needsMore = false
        for (i in 0 until bgRuntimes.size) {
            if (bgRuntimes[i].step(dtSec)) needsMore = true
        }
        if (!floatingMirrorsBackground) {
            for (i in 0 until fgRuntimes.size) {
                if (fgRuntimes[i].step(dtSec)) needsMore = true
            }
        }
        for (i in 0 until emitterBindings.size) {
            val (rt, layer) = emitterBindings[i]
            val emSpec = layer.emitter ?: continue
            val key = "${rt.pkg.name}::${layer.id}"
            val emRt = emitterRuntimes.getOrPut(key) { EmitterRuntime(emSpec) }
            val rate = rt.property(layer, "birthRate", emSpec.birthRate)
            if (emRt.step(dtSec, rate, sleeping)) {
                needsMore = true
            }
        }
        return needsMore
    }

    override fun hasForegroundContent(snapshot: PosterRenderSnapshot): Boolean =
        fgRuntimes.isNotEmpty() &&
            snapshot.foregroundAttached &&
            snapshot.showForegroundOverlay &&
            snapshot.fgOverlayAlpha > 0.004f

    override fun hasSignificantTransitionMotion(): Boolean =
        bgRuntimes.any { it.hasSignificantGeometricMotion() } ||
            (!floatingMirrorsBackground && fgRuntimes.any { it.hasSignificantGeometricMotion() })

    override fun preloadAssets() {
        val packagesToPreload = if (floatingMirrorsBackground) bgRuntimes else bgRuntimes + fgRuntimes
        for (rt in packagesToPreload) {
            if (disposed) return
            val caDir = rt.pkg.caDir
            for (layer in rt.pkg.allLayerIds.values) {
                if (disposed) return
                layer.imageSrc?.takeIf { it.isNotBlank() }?.let { loadAssetBitmap(caDir, it) }
                layer.emitter?.cells?.forEach { cell ->
                    if (disposed) return
                    cell.imageSrc?.takeIf { it.isNotBlank() }?.let { loadAssetBitmap(caDir, it) }
                }
            }
            for (st in rt.pkg.states.values) {
                for (src in st.imageOverrides.values) {
                    if (disposed) return
                    if (src.isNotBlank()) loadAssetBitmap(caDir, src)
                }
            }
        }
    }

    private fun shouldRenderForegroundOnBackground(snapshot: PosterRenderSnapshot): Boolean {
        if (fgRuntimes.isEmpty() || floatingMirrorsBackground) return false
        if (!snapshot.foregroundAttached || !snapshot.showForegroundOverlay) return true
        // Live HyperOS wallpaper must keep Floating.ca composited on the WallpaperService surface
        // even in settled LOCKED state so cross-window notification/glass blur (`BLUR_MODE_WINDOW`)
        // includes the depth foreground just like HyperOS native static/video depth.
        if (snapshot.keepForegroundOnBackground) return true
        // In-app preview renders both layers inside the same window without cross-window blur,
        // so drop the duplicate copy once split is settled.
        return !snapshot.fgSplitSettled
    }

    private fun computeBackgroundTransform(
        width: Int,
        height: Int,
        snapshot: PosterRenderSnapshot,
    ): BackgroundTransform {
        val aodFactor = (-snapshot.stageValue).coerceIn(0f, 1f)
        val awakeFactor = 1f - aodFactor
        val useFallbackParallax = gyroEnabled && !hasNativeParallax
        val bgParallaxX = when {
            !useFallbackParallax -> 0f
            bundle.hasDualLayerDepth -> -gyroRoll * width * 0.015f * awakeFactor
            else -> -gyroRoll * width * 0.024f * awakeFactor
        }
        val bgParallaxY = when {
            !useFallbackParallax -> 0f
            bundle.hasDualLayerDepth -> -gyroPitch * height * 0.010f * awakeFactor
            else -> -gyroPitch * height * 0.016f * awakeFactor
        }
        val bgOverscan = when {
            !useFallbackParallax -> 1f
            bundle.hasDualLayerDepth -> 1f + 0.04f * awakeFactor
            else -> 1f + 0.055f * awakeFactor
        }
        val singleTiltXDeg = if (useFallbackParallax && !bundle.hasDualLayerDepth) {
            gyroPitch * 2.2f * awakeFactor
        } else {
            0f
        }
        val singleTiltYDeg = if (useFallbackParallax && !bundle.hasDualLayerDepth) {
            -gyroRoll * 2.8f * awakeFactor
        } else {
            0f
        }
        return BackgroundTransform(
            shiftX = bgParallaxX,
            shiftY = bgParallaxY,
            overscan = bgOverscan,
            tiltXDeg = singleTiltXDeg,
            tiltYDeg = singleTiltYDeg,
        )
    }

    override fun drawBackground(canvas: Canvas, width: Int, height: Int, snapshot: PosterRenderSnapshot) {
        canvas.drawColor(Color.BLACK)

        val drawFgOnBg = shouldRenderForegroundOnBackground(snapshot)
        val splitFg = hasForegroundContent(snapshot) && snapshot.fgSplitSettled
        val aodFactor = (-snapshot.stageValue).coerceIn(0f, 1f)
        val awakeFactor = 1f - aodFactor
        val useFallbackParallax = gyroEnabled && !hasNativeParallax
        val bgXf = computeBackgroundTransform(width, height, snapshot)

        for (rt in bgRuntimes) {
            drawPackage(
                canvas = canvas,
                vpW = width,
                vpH = height,
                rt = rt,
                shiftX = bgXf.shiftX,
                shiftY = bgXf.shiftY,
                transparentRoot = false,
                overscan = bgXf.overscan,
                tiltXDeg = bgXf.tiltXDeg,
                tiltYDeg = bgXf.tiltYDeg,
            )
        }
        if (drawFgOnBg) {
            val fgParallaxX = if (useFallbackParallax && bundle.hasDualLayerDepth) {
                gyroRoll * width * 0.022f * awakeFactor
            } else {
                0f
            }
            val fgParallaxY = if (useFallbackParallax && bundle.hasDualLayerDepth) {
                gyroPitch * height * 0.015f * awakeFactor
            } else {
                0f
            }
            for (rt in fgRuntimes) {
                drawPackage(
                    canvas = canvas,
                    vpW = width,
                    vpH = height,
                    rt = rt,
                    shiftX = fgParallaxX,
                    shiftY = fgParallaxY,
                    transparentRoot = true,
                )
            }
        }

        // Subtle OLED AOD dimming scrim (only in SLEEP state)
        if (aodFactor > 0.01f && aodDimAmount > 0.01f) {
            dimPaint.color = Color.argb((aodFactor * aodDimAmount * 255f).roundToInt().coerceIn(0, 220), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
        }

        if (snapshot.showTelemetryHud && aodFactor < 0.85f) {
            drawMiniHud(canvas, width.toFloat(), height.toFloat(), snapshot, splitFg)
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
        if (!hasForegroundContent(snapshot)) return

        val overlayAlpha = snapshot.fgOverlayAlpha.coerceIn(0f, 1f)

        val savedLayer = if (overlayAlpha < 0.996f) {
            canvas.saveLayerAlpha(null, (overlayAlpha * 255f).roundToInt().coerceIn(0, 255))
        } else {
            canvas.save()
        }
        if (floatingMirrorsBackground) {
            // Mirror the matched cutout layers directly from Background.ca using the exact same
            // overscan & parallax transform so lockscreen clock occlusion is pixel-locked (0 px
            // divergence) even when Floating.ca's author keyframes or overscan differ.
            val bgXf = computeBackgroundTransform(width, height, snapshot)
            for (rt in bgRuntimes) {
                val allowIds = mirroredBgNodeIds[rt.pkg] ?: continue
                val traverseSet = mirroredBgTraverseNodes[rt.pkg] ?: continue
                drawPackage(
                    canvas = canvas,
                    vpW = width,
                    vpH = height,
                    rt = rt,
                    shiftX = bgXf.shiftX,
                    shiftY = bgXf.shiftY,
                    transparentRoot = true,
                    overscan = bgXf.overscan,
                    tiltXDeg = bgXf.tiltXDeg,
                    tiltYDeg = bgXf.tiltYDeg,
                    drawContentAllowIds = allowIds,
                    traverseAllowNodes = traverseSet,
                )
            }
        } else {
            val aodFactor = (-snapshot.stageValue).coerceIn(0f, 1f)
            val awakeFactor = 1f - aodFactor
            val useFallbackParallax = gyroEnabled && !hasNativeParallax
            val fgParallaxX = if (useFallbackParallax) gyroRoll * width * 0.022f * awakeFactor else 0f
            val fgParallaxY = if (useFallbackParallax) gyroPitch * height * 0.015f * awakeFactor else 0f
            for (rt in fgRuntimes) {
                drawPackage(canvas, width, height, rt, fgParallaxX, fgParallaxY, transparentRoot = true)
            }
        }
        canvas.restoreToCount(savedLayer)
    }

    override fun dispose() {
        disposed = true
        for (bmp in bitmapCache.values) {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }
        bitmapCache.clear()
        missingAssets.clear()
        pathCache.clear()
        emitterRuntimes.clear()
        blurMaskCache.clear()
        staticColorFilterCache.clear()
        staticColorFilterChecked.clear()
        gradientCache.clear()
    }

    // ------------------------------------------------------------------ Core Animation Rendering

    private fun drawPackage(
        canvas: Canvas,
        vpW: Int,
        vpH: Int,
        rt: CaPackageRuntime,
        shiftX: Float,
        shiftY: Float,
        transparentRoot: Boolean,
        overscan: Float = 1f,
        tiltXDeg: Float = 0f,
        tiltYDeg: Float = 0f,
        drawContentAllowIds: Set<String>? = null,
        traverseAllowNodes: Set<CaLayerNode>? = null,
    ) {
        val pkg = rt.pkg
        val logicalW = pkg.logicalWidth
        val logicalH = pkg.logicalHeight
        val viewW = pkg.effectiveViewportWidth
        val viewH = pkg.effectiveViewportHeight
        val scale = max(vpW.toFloat() / viewW, vpH.toFloat() / viewH) * overscan
        val tx = (vpW.toFloat() - logicalW * scale) * 0.5f + shiftX
        val ty = (vpH.toFloat() - logicalH * scale) * 0.5f + shiftY

        canvas.save()
        if (abs(tiltXDeg) > 0.01f || abs(tiltYDeg) > 0.01f) {
            val cx = vpW * 0.5f
            val cy = vpH * 0.5f
            camera3d.save()
            camera3d.setLocation(0f, 0f, -24f)
            camera3d.rotateX(tiltXDeg)
            camera3d.rotateY(tiltYDeg)
            camera3d.getMatrix(matrix3d)
            camera3d.restore()
            matrix3d.preTranslate(-cx, -cy)
            matrix3d.postTranslate(cx, cy)
            canvas.concat(matrix3d)
        }
        canvas.translate(tx, ty)
        canvas.scale(scale, scale)
        drawNode(
            canvas = canvas,
            pkg = pkg,
            rt = rt,
            node = pkg.rootLayer,
            parentH = logicalH,
            parentFlipped = false,
            isRootContainer = true,
            transparentRoot = transparentRoot,
            inheritedAlpha = 1f,
            drawContentAllowIds = drawContentAllowIds,
            traverseAllowNodes = traverseAllowNodes,
        )
        canvas.restore()
    }

    private fun drawNode(
        canvas: Canvas,
        pkg: CaPackage,
        rt: CaPackageRuntime,
        node: CaLayerNode,
        parentH: Float,
        parentFlipped: Boolean,
        isRootContainer: Boolean,
        transparentRoot: Boolean,
        inheritedAlpha: Float,
        drawContentAllowIds: Set<String>? = null,
        traverseAllowNodes: Set<CaLayerNode>? = null,
    ) {
        if (traverseAllowNodes != null && node !in traverseAllowNodes) return

        val hiddenVal = rt.property(node, "hidden", if (node.hidden) 1f else 0f)
        if (hiddenVal >= 0.5f) return

        val opacity = (rt.property(node, "opacity", node.opacity) * inheritedAlpha).coerceIn(0f, 1f)
        if (opacity <= 0.004f) return

        val bx = rt.property(node, "bounds.origin.x", node.boundsX)
        val by = rt.property(node, "bounds.origin.y", node.boundsY)
        val bw = rt.property(node, "bounds.size.width", node.boundsW)
        val bh = rt.property(node, "bounds.size.height", node.boundsH)
        val px = rt.property(node, "position.x", node.positionX)
        val py = rt.property(node, "position.y", node.positionY)
        val ax = rt.property(node, "anchorPoint.x", node.anchorX)
        val ay = rt.property(node, "anchorPoint.y", node.anchorY)
        val rotX = rt.property(node, "transform.rotation.x", node.rotationX)
        val rotY = rt.property(node, "transform.rotation.y", node.rotationY)
        val rotZ = rt.property(node, "transform.rotation.z", node.rotationZ)
        val transX = rt.property(node, "transform.translation.x", node.translateX)
        val transY = rt.property(node, "transform.translation.y", node.translateY)
        val hasScaleXY = rt.hasDynamicProperty(node, "transform.scale.xy") || rt.hasDynamicProperty(node, "transform.scale")
        val sx: Float
        val sy: Float
        if (hasScaleXY) {
            val sxy = if (rt.hasDynamicProperty(node, "transform.scale.xy")) {
                rt.property(node, "transform.scale.xy", node.scaleX)
            } else {
                rt.property(node, "transform.scale", node.scaleX)
            }
            sx = if (rt.hasDynamicProperty(node, "transform.scale.x")) rt.property(node, "transform.scale.x", sxy) else sxy
            sy = if (rt.hasDynamicProperty(node, "transform.scale.y")) rt.property(node, "transform.scale.y", sxy) else sxy
        } else {
            sx = rt.property(node, "transform.scale.x", node.scaleX)
            sy = rt.property(node, "transform.scale.y", node.scaleY)
        }
        val hasSubScaleXY = rt.hasDynamicProperty(node, "sublayerTransform.scale.xy") || rt.hasDynamicProperty(node, "sublayerTransform.scale")
        val subScaleX: Float
        val subScaleY: Float
        if (hasSubScaleXY) {
            val ss = if (rt.hasDynamicProperty(node, "sublayerTransform.scale.xy")) {
                rt.property(node, "sublayerTransform.scale.xy", node.sublayerScaleX)
            } else {
                rt.property(node, "sublayerTransform.scale", node.sublayerScaleX)
            }
            subScaleX = ss
            subScaleY = ss
        } else {
            subScaleX = rt.property(node, "sublayerTransform.scale.x", node.sublayerScaleX)
            subScaleY = rt.property(node, "sublayerTransform.scale.y", node.sublayerScaleY)
        }
        val mulR = rt.property(node, "contentsMultiplyColor.r", node.contentsMultiplyColor?.r ?: 1f).coerceIn(0f, 2f)
        val mulG = rt.property(node, "contentsMultiplyColor.g", node.contentsMultiplyColor?.g ?: 1f).coerceIn(0f, 2f)
        val mulB = rt.property(node, "contentsMultiplyColor.b", node.contentsMultiplyColor?.b ?: 1f).coerceIn(0f, 2f)
        val cornerRadius = rt.property(node, "cornerRadius", node.cornerRadius)
        val dynamicColorMatrix = rt.colorMatrix(node)

        val effectiveFlipped = parentFlipped xor node.geometryFlipped
        val isWrapperRoot = isRootContainer || node.id == "__capRootLayer__" || node.name == "Root Layer"
        val containerBlendMode = if (node.sublayers.isNotEmpty()) resolveBlendMode(node.compositingFilter) else null
        var needsChildIsolation = false
        for (i in 0 until node.sublayers.size) {
            val cf = node.sublayers[i].compositingFilter
            if (cf != null && (cf.equals("sourceAtop", ignoreCase = true) || cf.equals("destinationIn", ignoreCase = true))) {
                needsChildIsolation = true
                break
            }
        }
        val useGroupLayer = (opacity < 0.996f && node.sublayers.isNotEmpty()) ||
            containerBlendMode != null ||
            (dynamicColorMatrix != null && node.sublayers.isNotEmpty()) ||
            needsChildIsolation ||
            node.maskLayer != null

        val outerSave = canvas.save()

        val anchorCanvasX = (if (isRootContainer) bw * 0.5f else px) + transX
        val anchorCanvasY = when {
            isRootContainer -> bh * 0.5f + transY
            parentFlipped -> py + transY
            else -> parentH - (py + transY)
        }
        canvas.translate(anchorCanvasX, anchorCanvasY)

        // Apply CATransform3D (rotation.x / rotation.y with m34 perspective) when non-zero
        if (abs(rotX) > 0.0005f || abs(rotY) > 0.0005f) {
            camera3d.save()
            val zDist = if (node.perspectiveM34 != 0f) (-1f / node.perspectiveM34) / 72f else 14f
            camera3d.setLocation(0f, 0f, -zDist.coerceIn(4f, 60f))
            if (abs(rotX) > 0.0005f) camera3d.rotateX(Math.toDegrees(rotX.toDouble()).toFloat())
            if (abs(rotY) > 0.0005f) camera3d.rotateY(Math.toDegrees(rotY.toDouble()).toFloat())
            camera3d.getMatrix(matrix3d)
            camera3d.restore()
            canvas.concat(matrix3d)
        }

        if (rotZ != 0f) {
            val deg = Math.toDegrees(rotZ.toDouble()).toFloat()
            canvas.rotate(if (parentFlipped) deg else -deg)
        }
        if (sx != 1f || sy != 1f) {
            canvas.scale(sx, sy)
        }

        val localLeft = if (isRootContainer) -0.5f * bw else -ax * bw
        val localTop = when {
            isRootContainer -> -0.5f * bh
            parentFlipped -> -ay * bh
            else -> -(1f - ay) * bh
        }
        canvas.translate(localLeft, localTop)

        if (node.masksToBounds && bw > 0f && bh > 0f) {
            canvas.clipRect(0f, 0f, bw, bh)
        }

        // Bound offscreen saveLayer FBO to [0, 0, bw, bh] whenever masksToBounds clips descendants
        // (avoids allocating full-screen offscreen render targets for small masked/faded layers).
        val boundedLayer = node.masksToBounds && bw > 0f && bh > 0f
        if (useGroupLayer) {
            layerCompositingPaint.reset()
            layerCompositingPaint.isAntiAlias = true
            layerCompositingPaint.alpha = if (node.sublayers.isNotEmpty()) (opacity * 255f).roundToInt().coerceIn(0, 255) else 255
            layerCompositingPaint.xfermode = containerBlendMode
            layerCompositingPaint.colorFilter = dynamicColorMatrix?.let { ColorMatrixColorFilter(ColorMatrix(it)) }
            if (boundedLayer) {
                canvas.saveLayer(0f, 0f, bw, bh, layerCompositingPaint)
            } else {
                canvas.saveLayer(null, layerCompositingPaint)
            }
        }

        val drawOwnContent = drawContentAllowIds == null || node.id in drawContentAllowIds
        val leafAlpha = if (useGroupLayer && node.sublayers.isNotEmpty()) 1f else opacity
        if (drawOwnContent) {
        val leafDynamicMatrix = if (useGroupLayer && node.sublayers.isNotEmpty()) null else dynamicColorMatrix
        val colorFilter = resolveNodeColorFilter(node, 1f, 1f, 1f, leafDynamicMatrix)
        val imageColorFilter = resolveNodeColorFilter(node, mulR, mulG, mulB, leafDynamicMatrix)
        var blurRadius = 0f
        for (i in 0 until node.filters.size) {
            val f = node.filters[i]
            if (f.enabled && f.type.contains("Blur", ignoreCase = true)) {
                blurRadius = f.inputRadius
                break
            }
        }
        val blurMask = if (blurRadius > 0.5f) getCachedBlurMask(blurRadius) else null

        // 1. Background color
        val bg = node.backgroundColor
        if (bg != null && bg.a > 0.004f && !(transparentRoot && isWrapperRoot) && bw > 0f && bh > 0f) {
            fillPaint.shader = null
            fillPaint.colorFilter = colorFilter
            fillPaint.maskFilter = blurMask
            fillPaint.color = bg.toArgb()
            fillPaint.alpha = ((bg.a * leafAlpha).coerceIn(0f, 1f) * 255f).roundToInt()
            tempRect.set(0f, 0f, bw, bh)
            if (cornerRadius > 0.5f) {
                canvas.drawRoundRect(tempRect, cornerRadius, cornerRadius, fillPaint)
            } else {
                canvas.drawRect(tempRect, fillPaint)
            }
            fillPaint.colorFilter = null
            fillPaint.maskFilter = null
        }

        // 2. CAGradientLayer
        val grad = node.gradient
        if (grad != null && grad.colors.size >= 2 && bw > 0f && bh > 0f) {
            fillPaint.shader = getCachedGradientShader(node, grad, bw, bh, effectiveFlipped, leafAlpha)
            fillPaint.colorFilter = colorFilter
            tempRect.set(0f, 0f, bw, bh)
            if (cornerRadius > 0.5f) {
                canvas.drawRoundRect(tempRect, cornerRadius, cornerRadius, fillPaint)
            } else {
                canvas.drawRect(tempRect, fillPaint)
            }
            fillPaint.shader = null
            fillPaint.colorFilter = null
        }

        // 3. CGImage contents
        val imgSrc = rt.imageSrc(node)
        if (!imgSrc.isNullOrBlank() && bw > 0f && bh > 0f) {
            val bmp = loadAssetBitmap(pkg.caDir, imgSrc)
            if (bmp != null && !bmp.isRecycled) {
                bitmapPaint.alpha = (leafAlpha * 255f).roundToInt().coerceIn(0, 255)
                bitmapPaint.xfermode = if (containerBlendMode != null) null else resolveBlendMode(node.compositingFilter)
                bitmapPaint.colorFilter = imageColorFilter
                bitmapPaint.maskFilter = blurMask
                tempRect.set(0f, 0f, bw, bh)
                canvas.drawBitmap(bmp, null, tempRect, bitmapPaint)
                bitmapPaint.xfermode = null
                bitmapPaint.colorFilter = null
                bitmapPaint.maskFilter = null
            }
        }

        // 4. CAShapeLayer
        val shape = node.shape
        if (shape != null && shape.pathData.isNotBlank()) {
            val rawPath = pathCache.getOrPut(shape.pathData) { SvgPathParser.parse(shape.pathData) }
            val strokeStart = rt.property(node, "strokeStart", shape.strokeStart).coerceIn(0f, 1f)
            val strokeEnd = rt.property(node, "strokeEnd", shape.strokeEnd).coerceIn(0f, 1f)

            canvas.save()
            if (!effectiveFlipped && bh > 0f) {
                canvas.translate(0f, bh)
                canvas.scale(1f, -1f)
            }
            shape.fillColor?.takeIf { it.a > 0.004f }?.let { fc ->
                fillPaint.color = fc.toArgb()
                fillPaint.alpha = ((fc.a * leafAlpha).coerceIn(0f, 1f) * 255f).roundToInt()
                fillPaint.colorFilter = colorFilter
                canvas.drawPath(rawPath, fillPaint)
                fillPaint.colorFilter = null
            }
            shape.strokeColor?.takeIf { it.a > 0.004f && shape.lineWidth > 0f && strokeEnd > strokeStart }?.let { sc ->
                strokePaint.color = sc.toArgb()
                strokePaint.alpha = ((sc.a * leafAlpha).coerceIn(0f, 1f) * 255f).roundToInt()
                strokePaint.strokeWidth = shape.lineWidth
                strokePaint.strokeCap = when (shape.lineCap.lowercase()) {
                    "round" -> Paint.Cap.ROUND
                    "square" -> Paint.Cap.SQUARE
                    else -> Paint.Cap.BUTT
                }
                strokePaint.strokeJoin = when (shape.lineJoin.lowercase()) {
                    "round" -> Paint.Join.ROUND
                    "bevel" -> Paint.Join.BEVEL
                    else -> Paint.Join.MITER
                }
                val drawPath = if (strokeStart > 0.001f || strokeEnd < 0.999f) {
                    trimmedPath.reset()
                    pathMeasure.setPath(rawPath, false)
                    val len = pathMeasure.length
                    pathMeasure.getSegment(len * strokeStart, len * strokeEnd, trimmedPath, true)
                    trimmedPath
                } else {
                    rawPath
                }
                canvas.drawPath(drawPath, strokePaint)
            }
            canvas.restore()
        }

        // 5. CAEmitterLayer
        val emSpec = node.emitter
        if (emSpec != null) {
            val emRt = emitterRuntimes["${pkg.name}::${node.id}"]
            emRt?.draw(canvas, bh, effectiveFlipped, leafAlpha) { rel -> loadAssetBitmap(pkg.caDir, rel) }
        }

        // 6. CATextLayer
        val text = node.textString
        if (!text.isNullOrBlank()) {
            val fg = node.foregroundColor
            textPaint.color = fg?.toArgb() ?: Color.WHITE
            textPaint.alpha = (((fg?.a ?: 1f) * leafAlpha).coerceIn(0f, 1f) * 255f).roundToInt()
            textPaint.textSize = node.fontSize
            canvas.drawText(text, bw * 0.5f, bh * 0.5f + node.fontSize * 0.35f, textPaint)
        }

        // 7. Border
        val bc = node.borderColor
        if (bc != null && node.borderWidth > 0f && bc.a > 0.004f && bw > 0f && bh > 0f) {
            strokePaint.color = bc.toArgb()
            strokePaint.alpha = ((bc.a * leafAlpha).coerceIn(0f, 1f) * 255f).roundToInt()
            strokePaint.strokeWidth = node.borderWidth
            tempRect.set(0f, 0f, bw, bh)
            if (cornerRadius > 0.5f) {
                canvas.drawRoundRect(tempRect, cornerRadius, cornerRadius, strokePaint)
            } else {
                canvas.drawRect(tempRect, strokePaint)
            }
        }
        }

        // 8. Sublayers (with CAReplicatorLayer support & zero-alloc fast-path zPosition sort)
        if (node.sublayers.isNotEmpty()) {
            val children = if (node.sublayers.size <= 1) {
                node.sublayers
            } else {
                var needsSort = false
                var prevZ = rt.property(node.sublayers[0], "zPosition", node.sublayers[0].zPosition)
                for (i in 1 until node.sublayers.size) {
                    val z = rt.property(node.sublayers[i], "zPosition", node.sublayers[i].zPosition)
                    if (z < prevZ) {
                        needsSort = true
                        break
                    }
                    prevZ = z
                }
                if (needsSort) {
                    node.sublayers.sortedBy { child -> rt.property(child, "zPosition", child.zPosition) }
                } else {
                    node.sublayers
                }
            }
            val rep = node.replicator
            val count = rep?.instanceCount ?: 1
            val hasBoundsOrigin = abs(bx) > 0.001f || abs(by) > 0.001f
            for (inst in 0 until count) {
                val instAlpha = (1f + (rep?.alphaOffset ?: 0f) * inst).coerceIn(0f, 1f)
                if (instAlpha <= 0.004f) continue
                canvas.save()
                if (hasBoundsOrigin) {
                    canvas.translate(-bx, if (effectiveFlipped) -by else by)
                }
                if (abs(subScaleX - 1f) > 0.0005f || abs(subScaleY - 1f) > 0.0005f) {
                    canvas.translate(bw * 0.5f, bh * 0.5f)
                    canvas.scale(subScaleX, subScaleY)
                    canvas.translate(-bw * 0.5f, -bh * 0.5f)
                }
                if (rep != null && inst > 0) {
                    canvas.translate(bw * 0.5f, bh * 0.5f)
                    if (rep.rotationZ != 0f) {
                        val deg = Math.toDegrees((rep.rotationZ * inst).toDouble()).toFloat()
                        canvas.rotate(if (effectiveFlipped) deg else -deg)
                    }
                    if (rep.scaleX != 1f || rep.scaleY != 1f) {
                        canvas.scale(
                            Math.pow(rep.scaleX.toDouble(), inst.toDouble()).toFloat(),
                            Math.pow(rep.scaleY.toDouble(), inst.toDouble()).toFloat(),
                        )
                    }
                    canvas.translate(-bw * 0.5f + rep.offsetX * inst, -bh * 0.5f + rep.offsetY * inst)
                }
                for (child in children) {
                    drawNode(
                        canvas = canvas,
                        pkg = pkg,
                        rt = rt,
                        node = child,
                        parentH = bh,
                        parentFlipped = effectiveFlipped,
                        isRootContainer = false,
                        transparentRoot = transparentRoot,
                        inheritedAlpha = instAlpha,
                        drawContentAllowIds = drawContentAllowIds,
                        traverseAllowNodes = traverseAllowNodes,
                    )
                }
                canvas.restore()
            }
        }

        // 9. Layer alpha mask (Core Animation CALayer.mask -> PorterDuff DST_IN)
        val mask = node.maskLayer
        if (mask != null) {
            maskCompositingPaint.reset()
            maskCompositingPaint.isAntiAlias = true
            maskCompositingPaint.xfermode = dstInXfermode
            val maskSave = if (boundedLayer) {
                canvas.saveLayer(0f, 0f, bw, bh, maskCompositingPaint)
            } else {
                canvas.saveLayer(null, maskCompositingPaint)
            }
            drawNode(
                canvas = canvas,
                pkg = pkg,
                rt = rt,
                node = mask,
                parentH = bh,
                parentFlipped = effectiveFlipped,
                isRootContainer = false,
                transparentRoot = true,
                inheritedAlpha = 1f,
                drawContentAllowIds = null,
                traverseAllowNodes = null,
            )
            canvas.restoreToCount(maskSave)
        }

        canvas.restoreToCount(outerSave)
    }

    private fun getCachedBlurMask(blurRadius: Float): BlurMaskFilter {
        val q = (blurRadius * 2f).roundToInt().coerceAtLeast(1)
        blurMaskCache[q]?.let { return it }
        val created = BlurMaskFilter(q * 0.5f, BlurMaskFilter.Blur.NORMAL)
        if (blurMaskCache.size < 48) {
            blurMaskCache[q] = created
        }
        return created
    }

    private fun getCachedGradientShader(
        node: CaLayerNode,
        grad: com.hyper.poster.caml.CaGradientSpec,
        bw: Float,
        bh: Float,
        effectiveFlipped: Boolean,
        leafAlpha: Float,
    ): Shader {
        val alphaByte = (leafAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val cached = gradientCache[node]
        if (cached != null &&
            abs(cached.bw - bw) < 0.25f &&
            abs(cached.bh - bh) < 0.25f &&
            cached.flipped == effectiveFlipped &&
            cached.alphaByte == alphaByte
        ) {
            return cached.shader
        }
        val intColors = IntArray(grad.colors.size) { i ->
            val c = grad.colors[i]
            val ai = ((c.a * leafAlpha).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val ri = (c.r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val gi = (c.g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val bi = (c.b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            (ai shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
        val locs = grad.locations.takeIf { it.size == grad.colors.size }?.toFloatArray()
        val sx0 = grad.startX * bw
        val sy0 = if (effectiveFlipped) grad.startY * bh else (1f - grad.startY) * bh
        val ex0 = grad.endX * bw
        val ey0 = if (effectiveFlipped) grad.endY * bh else (1f - grad.endY) * bh
        val shader: Shader = when (grad.type.lowercase()) {
            "radial" -> {
                val r = max(abs(ex0 - sx0), abs(ey0 - sy0)).coerceAtLeast(1f)
                RadialGradient(sx0, sy0, r, intColors, locs, Shader.TileMode.CLAMP)
            }
            "conic" -> SweepGradient(sx0, sy0, intColors, locs)
            else -> LinearGradient(sx0, sy0, ex0, ey0, intColors, locs, Shader.TileMode.CLAMP)
        }
        if (cached != null) {
            cached.bw = bw
            cached.bh = bh
            cached.flipped = effectiveFlipped
            cached.alphaByte = alphaByte
            cached.shader = shader
        } else {
            gradientCache[node] = GradientCacheEntry(bw, bh, effectiveFlipped, alphaByte, shader)
        }
        return shader
    }

    private fun resolveNodeColorFilter(
        node: CaLayerNode,
        mulR: Float,
        mulG: Float,
        mulB: Float,
        dynamicMatrix: FloatArray?,
    ): ColorMatrixColorFilter? {
        val hasMul = abs(mulR - 1f) > 0.004f || abs(mulG - 1f) > 0.004f || abs(mulB - 1f) > 0.004f
        if (!hasMul && dynamicMatrix == null) {
            if (node.filters.isEmpty()) return null
            if (staticColorFilterChecked.contains(node)) {
                return staticColorFilterCache[node]
            }
            val built = buildColorFilter(node.filters, 1f, 1f, 1f, null)
            staticColorFilterChecked.add(node)
            if (built != null) staticColorFilterCache[node] = built
            return built
        }
        return buildColorFilter(node.filters, mulR, mulG, mulB, dynamicMatrix)
    }

    private fun buildColorFilter(
        filters: List<CaFilterSpec>,
        mulR: Float = 1f,
        mulG: Float = 1f,
        mulB: Float = 1f,
        dynamicMatrix: FloatArray? = null,
    ): ColorMatrixColorFilter? {
        val hasMul = abs(mulR - 1f) > 0.004f || abs(mulG - 1f) > 0.004f || abs(mulB - 1f) > 0.004f
        if (filters.isEmpty() && !hasMul && dynamicMatrix == null) return null
        val combined = ColorMatrix()
        var modified = false
        if (hasMul) {
            combined.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        mulR, 0f, 0f, 0f, 0f,
                        0f, mulG, 0f, 0f, 0f,
                        0f, 0f, mulB, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
            modified = true
        }
        if (dynamicMatrix != null) {
            combined.postConcat(ColorMatrix(dynamicMatrix))
            modified = true
        }
        for (f in filters) {
            if (!f.enabled) continue
            when {
                f.type.equals("colorSaturate", ignoreCase = true) -> {
                    val m = ColorMatrix()
                    m.setSaturation(f.inputAmount.coerceIn(0f, 3f))
                    combined.postConcat(m)
                    modified = true
                }
                f.type.equals("colorBrightness", ignoreCase = true) -> {
                    val offset = (f.inputAmount * 255f).coerceIn(-255f, 255f)
                    val m = ColorMatrix(
                        floatArrayOf(
                            1f, 0f, 0f, 0f, offset,
                            0f, 1f, 0f, 0f, offset,
                            0f, 0f, 1f, 0f, offset,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    )
                    combined.postConcat(m)
                    modified = true
                }
                f.type.equals("colorContrast", ignoreCase = true) -> {
                    val c = f.inputAmount.coerceIn(0f, 3f)
                    val t = 128f * (1f - c)
                    val m = ColorMatrix(
                        floatArrayOf(
                            c, 0f, 0f, 0f, t,
                            0f, c, 0f, 0f, t,
                            0f, 0f, c, 0f, t,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    )
                    combined.postConcat(m)
                    modified = true
                }
                f.type.equals("colorHueRotate", ignoreCase = true) -> {
                    val angle = f.inputAngle
                    if (abs(angle) > 0.0005f) {
                        val cosA = kotlin.math.cos(angle.toDouble()).toFloat()
                        val sinA = kotlin.math.sin(angle.toDouble()).toFloat()
                        val lumR = 0.213f
                        val lumG = 0.715f
                        val lumB = 0.072f
                        val m = ColorMatrix(
                            floatArrayOf(
                                lumR + cosA * (1f - lumR) + sinA * (-lumR),
                                lumG + cosA * (-lumG) + sinA * (-lumG),
                                lumB + cosA * (-lumB) + sinA * (1f - lumB),
                                0f, 0f,
                                lumR + cosA * (-lumR) + sinA * 0.143f,
                                lumG + cosA * (1f - lumG) + sinA * 0.140f,
                                lumB + cosA * (-lumB) + sinA * (-0.283f),
                                0f, 0f,
                                lumR + cosA * (-lumR) + sinA * (-(1f - lumR)),
                                lumG + cosA * (-lumG) + sinA * lumG,
                                lumB + cosA * (1f - lumB) + sinA * lumB,
                                0f, 0f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        )
                        combined.postConcat(m)
                        modified = true
                    }
                }
            }
        }
        return if (modified) ColorMatrixColorFilter(combined) else null
    }

    private fun loadAssetBitmap(caDir: File, relativePath: String): Bitmap? {
        val key = "${caDir.absolutePath}::$relativePath"
        bitmapCache[key]?.let { if (!it.isRecycled) return it }
        if (key in missingAssets) return null

        val file = resolveAssetFile(caDir, relativePath)
        if (file == null || !file.isFile) {
            missingAssets.add(key)
            Log.w(TAG, "Asset not found: $relativePath in ${caDir.absolutePath}")
            return null
        }

        val decoded = decodeWithImageDecoder(file, hardware = useHardwareBitmaps)
            ?: (if (useHardwareBitmaps) decodeWithImageDecoder(file, hardware = false) else null)
            ?: runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()

        if (decoded != null) {
            if (disposed) {
                runCatching { decoded.recycle() }
                return null
            }
            val prev = bitmapCache.putIfAbsent(key, decoded)
            if (prev != null && !prev.isRecycled) {
                runCatching { decoded.recycle() }
                return prev
            }
        } else {
            missingAssets.add(key)
        }
        return decoded
    }

    private fun decodeWithImageDecoder(file: File, hardware: Boolean): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(file)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val maxSide = max(w, h)
            val limit = if (hardware) 2400 else 1080
            if (maxSide > limit) {
                val ratio = limit.toFloat() / maxSide.toFloat()
                decoder.setTargetSize((w * ratio).roundToInt().coerceAtLeast(1), (h * ratio).roundToInt().coerceAtLeast(1))
            }
            decoder.allocator = if (hardware) {
                ImageDecoder.ALLOCATOR_HARDWARE
            } else {
                ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
    }.getOrNull()

    private fun resolveAssetFile(caDir: File, relativePath: String): File? {
        val rawClean = relativePath.replace('\\', '/').trimStart('/')
        val decodedClean = runCatching {
            java.net.URLDecoder.decode(rawClean.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawClean)
        for (clean in linkedSetOf(decodedClean, rawClean)) {
            val direct = File(caDir, clean)
            if (direct.isFile) return direct
            val inAssets = File(caDir, "assets/${clean.substringAfterLast('/')}")
            if (inAssets.isFile) return inAssets
            val fileName = clean.substringAfterLast('/')
            File(caDir, "assets").listFiles()?.firstOrNull {
                it.isFile && it.name.equals(fileName, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private fun resolveBlendMode(filter: String?): PorterDuffXfermode? = when (filter) {
        "multiplyBlendMode" -> XFER_MULTIPLY
        "screenBlendMode" -> XFER_SCREEN
        "overlayBlendMode" -> XFER_OVERLAY
        "plusL", "plusLighter", "lightenBlendMode" -> XFER_LIGHTEN
        "darkenBlendMode" -> XFER_DARKEN
        "sourceAtop" -> XFER_SRC_ATOP
        "destinationIn" -> XFER_DST_IN
        else -> null
    }

    private fun drawMiniHud(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: PosterRenderSnapshot,
        splitFg: Boolean,
    ) {
        val pillW = w * 0.86f
        val pillH = h * 0.052f
        val left = (w - pillW) * 0.5f
        val top = h * 0.835f
        tempRect.set(left, top, left + pillW, top + pillH)

        hudBgPaint.color = Color.argb(128, 8, 12, 22)
        canvas.drawRoundRect(tempRect, pillH * 0.4f, pillH * 0.4f, hudBgPaint)

        val mode = if (splitFg) "DUAL-DEPTH" else if (bundle.hasDualLayerDepth) "HOME-MERGED" else "SINGLE"
        val line = "${bundle.name} · ${s.state.name}/${s.appearance.name} · $mode · ${s.measuredFps.toInt()}fps"
        hudTextPaint.textSize = w * 0.027f
        hudTextPaint.color = Color.argb(235, 240, 246, 255)
        canvas.drawText(line, w * 0.5f, top + pillH * 0.62f, hudTextPaint)
    }

    companion object {
        private const val TAG = "HyperPoster-CAML"
        private val XFER_MULTIPLY = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
        private val XFER_SCREEN = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
        private val XFER_OVERLAY = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
        private val XFER_LIGHTEN = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
        private val XFER_DARKEN = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
        private val XFER_SRC_ATOP = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        private val XFER_DST_IN = PorterDuffXfermode(PorterDuff.Mode.DST_IN)

        /** Renders a compact offscreen thumbnail of [bundle] in its `Locked` state for the gallery UI. */
        fun renderThumbnailBitmap(
            bundle: PosterBundle,
            width: Int = 180,
            height: Int = 390,
            appearance: PosterAppearance = PosterAppearance.DARK,
        ): Bitmap {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val scene = CamlPosterScene(bundle, useHardwareBitmaps = false)
            try {
                scene.setGyroEnabled(false)
                scene.onStateTransition(PosterState.LOCKED, appearance, immediate = true)
                scene.step(0.016f)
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
