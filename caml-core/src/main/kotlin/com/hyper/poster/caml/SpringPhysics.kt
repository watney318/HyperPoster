package com.hyper.poster.caml

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analytic damped harmonic oscillator matching Apple Core Animation's CASpringAnimation.
 *
 * Solving the ODE in closed form guarantees unconditional stability across arbitrary frame deltas
 * (from 120Hz active gestures to 1Hz LTPO AOD updates) and preserves instantaneous velocity on
 * mid-flight target retargeting (interruptible transitions).
 */
class SpringScalar(
    initialValue: Float = 0f,
    var mass: Float = 1f,
    var stiffness: Float = 260f,
    var damping: Float = 26f,
    private val positionEpsilon: Float = 0.0005f,
    private val velocityEpsilon: Float = 0.002f,
) {
    var value: Float = initialValue
        private set

    var velocity: Float = 0f
        private set

    var target: Float = initialValue
        private set

    val isSettled: Boolean
        get() = abs(value - target) <= positionEpsilon && abs(velocity) <= velocityEpsilon

    fun snapTo(newValue: Float, initialVelocity: Float = 0f) {
        value = newValue
        target = newValue
        velocity = initialVelocity
    }

    fun setTarget(newTarget: Float, velocityOverride: Float? = null) {
        target = newTarget
        if (velocityOverride != null) {
            velocity = velocityOverride
        }
    }

    /**
     * Advances the oscillator by [dtSeconds].
     * @return true if the spring is still in motion and needs another frame.
     */
    fun step(dtSeconds: Float): Boolean {
        if (dtSeconds <= 0f) return !isSettled
        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }

        val dt = dtSeconds.coerceAtMost(0.1f).toDouble()
        val m = mass.coerceAtLeast(0.01f).toDouble()
        val k = stiffness.coerceAtLeast(1f).toDouble()
        val c = damping.coerceAtLeast(0.01f).toDouble()

        val x0 = (value - target).toDouble()
        val v0 = velocity.toDouble()
        val omega0 = sqrt(k / m)
        val zeta = c / (2.0 * sqrt(k * m))

        val x: Double
        val v: Double

        when {
            zeta < 1.0 - 1e-6 -> {
                // Underdamped
                val omegaD = omega0 * sqrt(1.0 - zeta * zeta)
                val decay = exp(-zeta * omega0 * dt)
                val cosT = cos(omegaD * dt)
                val sinT = sin(omegaD * dt)
                val a = x0
                val b = (v0 + zeta * omega0 * x0) / omegaD
                x = decay * (a * cosT + b * sinT)
                v = decay * ((b * omegaD - a * zeta * omega0) * cosT - (a * omegaD + b * zeta * omega0) * sinT)
            }
            zeta > 1.0 + 1e-6 -> {
                // Overdamped
                val root = sqrt(zeta * zeta - 1.0)
                val r1 = -omega0 * (zeta - root)
                val r2 = -omega0 * (zeta + root)
                val c1 = (v0 - r2 * x0) / (r1 - r2)
                val c2 = x0 - c1
                val e1 = exp(r1 * dt)
                val e2 = exp(r2 * dt)
                x = c1 * e1 + c2 * e2
                v = c1 * r1 * e1 + c2 * r2 * e2
            }
            else -> {
                // Critically damped
                val decay = exp(-omega0 * dt)
                val a = x0
                val b = v0 + omega0 * x0
                x = decay * (a + b * dt)
                v = decay * (b - omega0 * (a + b * dt))
            }
        }

        value = (target + x).toFloat()
        velocity = v.toFloat()

        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}
