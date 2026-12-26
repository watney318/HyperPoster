package com.hyper.poster.renderer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

/**
 * Battery-conscious gyroscope tilt controller (`Sensor.TYPE_ROTATION_VECTOR`).
 *
 * Strictly registered ONLY while the wallpaper is visible AND awake (`state != SLEEP`),
 * and unregistered immediately when entering AOD or becoming invisible (0% idle sensor drain).
 */
class GyroParallaxController(
    context: Context,
    private val onTiltChanged: (pitchNorm: Float, rollNorm: Float) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val rotationSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    private var registered = false
    private var hasBaseline = false
    private var basePitch = 0f
    private var baseRoll = 0f
    private var smoothPitch = 0f
    private var smoothRoll = 0f

    fun setActive(active: Boolean) {
        if (active == registered) return
        val sm = sensorManager ?: return
        val sensor = rotationSensor ?: return
        if (active) {
            hasBaseline = false
            registered = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sm.unregisterListener(this)
            registered = false
            smoothPitch = 0f
            smoothRoll = 0f
            onTiltChanged(0f, 0f)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        SensorManager.getOrientation(rotMatrix, orientation)
        val pitch = orientation[1] // radians
        val roll = orientation[2]  // radians

        if (!hasBaseline) {
            basePitch = pitch
            baseRoll = roll
            hasBaseline = true
            return
        }

        // Slowly drift baseline so holding phone at a new angle re-centers naturally
        basePitch += (pitch - basePitch) * 0.015f
        baseRoll += (roll - baseRoll) * 0.015f

        val maxAngleRad = 0.42f // ~24 degrees for full parallax excursion
        val targetPitch = ((pitch - basePitch) / maxAngleRad).coerceIn(-1f, 1f)
        val targetRoll = ((roll - baseRoll) / maxAngleRad).coerceIn(-1f, 1f)

        val nextPitch = smoothPitch + (targetPitch - smoothPitch) * 0.22f
        val nextRoll = smoothRoll + (targetRoll - smoothRoll) * 0.22f

        if (abs(nextPitch - smoothPitch) > 0.002f || abs(nextRoll - smoothRoll) > 0.002f) {
            smoothPitch = nextPitch
            smoothRoll = nextRoll
            onTiltChanged(smoothPitch, smoothRoll)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
