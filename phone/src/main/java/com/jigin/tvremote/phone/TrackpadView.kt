package com.jigin.tvremote.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** On-screen trackpad that emits MOVE / SCROLL / CLICK / LONGPRESS / BACK command lines. */
class TrackpadView(context: Context) : View(context) {

    var onCommand: ((String) -> Unit)? = null

    private enum class AxisLock { NONE, FREE, HORIZONTAL, VERTICAL }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D0D0D0")
        style = Paint.Style.FILL
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#707070")
        textAlign = Paint.Align.CENTER
        textSize = 16f * resources.displayMetrics.density
    }
    private val rect = RectF()
    private val corner = 16f * resources.displayMetrics.density

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var totalMove = 0f
    private var longPressFired = false
    private var oneFinger = false
    private var twoFinger = false
    private var hadTwoFinger = false

    private var accumDx = 0f
    private var accumDy = 0f
    private var moveFlushScheduled = false

    private var scrollAccumDx = 0f
    private var scrollAccumDy = 0f
    private var scrollFlushScheduled = false
    private var lastMidX = 0f
    private var lastMidY = 0f
    private var axisLock = AxisLock.NONE
    private var lockAccumDx = 0f
    private var lockAccumDy = 0f
    private var twoFingerStartTime = 0L
    private var twoFingerMove = 0f

    /** Ignore MOVE/SCROLL deltas until this uptime (after 2nd finger land/lift). */
    private var ignoreUntil = 0L

    private val longPressRunnable = Runnable {
        if (oneFinger && !longPressFired && !hadTwoFinger && totalMove < TAP_SLOP_PX) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onCommand?.invoke("LONGPRESS")
        }
    }

    private val flushMoveRunnable = Runnable {
        moveFlushScheduled = false
        val dx = accumDx.toInt()
        val dy = accumDy.toInt()
        accumDx -= dx
        accumDy -= dy
        if (dx != 0 || dy != 0) onCommand?.invoke("MOVE $dx $dy")
        if (oneFinger && !twoFinger) scheduleMoveFlush()
    }

    private val flushScrollRunnable = Runnable {
        scrollFlushScheduled = false
        val dx = scrollAccumDx.toInt()
        val dy = scrollAccumDy.toInt()
        scrollAccumDx -= dx
        scrollAccumDy -= dy
        if (dx != 0 || dy != 0) onCommand?.invoke("SCROLL $dx $dy")
        if (twoFinger) scheduleScrollFlush()
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, corner, corner, bgPaint)
        canvas.drawText(
            "Trackpad",
            width / 2f,
            height / 2f - (hintPaint.ascent() + hintPaint.descent()) / 2f,
            hintPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                oneFinger = true
                twoFinger = false
                hadTwoFinger = false
                longPressFired = false
                totalMove = 0f
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downTime = SystemClock.uptimeMillis()
                accumDx = 0f
                accumDy = 0f
                resetScrollState()
                postDelayed(longPressRunnable, LONG_PRESS_MS)
                scheduleMoveFlush()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    removeCallbacks(longPressRunnable)
                    discardMove()
                    oneFinger = false
                    twoFinger = true
                    hadTwoFinger = true
                    resetScrollState()
                    val mid = midpoint(event)
                    lastMidX = mid.first
                    lastMidY = mid.second
                    twoFingerStartTime = SystemClock.uptimeMillis()
                    twoFingerMove = 0f
                    beginIgnore()
                    scheduleScrollFlush()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2) {
                    onTwoFingerMove(event)
                } else if (oneFinger && !twoFinger && event.pointerCount == 1) {
                    onOneFingerMove(event)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount - 1 < 2 && twoFinger) {
                    twoFinger = false
                    flushScrollNow()
                    beginIgnore()
                    if (event.pointerCount - 1 == 1) {
                        val idx = if (event.actionIndex == 0) 1 else 0
                        oneFinger = true
                        longPressFired = true // no CLICK after a two-finger gesture
                        lastX = event.getX(idx)
                        lastY = event.getY(idx)
                        accumDx = 0f
                        accumDy = 0f
                        scheduleMoveFlush()
                    } else {
                        oneFinger = false
                    }
                    axisLock = AxisLock.NONE
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val now = SystemClock.uptimeMillis()
                val twoFingerTap = hadTwoFinger &&
                    now - twoFingerStartTime <= TAP_MS &&
                    twoFingerMove < TAP_SLOP_PX
                val singleTap = !hadTwoFinger && oneFinger && !longPressFired &&
                    now - downTime <= TAP_MS &&
                    totalMove < TAP_SLOP_PX

                oneFinger = false
                twoFinger = false
                flushScrollNow()

                when {
                    twoFingerTap -> {
                        discardMove()
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onCommand?.invoke("BACK")
                    }
                    singleTap -> {
                        discardMove()
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onCommand?.invoke("CLICK")
                    }
                    else -> flushMoveNow()
                }
                axisLock = AxisLock.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                oneFinger = false
                twoFinger = false
                hadTwoFinger = false
                discardMove()
                flushScrollNow()
                axisLock = AxisLock.NONE
            }
        }
        return true
    }

    private fun onOneFingerMove(event: MotionEvent) {
        if (inIgnoreWindow()) {
            lastX = event.x
            lastY = event.y
            return
        }
        val dx = (event.x - lastX) * SENSITIVITY
        val dy = (event.y - lastY) * SENSITIVITY
        lastX = event.x
        lastY = event.y
        accumDx += dx
        accumDy += dy
        totalMove = hypot(event.x - downX, event.y - downY)
        if (totalMove >= TAP_SLOP_PX) removeCallbacks(longPressRunnable)
    }

    private fun onTwoFingerMove(event: MotionEvent) {
        val mid = midpoint(event)
        val rawDx = mid.first - lastMidX
        val rawDy = mid.second - lastMidY
        lastMidX = mid.first
        lastMidY = mid.second
        if (inIgnoreWindow()) return

        lockAccumDx += rawDx
        lockAccumDy += rawDy
        twoFingerMove = max(twoFingerMove, hypot(lockAccumDx, lockAccumDy))

        if (axisLock == AxisLock.NONE && hypot(lockAccumDx, lockAccumDy) >= AXIS_LOCK_PX) {
            axisLock = when {
                abs(lockAccumDx) > abs(lockAccumDy) * 1.5f -> AxisLock.HORIZONTAL
                abs(lockAccumDy) > abs(lockAccumDx) * 1.5f -> AxisLock.VERTICAL
                else -> AxisLock.FREE
            }
        }

        var dx = rawDx * SCROLL_SENSITIVITY
        var dy = rawDy * SCROLL_SENSITIVITY
        when (axisLock) {
            AxisLock.HORIZONTAL -> dy = 0f
            AxisLock.VERTICAL -> dx = 0f
            else -> Unit
        }
        scrollAccumDx += dx
        scrollAccumDy += dy
    }

    private fun midpoint(event: MotionEvent): Pair<Float, Float> {
        if (event.pointerCount < 2) return event.x to event.y
        return (event.getX(0) + event.getX(1)) / 2f to (event.getY(0) + event.getY(1)) / 2f
    }

    private fun beginIgnore() {
        ignoreUntil = SystemClock.uptimeMillis() + IGNORE_MS
    }

    private fun inIgnoreWindow(): Boolean = SystemClock.uptimeMillis() < ignoreUntil

    private fun resetScrollState() {
        scrollAccumDx = 0f
        scrollAccumDy = 0f
        lockAccumDx = 0f
        lockAccumDy = 0f
        axisLock = AxisLock.NONE
        removeCallbacks(flushScrollRunnable)
        scrollFlushScheduled = false
    }

    private fun scheduleMoveFlush() {
        if (moveFlushScheduled) return
        moveFlushScheduled = true
        postDelayed(flushMoveRunnable, MOVE_FLUSH_MS)
    }

    private fun flushMoveNow() {
        removeCallbacks(flushMoveRunnable)
        moveFlushScheduled = false
        val dx = accumDx.toInt()
        val dy = accumDy.toInt()
        accumDx = 0f
        accumDy = 0f
        if (dx != 0 || dy != 0) onCommand?.invoke("MOVE $dx $dy")
    }

    private fun discardMove() {
        removeCallbacks(flushMoveRunnable)
        moveFlushScheduled = false
        accumDx = 0f
        accumDy = 0f
    }

    private fun scheduleScrollFlush() {
        if (scrollFlushScheduled) return
        scrollFlushScheduled = true
        postDelayed(flushScrollRunnable, SCROLL_FLUSH_MS)
    }

    private fun flushScrollNow() {
        removeCallbacks(flushScrollRunnable)
        scrollFlushScheduled = false
        val dx = scrollAccumDx.toInt()
        val dy = scrollAccumDy.toInt()
        scrollAccumDx = 0f
        scrollAccumDy = 0f
        if (dx != 0 || dy != 0) onCommand?.invoke("SCROLL $dx $dy")
    }

    companion object {
        private const val SENSITIVITY = 2.2f
        private const val SCROLL_SENSITIVITY = 3f
        private const val MOVE_FLUSH_MS = 16L
        private const val SCROLL_FLUSH_MS = 50L
        private const val TAP_MS = 250L
        private const val LONG_PRESS_MS = 550L
        private const val TAP_SLOP_PX = 20f
        private const val AXIS_LOCK_PX = 15f
        private const val IGNORE_MS = 80L
    }
}
