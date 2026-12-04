package com.example

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Screen-Off / Lock-Screen Gesture (`O`, `V`, `W`, `M`) classifier & action preference store,
 * plus configurable Shake Action mapping.
 */
object ScreenOffGestureHelper {

    const val PREF_SCREEN_OFF_GESTURES_ENABLED = "screen_off_gestures_enabled"
    const val PREF_GESTURE_SHAPE_SENSITIVITY = "screen_off_gesture_shape_sensitivity"
    const val MIN_GESTURE_SENSITIVITY = 0.65f
    const val MAX_GESTURE_SENSITIVITY = 0.90f
    const val DEFAULT_GESTURE_SENSITIVITY = 0.78f
    const val PREF_SHAKE_ACTION = "shake_configured_action"
    const val PREF_SHAKE_SCREEN_OFF_ENABLED = "shake_screen_off_enabled"

    enum class GestureShape(
        val symbol: String,
        val title: String,
        val prefKey: String,
        val defaultActionId: String
    ) {
        O("O", "Draw 'O'", "screen_off_gesture_o_action", "flashlight"),
        V("V", "Draw 'V'", "screen_off_gesture_v_action", "audio_record"),
        W("W", "Draw 'W'", "screen_off_gesture_w_action", "floating_music"),
        M("M", "Draw 'M'", "screen_off_gesture_m_action", "find_song");
    }

    data class QuickTriggerAction(
        val id: String,
        val label: String
    )

    val GESTURE_AND_SHAKE_OPTIONS: List<QuickTriggerAction> = listOf(
        QuickTriggerAction("flashlight", "Flashlight"),
        QuickTriggerAction("audio_record", "Audio Record"),
        QuickTriggerAction("floating_notes", "Quick Note"),
        QuickTriggerAction("floating_music", "Floating Music"),
        QuickTriggerAction("find_song", "Find Song"),
        QuickTriggerAction("none", "Disabled (None)")
    )

    val SHAKE_ACTION_OPTIONS: List<QuickTriggerAction> = listOf(
        QuickTriggerAction("flashlight", "Flashlight"),
        QuickTriggerAction("audio_record", "Audio Record"),
        QuickTriggerAction("floating_music", "Floating Music"),
        QuickTriggerAction("find_song", "Find Song"),
        QuickTriggerAction("floating_notes", "Quick Note")
    )

    fun resolveLabel(actionId: String): String {
        return GESTURE_AND_SHAKE_OPTIONS.firstOrNull { it.id == actionId }?.label
            ?: resolveShortcutShortLabel(actionId)
    }

