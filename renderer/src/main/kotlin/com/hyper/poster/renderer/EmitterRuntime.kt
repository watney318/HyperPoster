package com.hyper.poster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.hyper.poster.caml.CaEmitterCellSpec
import com.hyper.poster.caml.CaEmitterSpec
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight particle simulation runtime for `CAEmitterLayer`.
 * Automatically halts spawning (`birthRate = 0`) when sleeping (AOD) and bounds particle count.
 */
class EmitterRuntime(
    private val spec: CaEmitterSpec,
    private val maxParticles: Int = 220,
) {
    private data class Particle(
        val cell: CaEmitterCellSpec,
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var age: Float,
        val lifetime: Float,
        var scale: Float,
        var alpha: Float,
        var angleRad: Float,
        val spinRadPerSec: Float,
    )

    private val particles = ArrayList<Particle>(64)
    private val accumulators = FloatArray(spec.cells.size)
    private val rng = Random(42)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dstRect = RectF()

    fun step(dtSec: Float, layerBirthRate: Float, isSleeping: Boolean): Boolean {
        val dt = dtSec.coerceIn(0f, 0.05f)
        if (isSleeping) return false

        // Update existing particles
        var i = particles.size - 1
        while (i >= 0) {
            val p = particles[i]
            p.age += dt
            if (p.age >= p.lifetime || p.alpha <= 0.005f) {
                particles.removeAt(i)
            } else {
                p.vx += p.cell.xAcceleration * dt
                p.vy += p.cell.yAcceleration * dt
                p.x += p.vx * dt
                p.y += p.vy * dt
                p.scale = (p.scale + p.cell.scaleSpeed * dt).coerceAtLeast(0.01f)
                p.alpha = (p.alpha + p.cell.alphaSpeed * dt).coerceIn(0f, 1f)
                p.angleRad += p.spinRadPerSec * dt
            }
            i--
        }

        // Spawn new particles
        val effectiveLayerRate = layerBirthRate.coerceAtLeast(0f)
        if (effectiveLayerRate > 0f) {
            for (cIdx in spec.cells.indices) {
                val cell = spec.cells[cIdx]
                val rate = cell.birthRate * effectiveLayerRate
                if (rate <= 0f) continue
                accumulators[cIdx] += rate * dt
                val toSpawn = accumulators[cIdx].toInt().coerceAtMost(8)
                if (toSpawn > 0) {
                    accumulators[cIdx] -= toSpawn.toFloat()
                    repeat(toSpawn) {
                        if (particles.size < maxParticles) {
                            particles.add(spawnParticle(cell))
                        }
                    }
                }
            }
        }

        return particles.isNotEmpty() || (effectiveLayerRate > 0f && spec.cells.any { it.birthRate > 0f })
    }

    fun draw(
        canvas: Canvas,
        parentH: Float,
        geometryFlipped: Boolean,
        layerAlpha: Float,
        assetResolver: (String) -> Bitmap?,
    ) {
        if (particles.isEmpty()) return
        for (p in particles) {
            val alpha = (p.alpha * p.cell.color.a * layerAlpha).coerceIn(0f, 1f)
            if (alpha <= 0.005f) continue
            val cx = p.x
            val cy = if (geometryFlipped) p.y else (parentH - p.y)

            val bmp = p.cell.imageSrc?.let(assetResolver)
            canvas.save()
            canvas.translate(cx, cy)
            if (p.angleRad != 0f) {
                val deg = Math.toDegrees(p.angleRad.toDouble()).toFloat()
                canvas.rotate(if (geometryFlipped) deg else -deg)
            }
            if (bmp != null && !bmp.isRecycled) {
                val halfW = bmp.width * 0.5f * p.scale
                val halfH = bmp.height * 0.5f * p.scale
                paint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
                dstRect.set(-halfW, -halfH, halfW, halfH)
                canvas.drawBitmap(bmp, null, dstRect, paint)
            } else {
                val radius = (6f * p.scale).coerceAtLeast(1f)
                paint.color = p.cell.color.toArgb()
                paint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(0f, 0f, radius, paint)
            }
            canvas.restore()
        }
    }

    private fun spawnParticle(cell: CaEmitterCellSpec): Particle {
        val (sx, sy) = when (spec.emitterShape.lowercase()) {
            "line" -> {
                val dx = (rng.nextFloat() - 0.5f) * spec.emitterW
                (spec.emitterX + dx) to spec.emitterY
            }
            "rectangle", "cuboid" -> {
                val dx = (rng.nextFloat() - 0.5f) * spec.emitterW
                val dy = (rng.nextFloat() - 0.5f) * spec.emitterH
                (spec.emitterX + dx) to (spec.emitterY + dy)
            }
            "circle", "sphere" -> {
                val a = rng.nextFloat() * (2f * PI.toFloat())
                val r = spec.emitterW * 0.5f * kotlin.math.sqrt(rng.nextFloat())
                (spec.emitterX + cos(a) * r) to (spec.emitterY + sin(a) * r)
            }
            else -> spec.emitterX to spec.emitterY
        }

        val angle = cell.emissionLongitude + (rng.nextFloat() - 0.5f) * cell.emissionRange
        val speed = cell.velocity + (rng.nextFloat() - 0.5f) * cell.velocityRange
        val life = (cell.lifetime + (rng.nextFloat() - 0.5f) * cell.lifetimeRange).coerceAtLeast(0.1f)
        val sc = (cell.scale + (rng.nextFloat() - 0.5f) * cell.scaleRange).coerceAtLeast(0.05f)
        val sp = cell.spin + (rng.nextFloat() - 0.5f) * cell.spinRange

        return Particle(
            cell = cell,
            x = sx,
            y = sy,
            vx = cos(angle) * speed,
            vy = sin(angle) * speed,
            age = 0f,
            lifetime = life,
            scale = sc,
            alpha = 1f,
            angleRad = 0f,
            spinRadPerSec = sp,
        )
    }
}
