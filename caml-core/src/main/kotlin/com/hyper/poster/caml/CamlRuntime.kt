package com.hyper.poster.caml

import java.util.EnumMap
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Stateful runtime evaluator for a single [CaPackage].
 *
 * Drives:
 *  - Discrete multi-state transitions (3-state Sleep/Locked/Unlock & 6-state Light/Dark)
 *    with per-property CASpringAnimation velocity-inheriting interruption;
 *  - Continuous 1:1 lockscreen drag scrubbing between Locked and Unlock;
 *  - ParameterizedCA 3-endpoint interpolation (v_sleep / v_lock / v_home);
 *  - Continuous child-layer CAKeyframeAnimation loops with automatic SLEEP (AOD) freeze.
 */
class CaPackageRuntime(val pkg: CaPackage) {

    private class SpringEntry(
        val targetId: String,
        val keyPath: String,
        val spring: SpringScalar,
    )

    private class ScrubEntry(
        val targetId: String,
        val keyPath: String,
        val v0: Float,
        val v1: Float,
        var spring: SpringScalar?,
    )

    private val springsByLayer = HashMap<String, HashMap<String, SpringScalar>>()
    private val springEntries = ArrayList<SpringEntry>()
    private val scrubTableCache = EnumMap<PosterAppearance, Array<ScrubEntry>>(PosterAppearance::class.java)
    private val parallaxByTarget: Map<String, List<ParallaxGroup>> = if (pkg.parallaxGroups.isEmpty()) {
        emptyMap()
    } else {
        val map = HashMap<String, ArrayList<ParallaxGroup>>()
        for (pg in pkg.parallaxGroups) {
            map.getOrPut(pg.targetId) { ArrayList(2) }.add(pg)
        }
        map
    }
    private var currentStateName: String? = null
    private var currentImageOverrides: Map<String, String> = emptyMap()
    private var currentPosterState: PosterState = PosterState.LOCKED
    private var currentAppearance: PosterAppearance = PosterAppearance.DARK
    private var elapsedTimeSec: Double = 0.0
    private var lastScrubRatio: Float = 0f
    private var lastScrubTimeSec: Double = -1.0
    private var isScrubbing: Boolean = false
    private var gyroPitch: Float = 0f
    private var gyroRoll: Float = 0f

    private fun getSpring(targetId: String, keyPath: String): SpringScalar? =
        springsByLayer[targetId]?.get(keyPath)

    private fun getOrCreateSpring(
        targetId: String,
        keyPath: String,
        initialValue: Float,
        mass: Float = 1f,
        stiffness: Float = 240f,
        damping: Float = 26f,
    ): SpringScalar {
        val byKey = springsByLayer.getOrPut(targetId) { HashMap(4) }
        byKey[keyPath]?.let { return it }
        val sp = SpringScalar(
            initialValue = initialValue,
            mass = mass,
            stiffness = stiffness,
            damping = damping,
        )
        byKey[keyPath] = sp
        springEntries.add(SpringEntry(targetId, keyPath, sp))
        return sp
    }

    fun setGyroTilt(pitchNormalized: Float, rollNormalized: Float) {
        gyroPitch = pitchNormalized.coerceIn(-1f, 1f)
        gyroRoll = rollNormalized.coerceIn(-1f, 1f)
    }

