package com.ah.taplock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Toggles the flashlight when the user makes the chop-chop gesture.
 *
 * Owned by [TapLockAccessibilityService]: the accessibility service is bound by the system with
 * foreground priority, which is what lets it keep receiving accelerometer events in the
 * background. Torch control needs no camera permission.
 *
 * Screen on: the normal accelerometer at ~50 Hz.
 * Screen off (only if enabled): the wake-up accelerometer, batched, so the CPU is not kept awake
 * for every sample. This costs battery, hence the opt-in.
 */
class ChopFlashlightController(private val context: Context) : SensorEventListener {

    private companion object {
        const val TAG = "TapLock"
        const val SAMPLING_PERIOD_US = 20_000
        const val SCREEN_OFF_REPORT_LATENCY_US = 200_000
    }

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val detector = ChopGestureDetector()

    private var enabled = false
    private var screenOffEnabled = false
    private var torchCameraId: String? = null
    private var torchOn = false
    private var torchCallbackRegistered = false
    private var screenReceiverRegistered = false
    private var activeSensor: Sensor? = null
    private var activeLatencyUs = 0

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torchCameraId) torchOn = enabled
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshSensor()
        }
    }

    /** Applies the current settings. Safe to call repeatedly. */
    fun configure(enabled: Boolean, screenOffEnabled: Boolean, sensitivity: Int) {
        this.enabled = enabled
        this.screenOffEnabled = screenOffEnabled
        detector.setSensitivity(sensitivity)
        if (!enabled) {
            release()
            return
        }
        ensureTorchTracking()
        ensureScreenReceiver()
        refreshSensor()
    }

    /** Stops listening and frees every system registration. */
    fun release() {
        enabled = false
        unregisterSensor()
        if (screenReceiverRegistered) {
            runCatching { context.unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (torchCallbackRegistered) {
            runCatching { cameraManager.unregisterTorchCallback(torchCallback) }
            torchCallbackRegistered = false
        }
    }

    private fun ensureTorchTracking() {
        if (torchCameraId == null) torchCameraId = findTorchCameraId()
        if (!torchCallbackRegistered && torchCameraId != null) {
            // The callback reports the current state immediately after registration.
            cameraManager.registerTorchCallback(torchCallback, handler)
            torchCallbackRegistered = true
        }
    }

    private fun ensureScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(
            context,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenReceiverRegistered = true
    }

    private fun refreshSensor() {
        val wantedSensor: Sensor?
        val wantedLatencyUs: Int
        when {
            !enabled -> {
                wantedSensor = null
                wantedLatencyUs = 0
            }
            powerManager.isInteractive -> {
                wantedSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                wantedLatencyUs = 0
            }
            screenOffEnabled -> {
                wantedSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
                    ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                wantedLatencyUs = SCREEN_OFF_REPORT_LATENCY_US
            }
            else -> {
                wantedSensor = null
                wantedLatencyUs = 0
            }
        }

        if (wantedSensor == activeSensor && wantedLatencyUs == activeLatencyUs) return
        unregisterSensor()
        if (wantedSensor == null) return

        val registered = sensorManager.registerListener(
            this,
            wantedSensor,
            SAMPLING_PERIOD_US,
            wantedLatencyUs
        )
        if (registered) {
            activeSensor = wantedSensor
            activeLatencyUs = wantedLatencyUs
            detector.reset()
            Log.d(TAG, "chop: listening, wakeUp=${wantedSensor.isWakeUpSensor}, latencyUs=$wantedLatencyUs")
        } else {
            Log.w(TAG, "chop: could not register accelerometer listener")
        }
    }

    private fun unregisterSensor() {
        if (activeSensor != null) {
            sensorManager.unregisterListener(this)
            activeSensor = null
            activeLatencyUs = 0
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        if (detector.onSample(event.timestamp, event.values[0], event.values[1], event.values[2])) {
            Log.d(TAG, "chop: gesture detected, toggling flashlight")
            onChop()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onChop() {
        toggleTorch()
        val prefs = context.getSharedPreferences(
            context.getString(R.string.shared_pref_name),
            Context.MODE_PRIVATE
        )
        if (prefs.getBoolean(context.getString(R.string.vibrate_on_lock), true)) {
            VibrationHelper.vibrate(context, VibrationHelper.fromPrefs(context))
        }
    }

    private fun toggleTorch() {
        val id = torchCameraId ?: findTorchCameraId().also { torchCameraId = it } ?: run {
            Log.w(TAG, "chop: no camera with a flash unit")
            return
        }
        try {
            cameraManager.setTorchMode(id, !torchOn)
        } catch (e: CameraAccessException) {
            // Typically the camera is in use by another app.
            Log.w(TAG, "chop: could not change torch state", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "chop: torch camera id no longer valid", e)
            torchCameraId = null
        }
    }

    private fun findTorchCameraId(): String? = try {
        val withFlash = cameraManager.cameraIdList.filter { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        withFlash.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: withFlash.firstOrNull()
    } catch (e: CameraAccessException) {
        Log.w(TAG, "chop: could not enumerate cameras", e)
        null
    }
}
