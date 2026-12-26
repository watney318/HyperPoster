package com.hyper.poster.caml

import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Pure-JVM parser for Apple Core Animation Markup Language (`main.caml`).
 *
 * Supports:
 *  - CALayer, CATextLayer, CAGradientLayer, CAShapeLayer, CAEmitterLayer, CAReplicatorLayer
 *  - CATransform3D (rotation.x/y/z, scale, m34 perspective), layer masks, CAFilter specs
 *  - LayeredAnimation (`<states><LKState>`, `<stateTransitions><LKStateTransition>`, `CASpringAnimation`)
 *  - ParameterizedCA (`<style><wallpaperPropertyGroups>` and `<wallpaperParallaxGroups>`)
 *  - Continuous layer `<animations>` (`CAKeyframeAnimation` / `CABasicAnimation`)
 *  - Automatic full-state override symmetrization
 */
object CamlParser {

    fun parseFile(mainCamlFile: File, packageName: String = mainCamlFile.parentFile?.name ?: "package"): CaPackage {
        return parse(mainCamlFile.readBytes(), mainCamlFile.parentFile ?: File("."), packageName)
    }

    fun parse(xmlBytes: ByteArray, caDir: File, packageName: String = caDir.name): CaPackage {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val camlRoot = doc.documentElement
            ?: throw IllegalArgumentException("Empty CAML document")

        val topLayerEl = firstChildByLocalName(camlRoot, "CALayer")
            ?: firstDescendantByLocalName(camlRoot, "CALayer")
            ?: throw IllegalArgumentException("No root CALayer in CAML")

        val rawRoot = parseLayer(topLayerEl)
        val statesRaw = parseStates(topLayerEl)
        val transitions = parseTransitions(topLayerEl)
        val propGroups = parseParameterizedGroups(topLayerEl)
        val parallaxGroups = parseParallaxGroups(topLayerEl)

        val symmetrizedStates = symmetrizeStateOverrides(rawRoot, statesRaw)

        return CaPackage(
            name = packageName,
            caDir = caDir,
            rootLayer = rawRoot,
            states = symmetrizedStates,
            transitions = transitions,
            parameterizedProperties = propGroups,
            parallaxGroups = parallaxGroups,
        )
    }

    // ------------------------------------------------------------------ Layer Tree

