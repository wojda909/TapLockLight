package com.ah.taplock

import kotlin.math.sqrt

/**
 * Detects a "chop-chop" gesture: two sharp wrist swings in quick succession.
 *
 * Pure logic with no Android dependencies so it can be unit-tested on the JVM. Feed it raw
 * accelerometer samples (m/s², gravity included); it returns true on the sample that confirms
 * the gesture.
 *
 * How it works:
 * 1. A running low-pass estimate of gravity is subtracted, leaving the linear acceleration.
 *    Using the magnitude makes detection independent of how the phone is held.
 * 2. A "swing" is the linear magnitude crossing [thresholdMs2]. The rebound spike that ends a
 *    single chop arrives well inside [MIN_SWING_GAP_MS], so it is not counted as a second swing.
 * 3. Exactly two swings no more than [MAX_SWING_GAP_MS] apart, followed by [CONFIRM_MS] of no
 *    further swing, is a chop-chop. A third swing means walking, running or shaking, so the whole
 *    burst is discarded and detection is paused for [LOCKOUT_MS].
 */
class ChopGestureDetector(thresholdMs2: Float = thresholdForSensitivity(DEFAULT_SENSITIVITY)) {

    companion object {
        const val MIN_SENSITIVITY = 1
        const val MAX_SENSITIVITY = 10
        const val DEFAULT_SENSITIVITY = 6

        /** Gravity low-pass time constant. */
        private const val GRAVITY_TAU_S = 0.4f

        /** Samples further apart than this (re-registration, suspend) restart the filter. */
        private const val MAX_SAMPLE_GAP_MS = 1_000L

        /** Minimum time between two counted swings; shorter gaps are the rebound of one chop. */
        const val MIN_SWING_GAP_MS = 250L

        /** Maximum time between the first and second swing. */
        const val MAX_SWING_GAP_MS = 900L

        /** Quiet time after the second swing before the gesture is accepted. */
        const val CONFIRM_MS = 350L

        /** Pause after a rejected burst (three or more swings). */
        const val LOCKOUT_MS = 1_000L

        /** Pause after a successful trigger so one gesture never toggles twice. */
        const val COOLDOWN_MS = 1_500L

        /** A swing is re-armed once the magnitude falls below this share of the threshold. */
        private const val REARM_RATIO = 0.5f

        private const val NO_TIME = -1_000_000_000L

        /** Maps the 1..10 sensitivity setting to a linear acceleration threshold in m/s². */
        fun thresholdForSensitivity(level: Int): Float =
            28f - 2f * level.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
    }

    var thresholdMs2: Float = thresholdMs2

    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var lastSampleMs = NO_TIME
    private var armed = true
    private var lastSwingMs = NO_TIME
    private val swings = LongArray(2)
    private var swingCount = 0
    private var lockoutUntilMs = NO_TIME
    private var cooldownUntilMs = NO_TIME

    fun setSensitivity(level: Int) {
        thresholdMs2 = thresholdForSensitivity(level)
    }

    fun reset() {
        lastSampleMs = NO_TIME
        armed = true
        lastSwingMs = NO_TIME
        swingCount = 0
        lockoutUntilMs = NO_TIME
        cooldownUntilMs = NO_TIME
    }

    /**
     * @param timestampNs monotonic sample time, e.g. SensorEvent.timestamp
     * @return true when this sample completes a chop-chop gesture
     */
    fun onSample(timestampNs: Long, x: Float, y: Float, z: Float): Boolean {
        val nowMs = timestampNs / 1_000_000L

        if (lastSampleMs == NO_TIME || nowMs - lastSampleMs > MAX_SAMPLE_GAP_MS || nowMs < lastSampleMs) {
            // First sample, or a discontinuity: restart the gravity estimate from this sample.
            gravityX = x
            gravityY = y
            gravityZ = z
            lastSampleMs = nowMs
            armed = true
            swingCount = 0
            return false
        }

        val dtS = (nowMs - lastSampleMs) / 1_000f
        lastSampleMs = nowMs
        val alpha = GRAVITY_TAU_S / (GRAVITY_TAU_S + dtS)
        gravityX = alpha * gravityX + (1f - alpha) * x
        gravityY = alpha * gravityY + (1f - alpha) * y
        gravityZ = alpha * gravityZ + (1f - alpha) * z
        val lx = x - gravityX
        val ly = y - gravityY
        val lz = z - gravityZ
        val magnitude = sqrt(lx * lx + ly * ly + lz * lz)

        if (swingCount == 2 && nowMs - swings[1] >= CONFIRM_MS) {
            swingCount = 0
            cooldownUntilMs = nowMs + COOLDOWN_MS
            return true
        }
        if (swingCount == 1 && nowMs - swings[0] > MAX_SWING_GAP_MS) {
            swingCount = 0
        }

        if (armed) {
            if (magnitude >= thresholdMs2) {
                armed = false
                if (nowMs - lastSwingMs >= MIN_SWING_GAP_MS) {
                    lastSwingMs = nowMs
                    registerSwing(nowMs)
                }
            }
        } else if (magnitude < thresholdMs2 * REARM_RATIO) {
            armed = true
        }
        return false
    }

    private fun registerSwing(nowMs: Long) {
        if (nowMs < lockoutUntilMs || nowMs < cooldownUntilMs) {
            swingCount = 0
            return
        }
        if (swingCount == 2) {
            // Third swing inside the confirmation window: continuous motion, not a gesture.
            swingCount = 0
            lockoutUntilMs = nowMs + LOCKOUT_MS
            return
        }
        if (swingCount == 1 && nowMs - swings[0] > MAX_SWING_GAP_MS) {
            swingCount = 0
        }
        swings[swingCount++] = nowMs
    }
}
