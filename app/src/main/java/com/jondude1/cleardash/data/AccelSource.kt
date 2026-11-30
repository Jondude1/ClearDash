package com.jondude1.cleardash.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Phone accelerometer at a low rate (R3-1). Watches for sharp vertical jolts —
 * the phone rides in the car, so a pothole-class hit shows up as a fast spike
 * in total acceleration magnitude away from 1 g. Events land in the hub state
 * (lastJoltAt / lastJoltG); RoadMemory turns them into remembered spots and
 * Companion turns them into the face's startle.
 */
class AccelSource(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)
    private var sensor: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var lastEventAt = 0L

    fun start() {
        val s = sensor ?: return
        try {
            sm?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        try {
            sm?.unregisterListener(this)
        } catch (_: Exception) {
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]
        val mag = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        val jolt = abs(mag - 1f)
        // A pothole-class event: >0.85 g deviation. (Hard braking is mostly
        // horizontal-longitudinal and ramps slower; the spike shape differs,
        // but at this sampling the magnitude test is the honest approximation.)
        if (jolt > 0.85f) {
            val now = System.currentTimeMillis()
            if (now - lastEventAt > 1_500) { // one event per hit, not per sample
                lastEventAt = now
                DataHub.update { it.copy(lastJoltAt = now, lastJoltG = jolt) }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
