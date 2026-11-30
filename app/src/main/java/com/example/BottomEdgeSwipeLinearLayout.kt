package com.example

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * Lightweight invisible 16dp bottom-edge swipe detector container.
 * - Zero visible chrome or extra bottom bars; taps and clicks near the bottom pass cleanly to children.
 * - Swipe Up from bottom edge (`dy <= -75px`) immediately closes/dismisses the floating window or popup.
 * - Swipe Down from bottom edge (`dy >= 75px`) immediately toggles maximize-to-full-size above navigation bar.
 */
class BottomEdgeSwipeLinearLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var bottomSwipeThresholdPx: Float = 75f
    var bottomEdgeZoneHeightPx: Float = 16f * resources.displayMetrics.density.coerceAtLeast(1f)
    var excludedRightCornerPx: Float = 36f * resources.displayMetrics.density.coerceAtLeast(1f)
    var onBottomSwipeUpClose: (() -> Unit)? = null
    var onBottomSwipeDownMaximize: (() -> Unit)? = null
    var onBeforeTouchDispatch: ((MotionEvent) -> Unit)? = null
    var onWindowBackKey: (() -> Boolean)? = null

    private var armed = false
    private var handled = false
    private var downRawX = 0f
    private var downRawY = 0f

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        onBeforeTouchDispatch?.invoke(ev)

        if (onBottomSwipeUpClose != null || onBottomSwipeDownMaximize != null) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val effH = if (height > 0) height else (layoutParams?.height ?: 0)
                    val effW = if (width > 0) width else (layoutParams?.width ?: 0)
                    val inBottomBand = effH > 0 && ev.y >= (effH - bottomEdgeZoneHeightPx)
                    val inResizeCorner = effW > 0 && effH > 0 &&
                        ev.x >= (effW - excludedRightCornerPx) &&
                        ev.y >= (effH - excludedRightCornerPx)
                    if (inBottomBand && !inResizeCorner) {
                        armed = true
                        handled = false
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                    } else {
                        armed = false
                        handled = false
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (armed && !handled) {
                        val dy = ev.rawY - downRawY
                        val dx = ev.rawX - downRawX
                        if (abs(dy) >= bottomSwipeThresholdPx && abs(dy) > abs(dx) * 1.15f) {
                            handled = true
                            armed = false
                            if (dy < 0f) {
                                onBottomSwipeUpClose?.invoke()
                            } else {
                                onBottomSwipeDownMaximize?.invoke()
                            }
                            val cancelEv = MotionEvent.obtain(ev).apply {
                                action = MotionEvent.ACTION_CANCEL
                            }
                            super.dispatchTouchEvent(cancelEv)
                            cancelEv.recycle()
                            return true
                        }
                    } else if (handled) {
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (armed && !handled) {
                        val dy = ev.rawY - downRawY
                        val dx = ev.rawX - downRawX
                        armed = false
                        if (abs(dy) >= bottomSwipeThresholdPx && abs(dy) > abs(dx) * 1.15f) {
                            handled = true
                            if (dy < 0f) {
                                onBottomSwipeUpClose?.invoke()
                            } else {
                                onBottomSwipeDownMaximize?.invoke()
                            }
                            return true
                        }
                    }
                    armed = false
                    handled = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    armed = false
                    handled = false
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handler = onWindowBackKey
        if (handler != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) event.startTracking()
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                if (handler.invoke()) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