    /**
     * Resolves `"Locked Dark"` / `"Locked Light"` / `"Locked"` as well as official Apple
     * iOS 17+ orientation-qualified state names (`"Sleep PortraitUp"`, `"Lock PortraitUp"`, `"Home PortraitUp"`).
     */
    fun resolveStateName(state: PosterState, appearance: PosterAppearance): String? {
        val bases = when (state) {
            PosterState.SLEEP -> listOf("Sleep", "Sleep PortraitUp", "AOD")
            PosterState.LOCKED -> listOf("Locked", "Lock", "Lock PortraitUp", "Locked PortraitUp")
            PosterState.UNLOCK -> listOf("Unlock", "Home", "Home PortraitUp", "Unlock PortraitUp")
        }
        val app = when (appearance) {
            PosterAppearance.LIGHT -> "Light"
            PosterAppearance.DARK -> "Dark"
        }
        for (base in bases) {
            val qualified = "$base $app"
            if (pkg.states.containsKey(qualified)) return qualified
        }
        for (base in bases) {
            if (pkg.states.containsKey(base)) return base
        }
        for (base in bases) {
            val qualified = "$base $app"
            pkg.states.keys.firstOrNull { it.equals(qualified, ignoreCase = true) }?.let { return it }
            pkg.states.keys.firstOrNull { it.equals(base, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    fun setState(
        state: PosterState,
        appearance: PosterAppearance,
        immediate: Boolean = false,
    ) {
        val prevStateName = currentStateName
        val prevPosterState = currentPosterState
        currentPosterState = state
        currentAppearance = appearance
        isScrubbing = false
        lastScrubTimeSec = -1.0

        val slowSleepLock = !immediate && (
            (prevPosterState == PosterState.SLEEP && state == PosterState.LOCKED) ||
                state == PosterState.SLEEP
            )

        if (pkg.parameterizedProperties.isNotEmpty()) {
            val targetStage = when (state) {
                PosterState.SLEEP -> -1f
                PosterState.LOCKED -> 0f
                PosterState.UNLOCK -> 1f
            }
            applyParameterizedStage(targetStage, immediate = immediate, slowSleepLock = slowSleepLock)
            return
        }

        val nextName = resolveStateName(state, appearance) ?: return
        val nextDef = pkg.states[nextName] ?: return
        currentStateName = nextName
        currentImageOverrides = nextDef.imageOverrides

        for (ov in nextDef.overrides) {
            val rawSpringSpec = findSpringSpec(prevStateName, nextName, ov.targetId, ov.keyPath)
            val springSpec = paceSpringSpec(rawSpringSpec, slowSleepLock)
            val existing = getSpring(ov.targetId, ov.keyPath)
            if (existing == null) {
                val baseVal = pkg.allLayerIds[ov.targetId]?.basePropertyValue(ov.keyPath) ?: ov.value
                val sp = getOrCreateSpring(
                    targetId = ov.targetId,
                    keyPath = ov.keyPath,
                    initialValue = if (immediate) ov.value else baseVal,
                    mass = springSpec.mass,
                    stiffness = springSpec.stiffness,
                    damping = springSpec.damping,
                )
                if (!immediate) sp.setTarget(ov.value)
            } else {
                existing.mass = springSpec.mass
                existing.stiffness = springSpec.stiffness
                existing.damping = springSpec.damping
                if (immediate) {
                    existing.snapTo(ov.value)
                } else {
                    existing.setTarget(ov.value)
                }
            }
        }
    }

    private fun getOrBuildScrubTable(appearance: PosterAppearance): Array<ScrubEntry>? {
        scrubTableCache[appearance]?.let { return it }
        val lockedName = resolveStateName(PosterState.LOCKED, appearance) ?: return null
        val unlockName = resolveStateName(PosterState.UNLOCK, appearance) ?: return null
        val lockedDef = pkg.states[lockedName] ?: return null
        val unlockDef = pkg.states[unlockName] ?: return null

        val lockedMap = HashMap<Pair<String, String>, Float>(lockedDef.overrides.size * 2)
        for (ov in lockedDef.overrides) lockedMap[ov.targetId to ov.keyPath] = ov.value
        val unlockMap = HashMap<Pair<String, String>, Float>(unlockDef.overrides.size * 2)
        for (ov in unlockDef.overrides) unlockMap[ov.targetId to ov.keyPath] = ov.value

        val keys = LinkedHashSet<Pair<String, String>>(lockedMap.size + unlockMap.size)
        keys.addAll(lockedMap.keys)
        keys.addAll(unlockMap.keys)

        val table = Array(keys.size) { index ->
            // Placeholder filled in single pass below
            ScrubEntry("", "", 0f, 0f, null)
        }
        var i = 0
        for (key in keys) {
            val baseVal = pkg.allLayerIds[key.first]?.basePropertyValue(key.second) ?: 0f
            val v0 = lockedMap[key] ?: baseVal
            val v1 = unlockMap[key] ?: baseVal
            table[i++] = ScrubEntry(key.first, key.second, v0, v1, getSpring(key.first, key.second))
        }
        scrubTableCache[appearance] = table
        return table
    }

    /**
     * Continuously scrubs all animated properties 1:1 between `Locked` (ratio = 0) and
     * `Unlock` (ratio = 1) while the user drags upward on the lockscreen.
     */
    fun scrubUnlockRatio(ratio: Float, appearance: PosterAppearance, dtSec: Float = 1f / 120f) {
        val t = ratio.coerceIn(0f, 1f)
        currentAppearance = appearance

        if (pkg.parameterizedProperties.isNotEmpty()) {
            applyParameterizedStage(t, immediate = true)
            return
        }

        val table = getOrBuildScrubTable(appearance) ?: return

        val deltaT = if (isScrubbing && lastScrubTimeSec >= 0.0) dtSec.coerceIn(0.004f, 0.05f) else 0f
        val dRatio = if (isScrubbing && deltaT > 0f) (t - lastScrubRatio) / deltaT else 0f
        lastScrubRatio = t
        lastScrubTimeSec = elapsedTimeSec
        isScrubbing = true

        for (i in table.indices) {
            val e = table[i]
            val interp = e.v0 + (e.v1 - e.v0) * t
            val vel = ((e.v1 - e.v0) * dRatio).coerceIn(-4000f, 4000f)
            val sp = e.spring ?: getOrCreateSpring(e.targetId, e.keyPath, interp).also { e.spring = it }
            sp.snapTo(interp, initialVelocity = vel)
        }
    }

    /**
     * Advances springs and continuous keyframe clock by [dtSec].
     * @return true if another VSync frame is needed; false when completely settled (0% idle GPU).
     */
    fun step(dtSec: Float): Boolean {
        val dt = dtSec.coerceIn(0f, 0.05f)
        var anySpringMoving = false
        for (i in 0 until springEntries.size) {
            if (springEntries[i].spring.step(dt)) {
                anySpringMoving = true
            }
        }

        val sleeping = currentPosterState == PosterState.SLEEP
        if (!sleeping || anySpringMoving) {
            elapsedTimeSec += dt.toDouble()
        }

        // In SLEEP (AOD), strictly stop rendering once transition springs converge (iOS speed=0 freeze).
        if (sleeping) {
            return anySpringMoving
        }
        return anySpringMoving || pkg.hasContinuousAnimations
    }

    /**
     * Returns true while geometric or time-scrubbed state-transition springs
     * (position/bounds/scale/rotation/timeOffset) still have noticeable displacement or velocity —
     * used to keep AOD <-> Lockscreen transitions rendered on a single unified surface until
     * motion settles so dual-surface lag can never ghost.
     */
    fun hasSignificantGeometricMotion(): Boolean {
        for (i in 0 until springEntries.size) {
            val entry = springEntries[i]
            val sp = entry.spring
            if (sp.isSettled) continue
            val kp = entry.keyPath
            val isOpacityOrSpeed = kp == "opacity" ||
                kp == "speed" ||
                kp == "hidden" ||
                kp == "birthRate" ||
                kp.startsWith("contentsMultiplyColor") ||
                kp.startsWith("colorMatrix.")
            if (isOpacityOrSpeed) continue
            val posThreshold: Float
            val velThreshold: Float
            when {
                kp == "timeOffset" -> {
                    posThreshold = 0.004f
                    velThreshold = 0.04f
                }
                kp.contains("scale") || kp.contains("rotation") -> {
                    posThreshold = 0.002f
                    velThreshold = 0.03f
                }
                else -> {
                    posThreshold = 0.35f
                    velThreshold = 4.0f
                }
            }
            if (kotlin.math.abs(sp.value - sp.target) > posThreshold ||
                kotlin.math.abs(sp.velocity) > velThreshold
            ) {
                return true
            }
        }
        return false
    }

    /** Resolves the active image source for [layer], honoring state-level `contents` overrides (e.g. iOS 17 Light/Dark). */
    fun imageSrc(layer: CaLayerNode): String? =
        currentImageOverrides[layer.id] ?: layer.imageSrc

    /** Returns true if [keyPath] on [layer] is currently driven by a state spring, keyframe animation, or parallax group. */
    fun hasDynamicProperty(layer: CaLayerNode, keyPath: String): Boolean {
        if (getSpring(layer.id, keyPath) != null) return true
        val anims = layer.animations
        for (i in 0 until anims.size) {
            if (anims[i].keyPath == keyPath) return true
        }
        if (currentPosterState != PosterState.SLEEP && parallaxByTarget.isNotEmpty()) {
            val byId = parallaxByTarget[layer.id]
            if (byId != null) {
                for (i in 0 until byId.size) {
                    if (byId[i].keyPath == keyPath) return true
                }
            }
            if (layer.name != layer.id) {
                val byName = parallaxByTarget[layer.name]
                if (byName != null) {
                    for (i in 0 until byName.size) {
                        if (byName[i].keyPath == keyPath) return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Evaluates an Android-ready 4x5 [FloatArray] color matrix (translation column scaled to 0..255)
     * if [layer] has an enabled `colorMatrix` CAFilter whose current matrix differs from identity.
     */
    fun colorMatrix(layer: CaLayerNode): FloatArray? {
        val base = layer.activeColorMatrix ?: return null
        val out = FloatArray(20)
        var nonIdentity = false
        for (i in 0 until 20) {
            val v = property(layer, "colorMatrix.$i", base[i])
            val id = CaLayerNode.IDENTITY_COLOR_MATRIX[i]
            if (kotlin.math.abs(v - id) > 0.002f) nonIdentity = true
            out[i] = if (i == 4 || i == 9 || i == 14 || i == 19) v * 255f else v
        }
        return if (nonIdentity) out else null
    }

    private fun applyParallaxList(groups: List<ParallaxGroup>, keyPath: String, initialValue: Float): Float {
        var value = initialValue
        for (i in 0 until groups.size) {
            val pg = groups[i]
            if (pg.keyPath == keyPath) {
                val axisInput = when (pg.axis.lowercase()) {
                    "x", "roll", "horizontal" -> gyroRoll
                    "y", "pitch", "vertical" -> gyroPitch
                    else -> if (keyPath.endsWith(".x")) gyroRoll else gyroPitch
                }
                val t = (axisInput + 1f) * 0.5f
                value += pg.minValue + (pg.maxValue - pg.minValue) * t
            }
        }
        return value
    }

    /** Evaluates the final animated value of [keyPath] on [layer] for the current frame. */
    fun property(layer: CaLayerNode, keyPath: String, baseValue: Float): Float {
        var value = getSpring(layer.id, keyPath)?.value ?: baseValue

        // Apply ParameterizedCA gyroscope parallax offsets if present and awake
        if (currentPosterState != PosterState.SLEEP && parallaxByTarget.isNotEmpty()) {
            parallaxByTarget[layer.id]?.let { value = applyParallaxList(it, keyPath, value) }
            if (layer.name != layer.id) {
                parallaxByTarget[layer.name]?.let { value = applyParallaxList(it, keyPath, value) }
            }
        }

        val anims = layer.animations
        var anim: CaKeyframeAnimation? = null
        for (i in 0 until anims.size) {
            val a = anims[i]
            if (a.keyPath == keyPath) {
                anim = a
                break
            }
        }
        if (anim == null || anim.values.size < 2 || anim.duration <= 0f) return value

        // Walk up ancestor chain for Core Animation speed & timeOffset inheritance
        // (Apple stock wallpapers like iPhone 15 Pro Titanium use speed=0 + timeOffset scrubbing).
        var inheritedSpeed = 1f
        var inheritedTimeOffset = 0f
        var cur: CaLayerNode? = layer
        var depth = 0
        while (cur != null && depth < 16) {
            val layerSprings = springsByLayer[cur.id]
            inheritedSpeed *= (layerSprings?.get("speed")?.value ?: cur.speed)
            inheritedTimeOffset += (layerSprings?.get("timeOffset")?.value ?: cur.timeOffset)
            val pid = pkg.parentIds[cur.id]
            cur = if (pid != null) pkg.allLayerIds[pid] else null
            depth++
        }

        val effectiveSpeed = inheritedSpeed * anim.speed
        if (effectiveSpeed <= 0f) {
            // Scrubbed animation driven by timeOffset (fillMode=both): evaluates directly at (timeOffset - beginTime).
            val localTime = (inheritedTimeOffset - anim.beginTime).toDouble()
            return evaluateScrubbedKeyframe(anim, localTime)
        }

        if (currentPosterState == PosterState.SLEEP && !hasActiveSpring(layer.id, keyPath)) {
            return value
        }
        val kfVal = evaluateKeyframe(anim, elapsedTimeSec * effectiveSpeed.toDouble() + inheritedTimeOffset.toDouble())
        val delta = kfVal - anim.values[0]
        return value + delta
    }

    private fun evaluateScrubbedKeyframe(anim: CaKeyframeAnimation, localTimeSec: Double): Float {
        val dur = anim.duration.toDouble()
        if (dur <= 0.0) return anim.values[0]
        val phase = (localTimeSec / dur).toFloat().coerceIn(0f, 1f)
        return sampleKeyframeValues(anim, phase)
    }

    private fun hasActiveSpring(layerId: String, keyPath: String): Boolean {
        val sp = getSpring(layerId, keyPath) ?: return false
        return !sp.isSettled
    }

    private fun evaluateKeyframe(anim: CaKeyframeAnimation, localTimeSec: Double): Float {
        val dur = anim.duration.toDouble()
        if (dur <= 0.0) return anim.values[0]
        val totalCycles = localTimeSec / dur
        val clampedCycles = if (anim.repeatCount.isInfinite()) {
            totalCycles
        } else {
            totalCycles.coerceAtMost(anim.repeatCount.toDouble())
        }
        val cycleIdx = floor(clampedCycles).toLong()
        var phase = (clampedCycles - floor(clampedCycles)).toFloat().coerceIn(0f, 1f)
        if (anim.autoreverses && (cycleIdx % 2L) == 1L) {
            phase = 1f - phase
        }
        return sampleKeyframeValues(anim, phase)
    }

    private fun sampleKeyframeValues(anim: CaKeyframeAnimation, phase: Float): Float {
        val vals = anim.values
        val n = vals.size
        if (n == 1) return vals[0]
        val hasExplicitTimes = anim.keyTimes.size == n
        val discrete = anim.calculationMode.equals("discrete", ignoreCase = true)
        if (!hasExplicitTimes) {
            if (phase <= 0f) return vals[0]
            if (phase >= 1f) return vals[n - 1]
            val scaled = phase * (n - 1)
            val idx = scaled.toInt().coerceIn(0, n - 2)
            if (discrete) return vals[idx]
            val f = (scaled - idx).coerceIn(0f, 1f)
            return vals[idx] + (vals[idx + 1] - vals[idx]) * f
        }
        val times = anim.keyTimes
        if (phase <= times[0]) return vals[0]
        if (phase >= times[n - 1]) return vals[n - 1]
        for (i in 0 until n - 1) {
            val t0 = times[i]
            val t1 = times[i + 1]
            if (phase in t0..t1) {
                if (discrete) return vals[i]
                val seg = (t1 - t0).coerceAtLeast(1e-5f)
                val f = ((phase - t0) / seg).coerceIn(0f, 1f)
                return vals[i] + (vals[i + 1] - vals[i]) * f
            }
        }
        return vals[n - 1]
    }

    private fun applyParameterizedStage(stage: Float, immediate: Boolean, slowSleepLock: Boolean = false) {
        val targetK = if (slowSleepLock) SLEEP_LOCK_STAGE_STIFFNESS else DEFAULT_STAGE_STIFFNESS
        val targetC = if (slowSleepLock) SLEEP_LOCK_STAGE_DAMPING else DEFAULT_STAGE_DAMPING
        for (prop in pkg.parameterizedProperties) {
            val baseVal = pkg.allLayerIds[prop.targetId]?.basePropertyValue(prop.keyPath) ?: 0f
            val vSleep = prop.sleepValue ?: prop.lockValue ?: baseVal
            val vLock = prop.lockValue ?: baseVal
            val vHome = prop.homeValue ?: vLock
            val target = if (stage < 0f) {
                val t = (stage + 1f).coerceIn(0f, 1f)
                vSleep + (vLock - vSleep) * t
            } else {
                val t = stage.coerceIn(0f, 1f)
                vLock + (vHome - vLock) * t
            }
            val sp = getOrCreateSpring(
                targetId = prop.targetId,
                keyPath = prop.keyPath,
                initialValue = if (immediate) target else baseVal,
                mass = 1f,
                stiffness = targetK,
                damping = targetC,
            )
            sp.mass = 1f
            sp.stiffness = targetK
            sp.damping = targetC
            if (immediate) sp.snapTo(target) else sp.setTarget(target)
        }
    }

    /**
     * Normalizes pathological overdamped Apple Mica sentinel springs (such as iOS 17's
     * `stiffness=81, damping=10000`, zeta ~= 555 -> tau ~= 123s) back to smooth critically-damped
     * curves, and paces fast springs during SLEEP <-> LOCKED transitions down to ~9.2 rad/s
     * (~550-600ms settle) matching graceful Apple pacing.
     */
    private fun paceSpringSpec(spec: CaSpringSpec, slowSleepLock: Boolean): CaSpringSpec {
        val m = spec.mass.coerceAtLeast(0.05f).toDouble()
        var k = spec.stiffness.coerceAtLeast(1f).toDouble()
        var c = spec.damping.coerceAtLeast(0.01f).toDouble()
        val origZeta = c / (2.0 * sqrt(k * m))
        val normalizedSpec = if (origZeta > OVERDAMPED_SENTINEL_ZETA) {
            val targetK = if (slowSleepLock) k.coerceIn(70.0, 100.0) else k.coerceAtLeast(150.0)
            val targetC = 2.0 * NORMALIZED_DAMPING_RATIO * sqrt(targetK * m)
            k = targetK
            c = targetC
            spec.copy(stiffness = targetK.toFloat(), damping = targetC.toFloat())
        } else {
            spec
        }
        if (!slowSleepLock) return normalizedSpec
        val omega0 = sqrt(k / m)
        if (omega0 <= SLEEP_LOCK_TARGET_OMEGA) {
            return normalizedSpec
        }
        val scale = SLEEP_LOCK_TARGET_OMEGA / omega0
        val newK = (k * scale * scale).toFloat().coerceAtLeast(10f)
        val zeta = c / (2.0 * sqrt(k * m))
        val targetZeta = zeta.coerceAtLeast(0.90)
        val newC = (2.0 * targetZeta * sqrt(newK.toDouble() * m)).toFloat().coerceAtLeast(1f)
        return normalizedSpec.copy(stiffness = newK, damping = newC)
    }

    companion object {
        private const val OVERDAMPED_SENTINEL_ZETA = 1.5
        private const val NORMALIZED_DAMPING_RATIO = 0.96
        private const val SLEEP_LOCK_TARGET_OMEGA = 9.2
        private const val DEFAULT_STAGE_STIFFNESS = 240f
        private const val DEFAULT_STAGE_DAMPING = 26f
        private const val SLEEP_LOCK_STAGE_STIFFNESS = 85f
        private const val SLEEP_LOCK_STAGE_DAMPING = 17f
    }

    private fun findSpringSpec(
        fromState: String?,
        toState: String,
        targetId: String,
        keyPath: String,
    ): CaSpringSpec {
        // 1. Exact transition match
        if (fromState != null) {
            findInTransitions(fromState, toState, targetId, keyPath)?.let { return it }
        }
        // 2. Wildcard source -> exact target
        findInTransitions("*", toState, targetId, keyPath)?.let { return it }
        // 3. Exact source -> wildcard target
        if (fromState != null) {
            findInTransitions(fromState, "*", targetId, keyPath)?.let { return it }
        }
        // 4. Apple-like responsive default spring
        return CaSpringSpec(mass = 1f, stiffness = 240f, damping = 26f)
    }

    private fun findInTransitions(
        from: String,
        to: String,
        targetId: String,
        keyPath: String,
    ): CaSpringSpec? {
        for (tr in pkg.transitions) {
            if (tr.fromState == from && tr.toState == to) {
                for (el in tr.elements) {
                    if (el.targetId == targetId && el.keyPath == keyPath) {
                        return el.spring
                    }
                }
            }
        }
        return null
    }
}
