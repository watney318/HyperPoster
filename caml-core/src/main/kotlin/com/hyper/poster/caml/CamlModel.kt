package com.hyper.poster.caml

import java.io.File

enum class PosterEngineType {
    LAYERED_ANIMATION,
    PARAMETERIZED_CA,
}

data class CaColor(
    val r: Float,
    val g: Float,
    val b: Float,
    val a: Float = 1f,
) {
    fun toArgb(): Int {
        val ai = (a.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return (ai shl 24) or (ri shl 16) or (gi shl 8) or bi
    }
}

data class CaSpringSpec(
    val mass: Float = 1f,
    val stiffness: Float = 260f,
    val damping: Float = 28f,
    val initialVelocity: Float = 0f,
    val duration: Float = 0.8f,
)

data class CaKeyframeAnimation(
    val key: String,
    val keyPath: String,
    val values: List<Float>,
    val keyTimes: List<Float>,
    val beginTime: Float = 0f,
    val duration: Float = 1f,
    val speed: Float = 1f,
    val autoreverses: Boolean = false,
    val repeatCount: Float = Float.POSITIVE_INFINITY,
    val calculationMode: String = "linear",
)

data class CaFilterSpec(
    val type: String, // gaussianBlur, colorSaturate, colorBrightness, colorContrast, colorHueRotate, colorMatrix
    val name: String,
    val enabled: Boolean = true,
    val inputRadius: Float = 0f,
    val inputAmount: Float = 1f,
    val inputAngle: Float = 0f,
    val colorMatrix: List<Float>? = null, // 20-element Core Animation CAColorMatrix (4x5, translation in 0..1)
)

data class CaGradientSpec(
    val type: String = "axial", // axial, radial, conic
    val colors: List<CaColor> = emptyList(),
    val locations: List<Float> = emptyList(),
    val startX: Float = 0.5f,
    val startY: Float = 0f,
    val endX: Float = 0.5f,
    val endY: Float = 1f,
)

data class CaShapeSpec(
    val pathData: String = "",
    val fillColor: CaColor? = null,
    val strokeColor: CaColor? = null,
    val lineWidth: Float = 1f,
    val lineCap: String = "butt",
    val lineJoin: String = "miter",
    val strokeStart: Float = 0f,
    val strokeEnd: Float = 1f,
)

data class CaEmitterCellSpec(
    val name: String = "",
    val birthRate: Float = 0f,
    val lifetime: Float = 1f,
    val lifetimeRange: Float = 0f,
    val velocity: Float = 0f,
    val velocityRange: Float = 0f,
    val emissionLongitude: Float = 0f,
    val emissionRange: Float = 0f,
    val xAcceleration: Float = 0f,
    val yAcceleration: Float = 0f,
    val scale: Float = 1f,
    val scaleRange: Float = 0f,
    val scaleSpeed: Float = 0f,
    val alphaSpeed: Float = 0f,
    val spin: Float = 0f,
    val spinRange: Float = 0f,
    val color: CaColor = CaColor(1f, 1f, 1f, 1f),
    val imageSrc: String? = null,
)

data class CaEmitterSpec(
    val birthRate: Float = 1f,
    val emitterX: Float = 0f,
    val emitterY: Float = 0f,
    val emitterW: Float = 0f,
    val emitterH: Float = 0f,
    val emitterShape: String = "point", // point, line, rectangle, circle
    val cells: List<CaEmitterCellSpec> = emptyList(),
)

data class CaReplicatorSpec(
    val instanceCount: Int = 1,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val rotationZ: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val alphaOffset: Float = 0f,
)

data class CaLayerNode(
    val id: String,
    val name: String,
    val layerClass: String = "CALayer",
    val boundsX: Float = 0f,
    val boundsY: Float = 0f,
    val boundsW: Float = 0f,
    val boundsH: Float = 0f,
    val positionX: Float = 0f,
    val positionY: Float = 0f,
    val zPosition: Float = 0f,
    val anchorX: Float = 0.5f,
    val anchorY: Float = 0.5f,
    val geometryFlipped: Boolean = false,
    val masksToBounds: Boolean = false,
    val hidden: Boolean = false,
    val opacity: Float = 1f,
    val speed: Float = 1f,
    val timeOffset: Float = 0f,
    val cornerRadius: Float = 0f,
    val borderWidth: Float = 0f,
    val backgroundColor: CaColor? = null,
    val borderColor: CaColor? = null,
    val rotationX: Float = 0f,
    val rotationY: Float = 0f,
    val rotationZ: Float = 0f,
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val sublayerScaleX: Float = 1f,
    val sublayerScaleY: Float = 1f,
    val perspectiveM34: Float = -1f / 1000f,
    val contentsMultiplyColor: CaColor? = null,
    val imageSrc: String? = null,
    val textString: String? = null,
    val fontSize: Float = 24f,
    val foregroundColor: CaColor? = null,
    val compositingFilter: String? = null,
    val filters: List<CaFilterSpec> = emptyList(),
    val gradient: CaGradientSpec? = null,
    val shape: CaShapeSpec? = null,
    val emitter: CaEmitterSpec? = null,
    val replicator: CaReplicatorSpec? = null,
    val maskLayer: CaLayerNode? = null,
    val animations: List<CaKeyframeAnimation> = emptyList(),
    val sublayers: List<CaLayerNode> = emptyList(),
) {
    /** Active 20-element Core Animation colorMatrix filter if this layer has an enabled colorMatrix filter. */
    val activeColorMatrix: List<Float>?
        get() = filters.firstOrNull {
            it.enabled && it.type.equals("colorMatrix", ignoreCase = true)
        }?.let { it.colorMatrix?.takeIf { m -> m.size == 20 } ?: IDENTITY_COLOR_MATRIX }

    companion object {
        val IDENTITY_COLOR_MATRIX: List<Float> = listOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
    }
}

data class LkStateOverride(
    val targetId: String,
    val keyPath: String,
    val value: Float,
)

data class LkStateDefinition(
    val name: String,
    val overrides: List<LkStateOverride>,
    val imageOverrides: Map<String, String> = emptyMap(),
)

data class LkTransitionElement(
    val targetId: String,
    val keyPath: String,
    val spring: CaSpringSpec,
)

data class LkStateTransition(
    val fromState: String,
    val toState: String,
    val elements: List<LkTransitionElement>,
)

data class ParameterizedProperty(
    val targetId: String,
    val keyPath: String,
    val sleepValue: Float?,
    val lockValue: Float?,
    val homeValue: Float?,
)

data class ParallaxGroup(
    val targetId: String,
    val keyPath: String,
    val axis: String,
    val minValue: Float,
    val maxValue: Float,
)

data class CaPackage(
    val name: String,
    val caDir: File,
    val rootLayer: CaLayerNode,
    val states: Map<String, LkStateDefinition>,
    val transitions: List<LkStateTransition>,
    val parameterizedProperties: List<ParameterizedProperty> = emptyList(),
    val parallaxGroups: List<ParallaxGroup> = emptyList(),
    val viewportWidth: Float = 0f,
    val viewportHeight: Float = 0f,
) {
    val logicalWidth: Float
        get() = rootLayer.boundsW.takeIf { it > 0f } ?: 390f

    val logicalHeight: Float
        get() = rootLayer.boundsH.takeIf { it > 0f } ?: 844f

    /** Effective portrait viewport inside a square rotation canvas (e.g. 1179×2556 inside 3198×3198). */
    val effectiveViewportWidth: Float
        get() = viewportWidth.takeIf { it > 0f } ?: logicalWidth

    val effectiveViewportHeight: Float
        get() = viewportHeight.takeIf { it > 0f } ?: logicalHeight

    /** True if this package contains at least one real visual image/text/shape/gradient/emitter/child layer beyond empty root containers. */
    val hasVisualContent: Boolean by lazy {
        if (states.values.any { it.imageOverrides.isNotEmpty() }) return@lazy true
        fun check(node: CaLayerNode, isRoot: Boolean): Boolean {
            val isContainerRoot = isRoot || node.id == "__capRootLayer__" || node.name == "Root Layer"
            if (!node.imageSrc.isNullOrBlank()) return true
            if (!node.textString.isNullOrBlank()) return true
            if (node.gradient != null && node.gradient.colors.isNotEmpty()) return true
            if (node.shape != null && node.shape.pathData.isNotBlank()) return true
            if (node.emitter != null && node.emitter.cells.isNotEmpty()) return true
            if (!isContainerRoot && node.backgroundColor != null && node.backgroundColor.a > 0.01f && node.sublayers.isEmpty()) {
                return true
            }
            return node.sublayers.any { check(it, false) }
        }
        check(rootLayer, true)
    }

    val allLayerIds: Map<String, CaLayerNode> by lazy {
        val map = LinkedHashMap<String, CaLayerNode>()
        fun walk(node: CaLayerNode) {
            if (node.id.isNotEmpty()) map[node.id] = node
            node.maskLayer?.let(::walk)
            node.sublayers.forEach(::walk)
        }
        walk(rootLayer)
        map
    }

    /** Maps each layer's [CaLayerNode.id] to its parent's [CaLayerNode.id] for speed/timeOffset inheritance. */
    val parentIds: Map<String, String> by lazy {
        val map = HashMap<String, String>()
        fun walk(node: CaLayerNode) {
            for (child in node.sublayers) {
                if (child.id.isNotEmpty() && node.id.isNotEmpty()) {
                    map[child.id] = node.id
                }
                walk(child)
            }
            node.maskLayer?.let { mask ->
                if (mask.id.isNotEmpty() && node.id.isNotEmpty()) {
                    map[mask.id] = node.id
                }
                walk(mask)
            }
        }
        walk(rootLayer)
        map
    }

    val hasContinuousAnimations: Boolean by lazy {
        fun hasActiveAnim(node: CaLayerNode, inheritedSpeed: Float): Boolean {
            val effSpeed = inheritedSpeed * node.speed
            if (effSpeed > 0f) {
                if (node.animations.any { it.values.size >= 2 && it.duration > 0f && it.speed > 0f && it.repeatCount.isInfinite() }) {
                    return true
                }
                if (node.emitter != null && node.emitter.cells.any { it.birthRate > 0f }) {
                    return true
                }
            }
            return node.sublayers.any { hasActiveAnim(it, effSpeed) }
        }
        hasActiveAnim(rootLayer, 1f)
    }
}

data class PosterBundle(
    val id: String,
    val name: String,
    val rootDir: File,
    val engineType: PosterEngineType,
    val appearanceAware: Boolean,
    val backgroundPkg: CaPackage?,
    val floatingPkg: CaPackage?,
    val foregroundPkg: CaPackage?,
    val singlePkg: CaPackage?,
) {
    val hasDualLayerDepth: Boolean
        get() {
            if (engineType == PosterEngineType.PARAMETERIZED_CA) return false
            val behindClockHas = backgroundPkg?.hasVisualContent == true || foregroundPkg?.hasVisualContent == true
            val aboveClockHas = floatingPkg?.hasVisualContent == true
            return behindClockHas && aboveClockHas
        }

    val effectiveBackgroundPackages: List<CaPackage>
        get() = when {
            singlePkg != null -> listOf(singlePkg)
            hasDualLayerDepth -> listOfNotNull(backgroundPkg, foregroundPkg).filter { it.hasVisualContent }
            else -> listOfNotNull(backgroundPkg, foregroundPkg, floatingPkg)
                .filter { it.hasVisualContent }
                .ifEmpty { listOfNotNull(backgroundPkg, foregroundPkg, floatingPkg) }
        }

    val effectiveFloatingPackages: List<CaPackage>
        get() = if (hasDualLayerDepth) {
            listOfNotNull(floatingPkg).filter { it.hasVisualContent }
        } else {
            emptyList()
        }

    /**
     * Non-empty when `Floating.ca` contains NO unique visual content of its own and instead only
     * duplicates cutout image assets that already exist inside `Background.ca` (common in
     * CAPlayground dual-layer wallpapers such as iOS 26 Sky / Light Ring).
     */
    val mirroredFloatingBgNodeIds: Map<CaPackage, Set<String>> by lazy {
        detectMirroredFloatingNodeIds(effectiveBackgroundPackages, effectiveFloatingPackages)
    }

    val logicalWidth: Float
        get() = (backgroundPkg ?: floatingPkg ?: singlePkg)?.logicalWidth ?: 390f

    val logicalHeight: Float
        get() = (backgroundPkg ?: floatingPkg ?: singlePkg)?.logicalHeight ?: 844f
}

/**
 * Detects dual-layer wallpapers where `Floating.ca` duplicates image cutout assets already drawn
 * by `Background.ca` without adding any unique visual layers or independent animations.
 *
 * Returns a map from each matched background [CaPackage] to the set of matching [CaLayerNode.id]s,
 * or an empty map when `Floating.ca` carries genuinely independent foreground visuals.
 */
fun detectMirroredFloatingNodeIds(
    bgPackages: List<CaPackage>,
    fgPackages: List<CaPackage>,
): Map<CaPackage, Set<String>> {
    if (bgPackages.isEmpty() || fgPackages.isEmpty()) return emptyMap()

    fun isWrapperRoot(node: CaLayerNode, isRoot: Boolean): Boolean =
        isRoot || node.id == "__capRootLayer__" || node.name == "Root Layer"

    fun resolveAssetFile(caDir: File, relativePath: String): File? {
        val clean = relativePath.replace('\\', '/').trimStart('/')
        val direct = File(caDir, clean)
        if (direct.isFile) return direct
        val fileName = clean.substringAfterLast('/')
        val inAssets = File(caDir, "assets/$fileName")
        if (inAssets.isFile) return inAssets
        return File(caDir, "assets").listFiles()?.firstOrNull {
            it.isFile && it.name.equals(fileName, ignoreCase = true)
        }
    }

    fun normalizeAssetName(src: String): String =
        src.replace('\\', '/').substringAfterLast('/').lowercase()

    data class BgImageEntry(
        val pkg: CaPackage,
        val node: CaLayerNode,
        val fileSize: Long?,
    )

    val bgByName = HashMap<String, MutableList<BgImageEntry>>()
    for (pkg in bgPackages) {
        for (node in pkg.allLayerIds.values) {
            val src = node.imageSrc?.takeIf { it.isNotBlank() } ?: continue
            val key = normalizeAssetName(src)
            val fileSize = resolveAssetFile(pkg.caDir, src)?.length()
            bgByName.getOrPut(key) { ArrayList() }.add(BgImageEntry(pkg, node, fileSize))
        }
    }
    if (bgByName.isEmpty()) return emptyMap()

    val matchedByPkg = LinkedHashMap<CaPackage, LinkedHashSet<String>>()
    var fgDrawableCount = 0

    fun inspectFg(pkg: CaPackage, node: CaLayerNode, isRoot: Boolean): Boolean {
        val wrapper = isWrapperRoot(node, isRoot)
        val hasImg = !node.imageSrc.isNullOrBlank()
        val hasText = !node.textString.isNullOrBlank()
        val hasGrad = node.gradient != null && node.gradient.colors.isNotEmpty()
        val hasShape = node.shape != null && node.shape.pathData.isNotBlank()
        val hasEmitter = node.emitter != null && node.emitter.cells.isNotEmpty()
        val hasFillBg = !wrapper && node.backgroundColor != null && node.backgroundColor.a > 0.004f
        val hasBorder = !wrapper && node.borderColor != null && node.borderWidth > 0f && node.borderColor.a > 0.004f

        if (hasText || hasGrad || hasShape || hasEmitter || hasFillBg || hasBorder) {
            return false
        }
        if (node.animations.isNotEmpty()) {
            return false
        }

        if (hasImg) {
            fgDrawableCount++
            val src = node.imageSrc ?: return false
            val key = normalizeAssetName(src)
            val candidates = bgByName[key] ?: return false
            val fgFileSize = resolveAssetFile(pkg.caDir, src)?.length()
            val matching = candidates.filter { bg ->
                fgFileSize == null || bg.fileSize == null || fgFileSize == bg.fileSize
            }
            if (matching.isEmpty()) return false
            for (bg in matching) {
                matchedByPkg.getOrPut(bg.pkg) { LinkedHashSet() }.add(bg.node.id)
            }
        }

        for (child in node.sublayers) {
            if (!inspectFg(pkg, child, false)) return false
        }
        return true
    }

    for (pkg in fgPackages) {
        if (!inspectFg(pkg, pkg.rootLayer, true)) {
            return emptyMap()
        }
    }

    if (fgDrawableCount == 0 || matchedByPkg.isEmpty()) return emptyMap()
    return matchedByPkg
}
