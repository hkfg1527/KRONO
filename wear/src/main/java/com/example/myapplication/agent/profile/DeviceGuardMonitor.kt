package com.example.myapplication.agent.profile

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Monitors wrist off-body detection (`Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT`, no
 * `BODY_SENSORS` permission) and Android thermal status (`PowerManager`, API 29+).
 * Missing or failing platform signals remain `UNKNOWN` and are never fabricated as safe.
 */
class DeviceGuardMonitor(
    context: Context,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext ?: context
    private val sensorManager: SensorManager? = runCatching {
        appContext.getSystemService(SensorManager::class.java)
    }.getOrNull()
    private val powerManager: PowerManager? = runCatching {
        appContext.getSystemService(PowerManager::class.java)
    }.getOrNull()
    private val offBodySensor: Sensor? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching {
            sensorManager?.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        }.getOrNull()
    } else {
        null
    }

    val hasOffBodySensor: Boolean = offBodySensor != null

    private val _state = MutableStateFlow(
        DeviceGuardState(
            wearState = BodyWearState.UNKNOWN,
            thermalPressure = ThermalPressure.UNKNOWN,
            timestampMs = clockMs(),
        ),
    )
    val state: StateFlow<DeviceGuardState> = _state.asStateFlow()

    private val lock = Any()
    @Volatile private var started = false
    private var sensorRegistered = false
    private var thermalRegistered = false

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!started || event == null) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            if (event.sensor?.type != Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) return
            val wearState = when (event.values?.firstOrNull()) {
                0f -> BodyWearState.OFF_BODY
                1f -> BodyWearState.ON_BODY
                else -> BodyWearState.UNKNOWN
            }
            _state.update { it.copy(wearState = wearState, timestampMs = clockMs()) }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val thermalListener: PowerManager.OnThermalStatusChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PowerManager.OnThermalStatusChangedListener { status ->
                if (!started) return@OnThermalStatusChangedListener
                _state.update {
                    it.copy(
                        thermalPressure = mapAndroidThermalStatus(status),
                        timestampMs = clockMs(),
                    )
                }
            }
        } else {
            null
        }

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
            val initialThermal = readThermalPressure()
            _state.update {
                it.copy(
                    wearState = BodyWearState.UNKNOWN,
                    thermalPressure = initialThermal,
                    timestampMs = clockMs(),
                )
            }
            val sensors = sensorManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                offBodySensor != null &&
                sensors != null
            ) {
                sensorRegistered = runCatching {
                    sensors.registerListener(
                        sensorListener,
                        offBodySensor,
                        SensorManager.SENSOR_DELAY_NORMAL,
                    )
                }.getOrDefault(false)
            }
            val power = powerManager
            val listener = thermalListener
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                listener != null &&
                power != null
            ) {
                thermalRegistered = runCatching {
                    power.addThermalStatusListener(listener)
                    true
                }.getOrDefault(false)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            started = false
            if (sensorRegistered) {
                runCatching { sensorManager?.unregisterListener(sensorListener) }
                sensorRegistered = false
            }
            if (thermalRegistered) {
                val listener = thermalListener
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && listener != null) {
                    runCatching { powerManager?.removeThermalStatusListener(listener) }
                }
                thermalRegistered = false
            }
            _state.update {
                it.copy(
                    wearState = BodyWearState.UNKNOWN,
                    thermalPressure = ThermalPressure.UNKNOWN,
                    timestampMs = clockMs(),
                )
            }
        }
    }

    private fun readThermalPressure(): ThermalPressure =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mapAndroidThermalStatus(
                runCatching { powerManager?.currentThermalStatus }.getOrNull(),
            )
        } else {
            ThermalPressure.UNKNOWN
        }
}