    fun isScreenOffGesturesEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_SCREEN_OFF_GESTURES_ENABLED, false)

    fun setScreenOffGesturesEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_SCREEN_OFF_GESTURES_ENABLED, enabled).apply()
    }

    fun getGestureSensitivity(prefs: SharedPreferences): Float =
        prefs.getFloat(PREF_GESTURE_SHAPE_SENSITIVITY, DEFAULT_GESTURE_SENSITIVITY)
            .coerceIn(MIN_GESTURE_SENSITIVITY, MAX_GESTURE_SENSITIVITY)

    fun setGestureSensitivity(prefs: SharedPreferences, sensitivity: Float) {
        prefs.edit()
            .putFloat(
                PREF_GESTURE_SHAPE_SENSITIVITY,
                sensitivity.coerceIn(MIN_GESTURE_SENSITIVITY, MAX_GESTURE_SENSITIVITY)
            )
            .apply()
    }

    fun getGestureAction(prefs: SharedPreferences, shape: GestureShape): String {
        return prefs.getString(shape.prefKey, shape.defaultActionId)
            ?.takeIf { it.isNotBlank() }
            ?: shape.defaultActionId
    }

    fun setGestureAction(prefs: SharedPreferences, shape: GestureShape, actionId: String) {
        prefs.edit().putString(shape.prefKey, actionId).apply()
    }

    fun getShakeAction(prefs: SharedPreferences): String {
        return prefs.getString(PREF_SHAKE_ACTION, "flashlight")
            ?.takeIf { it.isNotBlank() }
            ?: "flashlight"
    }

    fun setShakeAction(prefs: SharedPreferences, actionId: String) {
        prefs.edit().putString(PREF_SHAKE_ACTION, actionId).apply()
    }

    fun isShakeScreenOffEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_SHAKE_SCREEN_OFF_ENABLED, true)

    fun setShakeScreenOffEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_SHAKE_SCREEN_OFF_ENABLED, enabled).apply()
    }

    fun isScreenOffGesturesEnabled(context: Context): Boolean =
        isScreenOffGesturesEnabled(context.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE))

    /**
     * Geometric recognizer for drawn single-stroke `O`, `V`, `W`, `M` gestures.
     * [sensitivity] in `0.65f..0.90f` controls matching tolerance (higher = more forgiving).
     */
    fun classifyGesture(
        points: List<PointF>,
        density: Float = 1f,
        sensitivity: Float = DEFAULT_GESTURE_SENSITIVITY
    ): GestureShape? {
        if (points.size < 6) return null
        val safeDensity = density.coerceAtLeast(1f)
        val clampedSens = sensitivity.coerceIn(MIN_GESTURE_SENSITIVITY, MAX_GESTURE_SENSITIVITY)
        // Normalized 0.0 (Low/Strict 0.65) .. 1.0 (High/Forgiving 0.90)
        val flex = ((clampedSens - MIN_GESTURE_SENSITIVITY) /
            (MAX_GESTURE_SENSITIVITY - MIN_GESTURE_SENSITIVITY)).coerceIn(0f, 1f)

        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var totalLen = 0f

        for (i in points.indices) {
            val p = points[i]
            minX = min(minX, p.x)
            minY = min(minY, p.y)
            maxX = max(maxX, p.x)
            maxY = max(maxY, p.y)
            if (i > 0) {
                totalLen += hypot(p.x - points[i - 1].x, p.y - points[i - 1].y)
            }
        }

        val w = (maxX - minX).coerceAtLeast(1f)
        val h = (maxY - minY).coerceAtLeast(1f)
        val diag = hypot(w, h)
        val minBoxPx = (48f - 16f * flex) * safeDensity
        val minLenPx = (96f - 30f * flex) * safeDensity
        if (max(w, h) < minBoxPx || totalLen < minLenPx) {
            return null
        }

        // 1. Detect closed loop 'O' via centroid angular sweep + endpoint closure
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        var sweepRad = 0f
        var prevAngle = atan2(points[0].y - cy, points[0].x - cx)
        for (i in 1 until points.size) {
            val ang = atan2(points[i].y - cy, points[i].x - cx)
            var delta = ang - prevAngle
            while (delta > Math.PI) delta -= (2.0 * Math.PI).toFloat()
            while (delta < -Math.PI) delta += (2.0 * Math.PI).toFloat()
            sweepRad += delta
            prevAngle = ang
        }
        val absSweepDeg = Math.toDegrees(abs(sweepRad).toDouble()).toFloat()
        val endGap = hypot(points.last().x - points.first().x, points.last().y - points.first().y)
        val minSweepDeg = 245f - 60f * flex
        val maxEndGapRatio = 0.36f + 0.22f * flex
        if (w >= minBoxPx * 0.60f &&
            h >= minBoxPx * 0.60f &&
            endGap <= max((38f + 22f * flex) * safeDensity, diag * maxEndGapRatio) &&
            absSweepDeg >= minSweepDeg
        ) {
            return GestureShape.O
        }

        // Require meaningful height and width for V / W / M zig-zag strokes
        if (h < minBoxPx * 0.65f || w < minBoxPx * 0.45f) return null

        // 2. Normalize stroke into [0..1] x [0..1] & extract significant vertical direction reversals
        val resampled = resamplePoints(points, 36).map { p ->
            PointF((p.x - minX) / w, (p.y - minY) / h)
        }

        val minSwingY = 0.28f - 0.10f * flex
        val keyPoints = extractVerticalTurningPoints(resampled, minSwingY = minSwingY)
        if (keyPoints.size < 3) return null

        val legCount = keyPoints.size - 1
        val topMaxY = 0.40f + 0.12f * flex
        val bottomMinY = 0.60f - 0.12f * flex
        val startTop = keyPoints.first().y < topMaxY
        val endTop = keyPoints.last().y < topMaxY
        val startBottom = keyPoints.first().y > bottomMinY
        val endBottom = keyPoints.last().y > bottomMinY

        var peaks = 0
        var valleys = 0
        for (i in 1 until keyPoints.size - 1) {
            val prevY = keyPoints[i - 1].y
            val curY = keyPoints[i].y
            val nextY = keyPoints[i + 1].y
            if (curY < prevY && curY < nextY) peaks++
            if (curY > prevY && curY > nextY) valleys++
        }

        return when {
            legCount == 2 && valleys == 1 && peaks == 0 && startTop && endTop -> GestureShape.V
            (legCount in 4..5) && valleys >= 2 && peaks >= 1 && startTop && endTop -> GestureShape.W
            (legCount in 4..5) && peaks >= 2 && valleys >= 1 && startBottom && endBottom -> GestureShape.M
            else -> null
        }
    }

    private fun extractVerticalTurningPoints(points: List<PointF>, minSwingY: Float): List<PointF> {
        if (points.size < 3) return points
        val out = ArrayList<PointF>()
        out.add(points.first())
        var dir = 0 // +1 = going down (y increasing), -1 = going up (y decreasing)
        var extreme = points.first()

        for (i in 1 until points.size) {
            val p = points[i]
            when (dir) {
                0 -> {
                    val dy = p.y - out.first().y
                    if (abs(dy) >= minSwingY) {
                        dir = if (dy > 0f) 1 else -1
                        extreme = p
                    }
                }
                1 -> {
                    if (p.y >= extreme.y) {
                        extreme = p
                    } else if (extreme.y - p.y >= minSwingY) {
                        out.add(extreme)
                        dir = -1
                        extreme = p
                    }
                }
                -1 -> {
                    if (p.y <= extreme.y) {
                        extreme = p
                    } else if (p.y - extreme.y >= minSwingY) {
                        out.add(extreme)
                        dir = 1
                        extreme = p
                    }
                }
            }
        }
        val last = points.last()
        if (dir != 0) {
            if (hypot(extreme.x - last.x, extreme.y - last.y) > 0.12f &&
                abs(extreme.y - last.y) >= minSwingY * 0.7f
            ) {
                out.add(extreme)
            }
        }
        if (hypot(out.last().x - last.x, out.last().y - last.y) > 0.05f) {
            out.add(last)
        }
        return out
    }

    private fun resamplePoints(points: List<PointF>, targetCount: Int): List<PointF> {
        if (points.size <= 2 || targetCount <= 2) return points
        val lengths = FloatArray(points.size)
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
            lengths[i] = total
        }
        if (total <= 0.001f) return points

        val res = ArrayList<PointF>(targetCount)
        res.add(PointF(points.first().x, points.first().y))
        val step = total / (targetCount - 1)
        var segIdx = 1
        for (k in 1 until targetCount - 1) {
            val targetLen = k * step
            while (segIdx < points.size - 1 && lengths[segIdx] < targetLen) {
                segIdx++
            }
            val prevLen = lengths[segIdx - 1]
            val segLen = (lengths[segIdx] - prevLen).coerceAtLeast(0.0001f)
            val t = ((targetLen - prevLen) / segLen).coerceIn(0f, 1f)
            val a = points[segIdx - 1]
            val b = points[segIdx]
            res.add(PointF(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
        }
        res.add(PointF(points.last().x, points.last().y))
        return res
    }
}