    private fun parseLayer(el: Element): CaLayerNode {
        val layerClass = localName(el)
        val bounds = parseFloatList(el.getAttribute("bounds"))
        val pos = parseFloatList(el.getAttribute("position"))
        val anchor = parseFloatList(el.getAttribute("anchorPoint"))

        val bgColorAttr = parseColorAttr(el.getAttribute("backgroundColor"))
        val bgColorChild = firstChildByLocalName(el, "backgroundColor")?.let { parseColorElement(it) }
        val borderColorChild = firstChildByLocalName(el, "borderColor")?.let { parseColorElement(it) }
            ?: parseColorAttr(el.getAttribute("borderColor"))

        val contentsEl = firstChildByLocalName(el, "contents")
        val cgImageEl = contentsEl?.let { firstChildByLocalName(it, "CGImage") }
        val imageSrc = cgImageEl?.getAttribute("src")?.takeIf { it.isNotBlank() }
            ?: contentsEl?.getAttribute("src")?.takeIf { it.isNotBlank() }
            ?: contentsEl?.getAttribute("relativePath")?.trimStart('/')?.takeIf { it.isNotBlank() }

        val compFilter = firstChildByLocalName(el, "compositingFilter")
            ?.let { it.getAttribute("filter").ifBlank { it.getAttribute("name") } }
            ?.takeIf { it.isNotBlank() }

        val filters = parseFilters(el)
        val animations = parseLayerAnimations(el)

        val maskEl = firstChildByLocalName(el, "mask")
            ?.let { childElements(it).firstOrNull { c -> localName(c).endsWith("Layer") } }
        val maskLayer = maskEl?.let { parseLayer(it) }

        val sublayers = mutableListOf<CaLayerNode>()
        val sublayersEl = firstChildByLocalName(el, "sublayers")
        if (sublayersEl != null) {
            for (child in childElements(sublayersEl)) {
                val local = localName(child)
                if (local.startsWith("CA") && local.endsWith("Layer")) {
                    sublayers.add(parseLayer(child))
                }
            }
        }

        val transformAttr = el.getAttribute("transform")
        val parsedTransform = parseTransformAttr(transformAttr)
        val rotZ = parseFloatAttr(el, "transform.rotation.z", parsedTransform.rotZ)
        val rotX = parseFloatAttr(el, "transform.rotation.x", parsedTransform.rotX)
        val rotY = parseFloatAttr(el, "transform.rotation.y", parsedTransform.rotY)
        val transX = parseFloatAttr(el, "transform.translation.x", parsedTransform.transX)
        val transY = parseFloatAttr(el, "transform.translation.y", parsedTransform.transY)
        val hasScaleXY = el.getAttribute("transform.scale.xy").isNotBlank()
        val scaleXY = parseFloatAttr(el, "transform.scale.xy", 1f)
        val scaleX = parseFloatAttr(el, "transform.scale.x", if (hasScaleXY) scaleXY else parsedTransform.scaleX)
        val scaleY = parseFloatAttr(el, "transform.scale.y", if (hasScaleXY) scaleXY else parsedTransform.scaleY)
        val parsedSubTransform = parseTransformAttr(el.getAttribute("sublayerTransform"))
        val hasSubScaleXY = el.getAttribute("sublayerTransform.scale.xy").isNotBlank()
        val subScaleXY = parseFloatAttr(el, "sublayerTransform.scale.xy", 1f)
        val subScaleX = parseFloatAttr(el, "sublayerTransform.scale.x", if (hasSubScaleXY) subScaleXY else parsedSubTransform.scaleX)
        val subScaleY = parseFloatAttr(el, "sublayerTransform.scale.y", if (hasSubScaleXY) subScaleXY else parsedSubTransform.scaleY)
        val m34 = parsePerspectiveM34(el)
        val multiplyColor = firstChildByLocalName(el, "contentsMultiplyColor")?.let { parseColorElement(it) }
            ?: parseColorAttr(el.getAttribute("contentsMultiplyColor"))

        val fgColor = firstChildByLocalName(el, "foregroundColor")?.let { parseColorElement(it) }
            ?: parseColorAttr(el.getAttribute("foregroundColor"))
        val textString = el.getAttribute("string").takeIf { it.isNotBlank() }
            ?: firstChildByLocalName(el, "string")?.textContent?.takeIf { it.isNotBlank() }

        val gradientSpec = if (layerClass == "CAGradientLayer") parseGradient(el) else null
        val shapeSpec = if (layerClass == "CAShapeLayer") parseShape(el) else null
        val emitterSpec = if (layerClass == "CAEmitterLayer") parseEmitter(el) else null
        val replicatorSpec = if (layerClass == "CAReplicatorLayer") parseReplicator(el) else null

        return CaLayerNode(
            id = el.getAttribute("id").ifBlank { el.getAttribute("name") },
            name = el.getAttribute("name"),
            layerClass = layerClass,
            boundsX = bounds.getOrElse(0) { 0f },
            boundsY = bounds.getOrElse(1) { 0f },
            boundsW = bounds.getOrElse(2) { 0f },
            boundsH = bounds.getOrElse(3) { 0f },
            positionX = pos.getOrElse(0) { 0f },
            positionY = pos.getOrElse(1) { 0f },
            zPosition = parseFloatAttr(el, "zPosition", 0f),
            anchorX = anchor.getOrElse(0) { 0.5f },
            anchorY = anchor.getOrElse(1) { 0.5f },
            geometryFlipped = parseBoolAttr(el, "geometryFlipped", false),
            masksToBounds = parseBoolAttr(el, "masksToBounds", false),
            hidden = parseBoolAttr(el, "hidden", false),
            opacity = parseFloatAttr(el, "opacity", 1f),
            speed = parseFloatAttr(el, "speed", 1f),
            timeOffset = parseFloatAttr(el, "timeOffset", 0f),
            cornerRadius = parseFloatAttr(el, "cornerRadius", 0f),
            borderWidth = parseFloatAttr(el, "borderWidth", 0f),
            backgroundColor = bgColorChild ?: bgColorAttr,
            borderColor = borderColorChild,
            rotationX = rotX,
            rotationY = rotY,
            rotationZ = rotZ,
            translateX = transX,
            translateY = transY,
            scaleX = scaleX,
            scaleY = scaleY,
            sublayerScaleX = subScaleX,
            sublayerScaleY = subScaleY,
            perspectiveM34 = m34,
            contentsMultiplyColor = multiplyColor,
            imageSrc = imageSrc,
            textString = textString,
            fontSize = parseFloatAttr(el, "fontSize", 24f),
            foregroundColor = fgColor,
            compositingFilter = compFilter,
            filters = filters,
            gradient = gradientSpec,
            shape = shapeSpec,
            emitter = emitterSpec,
            replicator = replicatorSpec,
            maskLayer = maskLayer,
            animations = animations,
            sublayers = sublayers,
        )
    }

    private data class ParsedTransform(
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val transX: Float = 0f,
        val transY: Float = 0f,
        val rotX: Float = 0f,
        val rotY: Float = 0f,
        val rotZ: Float = 0f,
    )

