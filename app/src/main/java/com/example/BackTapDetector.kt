package com.example

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Handler
import android.os.Looper
import kotlin.math.sqrt

/**
 * Accelerometer back-tap detector supporting distinct Double-Tap (2x) and Triple-Tap (3x)
 * actions with lock-screen blocking and unlock/screen-on suppression (zero vibration).
 */
class BackTapDetector(
    @Volatile var doubleTapEnabled: Boolean = false,
    @Volatile var tripleTapEnabled: Boolean = false,
    @Volatile var impulseThreshold: Float = 5.5f,
    private val minTapGapMs: Long = 110L,
    private val maxTapWindowMs: Long = 900L,
    private val doubleTapDisambiguateMs: Long = 320L,
    private val cooldownMs: Long = 1000L,
    private val isScreenLocked: () -> Boolean = { false },
    private val onDoubleTap: () -> Unit = {},
    private val onTripleTap: () -> Unit = {}
) : SensorEventListener {

    private val tapTimestamps = ArrayDeque<Long>()
    private var lastTriggerTimeMs = 0L

    @Volatile
    private var suppressUntilMs = 0L

    private var baselineInitialized = false
    private var lpX = 0f
    private var lpY = 0f
    private var lpZ = 0f

    private var pendingDoubleTapAtMs: Long = 0L
    private var pendingDoubleTapRunnable: Runnable? = null
    private val mainHandler: Handler? = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()

    fun suppressFor(durationMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val target = nowMs + durationMs.coerceAtLeast(0L)
        if (target > suppressUntilMs) {
            suppressUntilMs = target
        }
        cancelPendingDoubleTap()
        tapTimestamps.clear()
    }

    private fun cancelPendingDoubleTap() {
        pendingDoubleTapAtMs = 0L
        pendingDoubleTapRunnable?.let { runnable ->
            mainHandler?.removeCallbacks(runnable)
        }
        pendingDoubleTapRunnable = null
    }

    fun flushPendingDoubleTap(nowMs: Long = System.currentTimeMillis()): Boolean {
        val scheduledAt = pendingDoubleTapAtMs
        if (scheduledAt == 0L) return false
        if (nowMs - scheduledAt < doubleTapDisambiguateMs) return false
        cancelPendingDoubleTap()
        tapTimestamps.clear()
        if (!doubleTapEnabled || isScreenLocked() || nowMs < suppressUntilMs) return false
        lastTriggerTimeMs = nowMs
        onDoubleTap()
        return true
    }

    /**
     * Feeds an accelerometer sample `(x, y, z)` at [timestampMs].
     * Returns `2` if double-tap fired immediately, `3` if triple-tap fired, or `0` otherwise.
     */
    fun onAccelerationSample(x: Float, y: Float, z: Float, timestampMs: Long): Int {
        // Flush any matured pending double-tap if the 3rd tap never arrived in time
        if (pendingDoubleTapAtMs != 0L && (timestampMs - pendingDoubleTapAtMs) >= doubleTapDisambiguateMs) {
            flushPendingDoubleTap(timestampMs)
        }

        if (!doubleTapEnabled && !tripleTapEnabled) {
            cancelPendingDoubleTap()
            tapTimestamps.clear()
            return 0
        }

        if (isScreenLocked() || timestampMs < suppressUntilMs) {
            cancelPendingDoubleTap()
            tapTimestamps.clear()
            lpX = x
            lpY = y
            lpZ = z
            baselineInitialized = true
            return 0
        }

        if (!baselineInitialized) {
            lpX = x
            lpY = y
            lpZ = z
            baselineInitialized = true
            return 0
        }

        val dx = x - lpX
        val dy = y - lpY
        val dz = z - lpZ
        val linearImpulse = sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()

        // Smooth low-pass gravity estimate slowly
        val alpha = 0.85f
        lpX = alpha * lpX + (1f - alpha) * x
        lpY = alpha * lpY + (1f - alpha) * y
        lpZ = alpha * lpZ + (1f - alpha) * z

        if (linearImpulse < impulseThreshold) {
            return 0
        }

        if (lastTriggerTimeMs != 0L && (timestampMs - lastTriggerTimeMs) < cooldownMs) {
            return 0
        }

        val lastTap = tapTimestamps.lastOrNull()
        if (lastTap != null && (timestampMs - lastTap) < minTapGapMs) {
            return 0
        }

        while (tapTimestamps.isNotEmpty() && (timestampMs - tapTimestamps.first()) > maxTapWindowMs) {
            tapTimestamps.removeFirst()
        }
        tapTimestamps.addLast(timestampMs)

        if (tripleTapEnabled && tapTimestamps.size >= 3) {
            cancelPendingDoubleTap()
            tapTimestamps.clear()
            lastTriggerTimeMs = timestampMs
            onTripleTap()
            return 3
        }

        if (doubleTapEnabled && tapTimestamps.size == 2) {
            if (!tripleTapEnabled) {
                tapTimestamps.clear()
                lastTriggerTimeMs = timestampMs
                onDoubleTap()
                return 2
            } else if (pendingDoubleTapAtMs == 0L) {
                pendingDoubleTapAtMs = timestampMs
                val runnable = Runnable {
                    flushPendingDoubleTap(System.currentTimeMillis())
                }
                pendingDoubleTapRunnable = runnable
                mainHandler?.postDelayed(runnable, doubleTapDisambiguateMs)
            }
        }
        return 0
    }

    fun reset() {
        cancelPendingDoubleTap()
        tapTimestamps.clear()
        lastTriggerTimeMs = 0L
        suppressUntilMs = 0L
        baselineInitialized = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values.getOrNull(0) ?: return
        val y = event.values.getOrNull(1) ?: return
        val z = event.values.getOrNull(2) ?: return
        onAccelerationSample(x, y, z, System.currentTimeMillis())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // No-op
    }
}