    private fun parseTransformAttr(raw: String): ParsedTransform {
        if (raw.isBlank()) return ParsedTransform()
        var sx = 1f
        var sy = 1f
        var tx = 0f
        var ty = 0f
        var rx = 0f
        var ry = 0f
        var rz = 0f
        Regex("scale\\(\\s*([-+]?[0-9]*\\.?[0-9]+)(?:[\\s,]+([-+]?[0-9]*\\.?[0-9]+))?").find(raw)?.let { m ->
            sx = m.groupValues[1].toFloatOrNull() ?: 1f
            sy = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }?.toFloatOrNull() ?: sx
        }
        Regex("translate\\(\\s*([-+]?[0-9]*\\.?[0-9]+)[\\s,]+([-+]?[0-9]*\\.?[0-9]+)").find(raw)?.let { m ->
            tx = m.groupValues[1].toFloatOrNull() ?: 0f
            ty = m.groupValues[2].toFloatOrNull() ?: 0f
        }
        Regex("rotate\\(\\s*([-+]?[0-9]*\\.?[0-9]+)(deg)?(?:[\\s,]+([-+]?[0-9]*\\.?[0-9]+)[\\s,]+([-+]?[0-9]*\\.?[0-9]+)[\\s,]+([-+]?[0-9]*\\.?[0-9]+))?\\)")
            .findAll(raw)
            .forEach { m ->
                val angleRaw = m.groupValues[1].toFloatOrNull() ?: return@forEach
                val rad = if (m.groupValues[2] == "deg") Math.toRadians(angleRaw.toDouble()).toFloat() else angleRaw
                val ax = m.groupValues.getOrNull(3)?.toFloatOrNull() ?: 0f
                val ay = m.groupValues.getOrNull(4)?.toFloatOrNull() ?: 0f
                val az = m.groupValues.getOrNull(5)?.toFloatOrNull() ?: 1f
                when {
                    kotlin.math.abs(ax) > 0.5f -> rx += rad * kotlin.math.sign(ax)
                    kotlin.math.abs(ay) > 0.5f -> ry += rad * kotlin.math.sign(ay)
                    else -> rz += rad * if (az < 0f) -1f else 1f
                }
            }
        return ParsedTransform(scaleX = sx, scaleY = sy, transX = tx, transY = ty, rotX = rx, rotY = ry, rotZ = rz)
    }

    private fun parsePerspectiveM34(el: Element): Float {
        val raw = el.getAttribute("sublayerTransform").ifBlank { el.getAttribute("transform") }
        val match = Regex("perspective\\(\\s*([-+]?[0-9]*\\.?[0-9]+)").find(raw)
        if (match != null) {
            val d = match.groupValues[1].toFloatOrNull()
            if (d != null && d != 0f) return -1f / d
        }
        val explicit = el.getAttribute("transform.m34").toFloatOrNull()
        return explicit ?: (-1f / 1000f)
    }

    private fun parseFilters(layerEl: Element): List<CaFilterSpec> {
        val filtersEl = firstChildByLocalName(layerEl, "filters") ?: return emptyList()
        val out = mutableListOf<CaFilterSpec>()
        for (f in childElements(filtersEl)) {
            val type = f.getAttribute("filter").ifBlank { f.getAttribute("type") }.ifBlank { localName(f) }
            val name = f.getAttribute("name").ifBlank { type }
            val enabled = parseBoolAttr(f, "enabled", true)
            val radius = parseFloatAttr(f, "inputRadius", 0f)
            val amount = parseFloatAttr(f, "inputAmount", 1f)
            val angle = parseFloatAttr(f, "inputAngle", 0f)
            val colorMatrix = parseColorMatrixAttr(f.getAttribute("inputColorMatrix"))
            if (type.isNotBlank()) {
                out.add(
                    CaFilterSpec(
                        type = type,
                        name = name,
                        enabled = enabled,
                        inputRadius = radius,
                        inputAmount = amount,
                        inputAngle = angle,
                        colorMatrix = colorMatrix,
                    ),
                )
            }
        }
        return out
    }

    private fun parseColorMatrixAttr(raw: String?): List<Float>? {
        if (raw.isNullOrBlank()) return null
        val inner = raw.trim().removePrefix("matrix(").removeSuffix(")").trim()
        val nums = parseFloatList(inner)
        return if (nums.size == 20) nums else null
    }

    private fun parseGradient(el: Element): CaGradientSpec {
        val colors = mutableListOf<CaColor>()
        val colorsEl = firstChildByLocalName(el, "colors")
        if (colorsEl != null) {
            for (c in childElements(colorsEl)) {
                parseColorElement(c)?.let(colors::add)
                    ?: parseColorAttr(c.getAttribute("value").ifBlank { c.textContent })?.let(colors::add)
            }
        }
        val locations = mutableListOf<Float>()
        val locsEl = firstChildByLocalName(el, "locations")
        if (locsEl != null) {
            for (l in childElements(locsEl)) {
                l.getAttribute("value").ifBlank { l.textContent }.trim().toFloatOrNull()?.let(locations::add)
            }
        }
        val start = parseFloatList(el.getAttribute("startPoint"))
        val end = parseFloatList(el.getAttribute("endPoint"))
        val gradType = el.getAttribute("type").ifBlank {
            firstChildByLocalName(el, "type")?.getAttribute("value").orEmpty()
        }.ifBlank { "axial" }
        return CaGradientSpec(
            type = gradType,
            colors = colors,
            locations = locations,
            startX = start.getOrElse(0) { 0.5f },
            startY = start.getOrElse(1) { 0f },
            endX = end.getOrElse(0) { 0.5f },
            endY = end.getOrElse(1) { 1f },
        )
    }

    private fun parseShape(el: Element): CaShapeSpec {
        val pathEl = firstChildByLocalName(el, "path")
        val pathData = el.getAttribute("path").ifBlank {
            pathEl?.getAttribute("d")?.ifBlank { pathEl.getAttribute("value") }
                ?.ifBlank { pathEl.textContent }
                .orEmpty()
        }.trim()
        val fill = firstChildByLocalName(el, "fillColor")?.let { parseColorElement(it) }
            ?: parseColorAttr(el.getAttribute("fillColor"))
        val stroke = firstChildByLocalName(el, "strokeColor")?.let { parseColorElement(it) }
            ?: parseColorAttr(el.getAttribute("strokeColor"))
        return CaShapeSpec(
            pathData = pathData,
            fillColor = fill,
            strokeColor = stroke,
            lineWidth = parseFloatAttr(el, "lineWidth", 1f),
            lineCap = el.getAttribute("lineCap").ifBlank { "butt" },
            lineJoin = el.getAttribute("lineJoin").ifBlank { "miter" },
            strokeStart = parseFloatAttr(el, "strokeStart", 0f),
            strokeEnd = parseFloatAttr(el, "strokeEnd", 1f),
        )
    }

    private fun parseEmitter(el: Element): CaEmitterSpec {
        val ePos = parseFloatList(el.getAttribute("emitterPosition"))
        val eSize = parseFloatList(el.getAttribute("emitterSize"))
        val cells = mutableListOf<CaEmitterCellSpec>()
        val cellsEl = firstChildByLocalName(el, "emitterCells")
        if (cellsEl != null) {
            for (c in childElements(cellsEl)) {
                val imgSrc = firstChildByLocalName(c, "contents")
                    ?.let { firstChildByLocalName(it, "CGImage") }
                    ?.getAttribute("src")
                    ?.takeIf { it.isNotBlank() }
                val color = firstChildByLocalName(c, "color")?.let { parseColorElement(it) }
                    ?: parseColorAttr(c.getAttribute("color"))
                    ?: CaColor(1f, 1f, 1f, 1f)
                cells.add(
                    CaEmitterCellSpec(
                        name = c.getAttribute("name"),
                        birthRate = parseFloatAttr(c, "birthRate", 0f),
                        lifetime = parseFloatAttr(c, "lifetime", 1f).coerceAtLeast(0.05f),
                        lifetimeRange = parseFloatAttr(c, "lifetimeRange", 0f),
                        velocity = parseFloatAttr(c, "velocity", 0f),
                        velocityRange = parseFloatAttr(c, "velocityRange", 0f),
                        emissionLongitude = parseFloatAttr(c, "emissionLongitude", 0f),
                        emissionRange = parseFloatAttr(c, "emissionRange", 0f),
                        xAcceleration = parseFloatAttr(c, "xAcceleration", 0f),
                        yAcceleration = parseFloatAttr(c, "yAcceleration", 0f),
                        scale = parseFloatAttr(c, "scale", 1f),
                        scaleRange = parseFloatAttr(c, "scaleRange", 0f),
                        scaleSpeed = parseFloatAttr(c, "scaleSpeed", 0f),
                        alphaSpeed = parseFloatAttr(c, "alphaSpeed", 0f),
                        spin = parseFloatAttr(c, "spin", 0f),
                        spinRange = parseFloatAttr(c, "spinRange", 0f),
                        color = color,
                        imageSrc = imgSrc,
                    ),
                )
            }
        }
        return CaEmitterSpec(
            birthRate = parseFloatAttr(el, "birthRate", 1f),
            emitterX = ePos.getOrElse(0) { 0f },
            emitterY = ePos.getOrElse(1) { 0f },
            emitterW = eSize.getOrElse(0) { 0f },
            emitterH = eSize.getOrElse(1) { 0f },
            emitterShape = el.getAttribute("emitterShape").ifBlank { "point" },
            cells = cells,
        )
    }

    private fun parseReplicator(el: Element): CaReplicatorSpec {
        val raw = el.getAttribute("instanceTransform")
        val txMatch = Regex("translate\\(\\s*([-+]?[0-9]*\\.?[0-9]+)[\\s,]+([-+]?[0-9]*\\.?[0-9]+)").find(raw)
        val rotMatch = Regex("rotate\\(\\s*([-+]?[0-9]*\\.?[0-9]+)(deg)?").find(raw)
        val scaleMatch = Regex("scale\\(\\s*([-+]?[0-9]*\\.?[0-9]+)(?:[\\s,]+([-+]?[0-9]*\\.?[0-9]+))?").find(raw)
        val rotVal = rotMatch?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
        val rotRad = if (rotMatch?.groupValues?.get(2) == "deg") Math.toRadians(rotVal.toDouble()).toFloat() else rotVal
        val sx = scaleMatch?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
        val sy = scaleMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }?.toFloatOrNull() ?: sx
        return CaReplicatorSpec(
            instanceCount = parseFloatAttr(el, "instanceCount", 1f).toInt().coerceIn(1, 64),
            offsetX = txMatch?.groupValues?.get(1)?.toFloatOrNull() ?: 0f,
            offsetY = txMatch?.groupValues?.get(2)?.toFloatOrNull() ?: 0f,
            rotationZ = rotRad,
            scaleX = sx,
            scaleY = sy,
            alphaOffset = parseFloatAttr(el, "instanceAlphaOffset", 0f),
        )
    }

    private fun parseLayerAnimations(layerEl: Element): List<CaKeyframeAnimation> {
        val animsEl = firstChildByLocalName(layerEl, "animations") ?: return emptyList()
        val out = mutableListOf<CaKeyframeAnimation>()
        for (a in childElements(animsEl)) {
            if (localName(a) != "animation") continue
            val type = a.getAttribute("type")
            val keyPath = a.getAttribute("keyPath")
            if (keyPath.isBlank()) continue
            val beginTime = parseFloatAttr(a, "beginTime", 0f)
            val duration = parseFloatAttr(a, "duration", 1f).coerceAtLeast(0.01f)
            val speed = parseFloatAttr(a, "speed", 1f)
            val autoreverses = parseBoolAttr(a, "autoreverses", false)
            val repeatRaw = a.getAttribute("repeatCount")
            val repeatCount = when {
                repeatRaw.equals("inf", ignoreCase = true) || repeatRaw.equals("infinity", ignoreCase = true) ->
                    Float.POSITIVE_INFINITY
                repeatRaw.isBlank() -> 1f
                else -> repeatRaw.toFloatOrNull() ?: 1f
            }
            val calcMode = a.getAttribute("calculationMode").ifBlank { "linear" }

            val values = mutableListOf<Float>()
            val valuesEl = firstChildByLocalName(a, "values")
            if (valuesEl != null) {
                for (v in childElements(valuesEl)) {
                    v.getAttribute("value").toFloatOrNull()?.let(values::add)
                }
            } else if (type == "CABasicAnimation") {
                val from = a.getAttribute("fromValue").toFloatOrNull()
                val to = a.getAttribute("toValue").toFloatOrNull()
                if (from != null && to != null) {
                    values.add(from)
                    values.add(to)
                }
            }

            val keyTimes = mutableListOf<Float>()
            val ktEl = firstChildByLocalName(a, "keyTimes")
            if (ktEl != null) {
                for (v in childElements(ktEl)) {
                    v.getAttribute("value").toFloatOrNull()?.let(keyTimes::add)
                }
            }

            if (values.size >= 2) {
                out.add(
                    CaKeyframeAnimation(
                        key = a.getAttribute("key").ifBlank { keyPath },
                        keyPath = keyPath,
                        values = values,
                        keyTimes = keyTimes,
                        beginTime = beginTime,
                        duration = duration,
                        speed = speed,
                        autoreverses = autoreverses,
                        repeatCount = repeatCount,
                        calculationMode = calcMode,
                    ),
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------ States & Transitions

    private fun parseStates(rootLayerEl: Element): Map<String, LkStateDefinition> {
        val statesEl = firstChildByLocalName(rootLayerEl, "states") ?: return emptyMap()
        val result = LinkedHashMap<String, LkStateDefinition>()
        for (stateEl in childElements(statesEl)) {
            if (localName(stateEl) != "LKState") continue
            val stateName = stateEl.getAttribute("name").trim()
            if (stateName.isEmpty()) continue
            val overrides = mutableListOf<LkStateOverride>()
            val imageOverrides = LinkedHashMap<String, String>()
            val elementsEl = firstChildByLocalName(stateEl, "elements")
            if (elementsEl != null) {
                for (ov in childElements(elementsEl)) {
                    if (localName(ov) != "LKStateSetValue") continue
                    val targetId = ov.getAttribute("targetId").trim()
                    val keyPath = ov.getAttribute("keyPath").trim()
                    val valueEl = firstChildByLocalName(ov, "value")
                    if (targetId.isEmpty() || keyPath.isEmpty()) continue
                    if (keyPath == "contents") {
                        val src = valueEl?.getAttribute("src")?.takeIf { it.isNotBlank() }
                            ?: valueEl?.getAttribute("relativePath")?.trimStart('/')?.takeIf { it.isNotBlank() }
                            ?: ov.getAttribute("src").takeIf { it.isNotBlank() }
                        if (src != null) {
                            imageOverrides[targetId] = src
                        }
                        continue
                    }
                    if (keyPath == "contentsMultiplyColor") {
                        val color = valueEl?.let { parseColorElement(it) } ?: parseColorAttr(ov.getAttribute("value"))
                        if (color != null) {
                            overrides.add(LkStateOverride(targetId, "contentsMultiplyColor.r", color.r))
                            overrides.add(LkStateOverride(targetId, "contentsMultiplyColor.g", color.g))
                            overrides.add(LkStateOverride(targetId, "contentsMultiplyColor.b", color.b))
                        }
                        continue
                    }
                    if (keyPath.endsWith(".inputColorMatrix") || keyPath == "inputColorMatrix") {
                        val rawMat = valueEl?.getAttribute("value")?.ifBlank { valueEl.textContent }
                            ?: ov.getAttribute("value")
                        val mat = parseColorMatrixAttr(rawMat)
                        if (mat != null) {
                            for (i in 0 until 20) {
                                overrides.add(LkStateOverride(targetId, "colorMatrix.$i", mat[i]))
                            }
                        }
                        continue
                    }
                    val numVal = valueEl?.getAttribute("value")?.toFloatOrNull()
                        ?: ov.getAttribute("value").toFloatOrNull()
                    if (numVal != null) {
                        overrides.add(LkStateOverride(targetId, keyPath, numVal))
                    }
                }
            }
            result[stateName] = LkStateDefinition(stateName, overrides, imageOverrides)
        }
        return result
    }

    private fun parseTransitions(rootLayerEl: Element): List<LkStateTransition> {
        val transEl = firstChildByLocalName(rootLayerEl, "stateTransitions") ?: return emptyList()
        val result = mutableListOf<LkStateTransition>()
        for (tr in childElements(transEl)) {
            if (localName(tr) != "LKStateTransition") continue
            val from = tr.getAttribute("fromState").ifBlank { "*" }
            val to = tr.getAttribute("toState").ifBlank { "*" }
            val elements = mutableListOf<LkTransitionElement>()
            val elemsEl = firstChildByLocalName(tr, "elements")
            if (elemsEl != null) {
                for (el in childElements(elemsEl)) {
                    if (localName(el) != "LKStateTransitionElement") continue
                    val targetId = el.getAttribute("targetId").trim()
                    val key = el.getAttribute("key").ifBlank { el.getAttribute("keyPath") }.trim()
                    val animEl = firstChildByLocalName(el, "animation")
                    val kp = animEl?.getAttribute("keyPath")?.takeIf { it.isNotBlank() } ?: key
                    if (targetId.isEmpty() || kp.isEmpty()) continue
                    val spring = if (animEl != null && animEl.getAttribute("type") == "CASpringAnimation") {
                        CaSpringSpec(
                            mass = parseFloatAttr(animEl, "mass", 1f).coerceAtLeast(0.05f),
                            stiffness = parseFloatAttr(animEl, "stiffness", 260f).coerceAtLeast(10f),
                            damping = parseFloatAttr(animEl, "damping", 28f).coerceAtLeast(1f),
                            initialVelocity = parseFloatAttr(animEl, "velocity", 0f),
                            duration = parseFloatAttr(animEl, "duration", 0.8f),
                        )
                    } else {
                        val dur = animEl?.let { parseFloatAttr(it, "duration", 0.5f) } ?: 0.5f
                        CaSpringSpec(mass = 1f, stiffness = 260f, damping = 30f, duration = dur)
                    }
                    when {
                        kp == "contentsMultiplyColor" -> {
                            elements.add(LkTransitionElement(targetId, "contentsMultiplyColor.r", spring))
                            elements.add(LkTransitionElement(targetId, "contentsMultiplyColor.g", spring))
                            elements.add(LkTransitionElement(targetId, "contentsMultiplyColor.b", spring))
                        }
                        kp.endsWith(".inputColorMatrix") || kp == "inputColorMatrix" -> {
                            for (i in 0 until 20) {
                                elements.add(LkTransitionElement(targetId, "colorMatrix.$i", spring))
                            }
                        }
                        else -> elements.add(LkTransitionElement(targetId, kp, spring))
                    }
                }
            }
            result.add(LkStateTransition(from, to, elements))
        }
        return result
    }

    private fun symmetrizeStateOverrides(
        rootLayer: CaLayerNode,
        states: Map<String, LkStateDefinition>,
    ): Map<String, LkStateDefinition> {
        if (states.isEmpty()) return states
        val layerById = HashMap<String, CaLayerNode>()
        fun collect(node: CaLayerNode) {
            if (node.id.isNotEmpty()) layerById[node.id] = node
            node.maskLayer?.let(::collect)
            node.sublayers.forEach(::collect)
        }
        collect(rootLayer)

        val allPairs = LinkedHashSet<Pair<String, String>>()
        val allImageTargets = LinkedHashSet<String>()
        for (st in states.values) {
            for (ov in st.overrides) {
                if (ov.keyPath.startsWith("colorMatrix.")) {
                    val baseNode = layerById[ov.targetId]
                    if (baseNode?.activeColorMatrix == null) continue
                }
                allPairs.add(ov.targetId to ov.keyPath)
            }
            allImageTargets.addAll(st.imageOverrides.keys)
        }
        if (allPairs.isEmpty() && allImageTargets.isEmpty()) return states

        val out = LinkedHashMap<String, LkStateDefinition>(states.size)
        for ((name, def) in states) {
            val map = LinkedHashMap<Pair<String, String>, LkStateOverride>()
            for (ov in def.overrides) {
                if (ov.keyPath.startsWith("colorMatrix.")) {
                    val baseNode = layerById[ov.targetId]
                    if (baseNode?.activeColorMatrix == null) continue
                }
                map[ov.targetId to ov.keyPath] = ov
            }
            for (pair in allPairs) {
                if (pair !in map) {
                    val baseNode = layerById[pair.first]
                    val baseVal = baseNode?.basePropertyValue(pair.second)
                    if (baseVal != null) {
                        map[pair] = LkStateOverride(pair.first, pair.second, baseVal)
                    }
                }
            }
            val imgMap = LinkedHashMap<String, String>(def.imageOverrides)
            for (tid in allImageTargets) {
                if (tid !in imgMap) {
                    val baseImg = layerById[tid]?.imageSrc
                    if (!baseImg.isNullOrBlank()) {
                        imgMap[tid] = baseImg
                    }
                }
            }
            out[name] = LkStateDefinition(name, map.values.toList(), imgMap)
        }
        return out
    }

    // ------------------------------------------------------------------ ParameterizedCA

    private fun parseParameterizedGroups(rootLayerEl: Element): List<ParameterizedProperty> {
        val styleEl = firstChildByLocalName(rootLayerEl, "style") ?: return emptyList()
        val groupsEl = firstChildByLocalName(styleEl, "wallpaperPropertyGroups") ?: return emptyList()
        val out = mutableListOf<ParameterizedProperty>()
        for (dict in childElements(groupsEl)) {
            val props = readSimpleDict(dict)
            val targetId = props["targetId"] ?: props["layerName"] ?: continue
            val keyPath = props["keyPath"] ?: continue
            val sleepVal = (props["v_sleep"] ?: props["sleep"])?.toFloatOrNull()
            val lockVal = (props["v_lock"] ?: props["locked"])?.toFloatOrNull()
            val homeVal = (props["v_home"] ?: props["unlock"])?.toFloatOrNull()
            if (sleepVal != null || lockVal != null || homeVal != null) {
                out.add(ParameterizedProperty(targetId, keyPath, sleepVal, lockVal, homeVal))
            }
        }
        return out
    }

    private fun parseParallaxGroups(rootLayerEl: Element): List<ParallaxGroup> {
        val styleEl = firstChildByLocalName(rootLayerEl, "style") ?: return emptyList()
        val groupsEl = firstChildByLocalName(styleEl, "wallpaperParallaxGroups") ?: return emptyList()
        val out = mutableListOf<ParallaxGroup>()
        for (dict in childElements(groupsEl)) {
            val props = readSimpleDict(dict)
            val targetId = props["targetId"] ?: props["layerName"] ?: continue
            val keyPath = props["keyPath"] ?: continue
            val axis = props["axis"] ?: "tilt"
            val minV = (props["mapMinTo"] ?: props["minValue"])?.toFloatOrNull() ?: -10f
            val maxV = (props["mapMaxTo"] ?: props["maxValue"])?.toFloatOrNull() ?: 10f
            out.add(ParallaxGroup(targetId, keyPath, axis, minV, maxV))
        }
        return out
    }

    private fun readSimpleDict(el: Element): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            map[a.nodeName] = a.nodeValue
        }
        for (c in childElements(el)) {
            val name = localName(c)
            val v = c.getAttribute("value").ifBlank { c.textContent.trim() }
            if (v.isNotEmpty()) map[name] = v
        }
        return map
    }

    // ------------------------------------------------------------------ Helpers

    private fun localName(el: Element): String = el.localName ?: el.tagName.substringAfter(':')

    private fun childElements(parent: Element): List<Element> {
        val list = ArrayList<Element>()
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) list.add(child as Element)
            child = child.nextSibling
        }
        return list
    }

    private fun firstChildByLocalName(parent: Element, name: String): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                if (localName(el) == name) return el
            }
            child = child.nextSibling
        }
        return null
    }

    private fun firstDescendantByLocalName(parent: Element, name: String): Element? {
        val nodes = parent.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val n = nodes.item(i) as? Element ?: continue
            if (localName(n) == name) return n
        }
        return null
    }

    private fun parseFloatList(raw: String?): List<Float> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.trim().split(Regex("[\\s,;]+")).mapNotNull { it.toFloatOrNull() }
    }

    private fun parseFloatAttr(el: Element, name: String, defaultValue: Float): Float {
        val raw = el.getAttribute(name)
        if (raw.isBlank()) return defaultValue
        return raw.trim().toFloatOrNull() ?: defaultValue
    }

    private fun parseBoolAttr(el: Element, name: String, defaultValue: Boolean): Boolean {
        val raw = el.getAttribute(name)
        if (raw.isBlank()) return defaultValue
        return raw == "1" || raw.equals("true", ignoreCase = true)
    }

    private fun parseColorAttr(raw: String?): CaColor? {
        val parts = parseFloatList(raw)
        if (parts.size < 3) return null
        return CaColor(parts[0], parts[1], parts[2], parts.getOrElse(3) { 1f })
    }

    private fun parseColorElement(el: Element): CaColor? {
        val parts = parseFloatList(el.getAttribute("value"))
        if (parts.size < 3) return null
        val alpha = el.getAttribute("opacity").toFloatOrNull() ?: parts.getOrElse(3) { 1f }
        return CaColor(parts[0], parts[1], parts[2], alpha)
    }
}

fun CaLayerNode.basePropertyValue(keyPath: String): Float? = when (keyPath) {
    "position.x" -> positionX
    "position.y" -> positionY
    "bounds.size.width" -> boundsW
    "bounds.size.height" -> boundsH
    "bounds.origin.x" -> boundsX
    "bounds.origin.y" -> boundsY
    "opacity" -> opacity
    "zPosition" -> zPosition
    "cornerRadius" -> cornerRadius
    "borderWidth" -> borderWidth
    "speed" -> speed
    "timeOffset" -> timeOffset
    "birthRate" -> emitter?.birthRate ?: 1f
    "strokeStart" -> shape?.strokeStart ?: 0f
    "strokeEnd" -> shape?.strokeEnd ?: 1f
    "transform.rotation.z", "transform.rotation" -> rotationZ
    "transform.rotation.x" -> rotationX
    "transform.rotation.y" -> rotationY
    "transform.translation.x" -> translateX
    "transform.translation.y" -> translateY
    "transform.scale.x", "transform.scale.xy", "transform.scale" -> scaleX
    "transform.scale.y" -> scaleY
    "sublayerTransform.scale.x", "sublayerTransform.scale.xy", "sublayerTransform.scale" -> sublayerScaleX
    "sublayerTransform.scale.y" -> sublayerScaleY
    "contentsMultiplyColor.r" -> contentsMultiplyColor?.r ?: 1f
    "contentsMultiplyColor.g" -> contentsMultiplyColor?.g ?: 1f
    "contentsMultiplyColor.b" -> contentsMultiplyColor?.b ?: 1f
    "anchorPoint.x" -> anchorX
    "anchorPoint.y" -> anchorY
    "hidden" -> if (hidden) 1f else 0f
    else -> if (keyPath.startsWith("colorMatrix.")) {
        val idx = keyPath.substringAfter("colorMatrix.").toIntOrNull()
        if (idx != null && idx in 0 until 20) {
            activeColorMatrix?.getOrNull(idx) ?: CaLayerNode.IDENTITY_COLOR_MATRIX[idx]
        } else {
            null
        }
    } else {
        null
    }
}
