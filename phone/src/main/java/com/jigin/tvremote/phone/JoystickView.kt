package com.jigin.tvremote.phone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** On-screen D-pad / joystick: arrows for DPAD, optional knob for MOVE, centre OK. */
class JoystickView(context: Context) : View(context) {

    var onCommand: ((String) -> Unit)? = null

    /** When false, hide the knob and use a centre OK button instead (no MOVE). */
    var showKnob: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Max MOVE speed in px per frame at full push (knob mode only). */
    var maxSpeed: Float = 4f + 3 * 3.5f // default level 4
        set(value) {
            field = value.coerceAtLeast(1f)
        }

    private enum class Dir { UP, DOWN, LEFT, RIGHT }

    private val density = resources.displayMetrics.density
    private val tapSlop = 10f * density

    private var cx = 0f
    private var cy = 0f
    private var ringRadius = 0f
    private var knobRadius = 0f
    private var okRadius = 0f
    private var maxTravel = 0f
    private var trackRadius = 0f
    private var arrowHitRadius = 0f
    private var arrowInset = 0f
    private var chevronSize = 0f
    private var knobDotRadius = 0f

    private var knobOx = 0f
    private var knobOy = 0f
    private var dragging = false
    private var pointerId = -1
    private var downTime = 0L
    private var downKnobOx = 0f
    private var downKnobOy = 0f
    private var longPressFired = false
    private var moveRemainX = 0f
    private var moveRemainY = 0f

    private var activeArrow: Dir? = null
    private var centreActive = false
    private var okPressed = false

    private var returnAnimator: ValueAnimator? = null

    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#171B24")
        style = Paint.Style.FILL
    }
    private val ringStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3140")
        style = Paint.Style.STROKE
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3140")
        style = Paint.Style.STROKE
    }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6B7385")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val knobFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222836")
        style = Paint.Style.FILL
    }
    private val knobFillDrag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3140")
        style = Paint.Style.FILL
    }
    private val knobBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5B544")
        style = Paint.Style.STROKE
    }
    private val knobDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val okFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222836")
        style = Paint.Style.FILL
    }
    private val okFillPressed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3545")
        style = Paint.Style.FILL
    }
    private val okBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5B544")
        style = Paint.Style.STROKE
    }
    private val okText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val chevronPath = Path()

    private val longPressRunnable = Runnable {
        if (longPressFired) return@Runnable
        if (showKnob) {
            if (dragging) {
                val moved = hypot(knobOx - downKnobOx, knobOy - downKnobOy)
                if (moved < tapSlop) {
                    longPressFired = true
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onCommand?.invoke("LONGPRESS")
                }
            }
        } else if (centreActive) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onCommand?.invoke("LONGPRESS_START")
        }
    }

    private val arrowRepeatRunnable = object : Runnable {
        override fun run() {
            val dir = activeArrow ?: return
            sendDpad(dir)
            postDelayed(this, DPAD_REPEAT_MS)
        }
    }

    private val moveFrame = object : Runnable {
        override fun run() {
            if (!dragging || !showKnob) return
            emitMoveFrame()
            postOnAnimation(this)
        }
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        val pad = 4f * density // 8dp total
        ringRadius = (min(w, h) / 2f - pad).coerceAtLeast(1f)
        val ringDiameter = ringRadius * 2f
        knobRadius = ringDiameter * 0.32f / 2f
        okRadius = ringDiameter * 0.34f / 2f
        maxTravel = ringRadius * 0.42f
        trackRadius = ringRadius * 0.58f
        arrowHitRadius = ringDiameter * 0.22f / 2f
        arrowInset = ringRadius * 0.22f
        chevronSize = ringRadius * 0.12f
        knobDotRadius = knobRadius * 0.18f

        ringStroke.strokeWidth = (ringDiameter * 0.008f).coerceAtLeast(1f)
        trackPaint.strokeWidth = (ringDiameter * 0.012f).coerceAtLeast(1f)
        val dash = ringDiameter * 0.04f
        trackPaint.pathEffect = DashPathEffect(floatArrayOf(dash, dash * 0.75f), 0f)
        chevronPaint.strokeWidth = (ringDiameter * 0.025f).coerceAtLeast(1.5f)
        knobBorder.strokeWidth = (knobRadius * 0.12f).coerceAtLeast(1.5f)
        okBorder.strokeWidth = 2f * density
        okText.textSize = okRadius * 0.55f
        val shadow = knobRadius * 0.25f
        knobFill.setShadowLayer(shadow, 0f, shadow * 0.4f, Color.parseColor("#80000000"))
        knobFillDrag.setShadowLayer(shadow, 0f, shadow * 0.4f, Color.parseColor("#80000000"))
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, ringRadius, ringFill)
        canvas.drawCircle(cx, cy, ringRadius, ringStroke)

        drawChevron(canvas, Dir.UP)
        drawChevron(canvas, Dir.DOWN)
        drawChevron(canvas, Dir.LEFT)
        drawChevron(canvas, Dir.RIGHT)

        if (showKnob) {
            canvas.drawCircle(cx, cy, trackRadius, trackPaint)
            val kx = cx + knobOx
            val ky = cy + knobOy
            canvas.drawCircle(kx, ky, knobRadius, if (dragging) knobFillDrag else knobFill)
            canvas.drawCircle(kx, ky, knobRadius, knobBorder)
            canvas.drawCircle(kx, ky, knobDotRadius, knobDot)
        } else {
            canvas.drawCircle(cx, cy, okRadius, if (okPressed) okFillPressed else okFill)
            canvas.drawCircle(cx, cy, okRadius, okBorder)
            val textY = cy - (okText.descent() + okText.ascent()) / 2f
            canvas.drawText("OK", cx, textY, okText)
        }
    }

    private fun drawChevron(canvas: Canvas, dir: Dir) {
        val (ax, ay) = arrowCenter(dir)
        val s = chevronSize
        chevronPath.reset()
        when (dir) {
            Dir.UP -> {
                chevronPath.moveTo(ax - s, ay + s * 0.4f)
                chevronPath.lineTo(ax, ay - s * 0.5f)
                chevronPath.lineTo(ax + s, ay + s * 0.4f)
            }
            Dir.DOWN -> {
                chevronPath.moveTo(ax - s, ay - s * 0.4f)
                chevronPath.lineTo(ax, ay + s * 0.5f)
                chevronPath.lineTo(ax + s, ay - s * 0.4f)
            }
            Dir.LEFT -> {
                chevronPath.moveTo(ax + s * 0.4f, ay - s)
                chevronPath.lineTo(ax - s * 0.5f, ay)
                chevronPath.lineTo(ax + s * 0.4f, ay + s)
            }
            Dir.RIGHT -> {
                chevronPath.moveTo(ax - s * 0.4f, ay - s)
                chevronPath.lineTo(ax + s * 0.5f, ay)
                chevronPath.lineTo(ax - s * 0.4f, ay + s)
            }
        }
        canvas.drawPath(chevronPath, chevronPaint)
    }

    private fun arrowCenter(dir: Dir): Pair<Float, Float> {
        val dist = ringRadius - arrowInset
        return when (dir) {
            Dir.UP -> cx to (cy - dist)
            Dir.DOWN -> cx to (cy + dist)
            Dir.LEFT -> (cx - dist) to cy
            Dir.RIGHT -> (cx + dist) to cy
        }
    }

    private fun hitArrow(x: Float, y: Float): Dir? {
        for (dir in Dir.entries) {
            val (ax, ay) = arrowCenter(dir)
            if (hypot(x - ax, y - ay) <= arrowHitRadius) return dir
        }
        return null
    }

    private fun hitKnob(x: Float, y: Float): Boolean {
        val kx = cx + knobOx
        val ky = cy + knobOy
        return hypot(x - kx, y - ky) <= knobRadius * 1.15f
    }

    private fun hitOk(x: Float, y: Float): Boolean =
        hypot(x - cx, y - cy) <= okRadius

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                pointerId = event.getPointerId(0)
                val x = event.x
                val y = event.y
                val arrow = hitArrow(x, y)
                val onCentre = if (showKnob) hitKnob(x, y) else hitOk(x, y)
                if (arrow != null && !onCentre) {
                    activeArrow = arrow
                    centreActive = false
                    sendDpad(arrow)
                    postDelayed(arrowRepeatRunnable, DPAD_HOLD_MS)
                    return true
                }
                if (!showKnob && hitOk(x, y)) {
                    centreActive = true
                    okPressed = true
                    longPressFired = false
                    downTime = SystemClock.uptimeMillis()
                    postDelayed(longPressRunnable, LONG_PRESS_MS)
                    invalidate()
                    return true
                }
                if (showKnob && (hitKnob(x, y) || hypot(x - cx, y - cy) <= maxTravel + knobRadius)) {
                    returnAnimator?.cancel()
                    dragging = true
                    longPressFired = false
                    downTime = SystemClock.uptimeMillis()
                    downKnobOx = knobOx
                    downKnobOy = knobOy
                    moveRemainX = 0f
                    moveRemainY = 0f
                    setKnobFromTouch(x, y)
                    postDelayed(longPressRunnable, LONG_PRESS_MS)
                    postOnAnimation(moveFrame)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeArrow != null) return true
                if (!showKnob && centreActive) {
                    okPressed = hitOk(event.x, event.y)
                    if (!okPressed) removeCallbacks(longPressRunnable)
                    invalidate()
                    return true
                }
                if (showKnob && dragging && event.getPointerId(0) == pointerId) {
                    setKnobFromTouch(event.x, event.y)
                    val moved = hypot(knobOx - downKnobOx, knobOy - downKnobOy)
                    if (moved >= tapSlop) removeCallbacks(longPressRunnable)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(arrowRepeatRunnable)
                removeCallbacks(longPressRunnable)
                if (activeArrow != null) {
                    activeArrow = null
                    return true
                }
                if (!showKnob && centreActive) {
                    val firedLong = longPressFired
                    val wasTap = !firedLong &&
                        event.actionMasked == MotionEvent.ACTION_UP &&
                        hitOk(event.x, event.y) &&
                        SystemClock.uptimeMillis() - downTime < TAP_MS
                    centreActive = false
                    okPressed = false
                    when {
                        firedLong && event.actionMasked == MotionEvent.ACTION_UP ->
                            onCommand?.invoke("LONGPRESS_END")
                        wasTap -> {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onCommand?.invoke("DPAD CENTER")
                        }
                    }
                    invalidate()
                    return true
                }
                if (showKnob && dragging) {
                    dragging = false
                    removeCallbacks(moveFrame)
                    val elapsed = SystemClock.uptimeMillis() - downTime
                    val moved = hypot(knobOx - downKnobOx, knobOy - downKnobOy)
                    val wasTap = !longPressFired && elapsed < TAP_MS && moved < tapSlop
                    if (wasTap) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onCommand?.invoke("CLICK")
                    }
                    animateKnobHome()
                }
            }
        }
        return true
    }

    private fun setKnobFromTouch(x: Float, y: Float) {
        var ox = x - cx
        var oy = y - cy
        val dist = hypot(ox, oy)
        if (dist > maxTravel && dist > 0f) {
            ox = ox / dist * maxTravel
            oy = oy / dist * maxTravel
        }
        knobOx = ox
        knobOy = oy
    }

    private fun emitMoveFrame() {
        val dist = hypot(knobOx, knobOy)
        if (dist < 0.001f || maxTravel < 0.001f) return
        val n = (dist / maxTravel).coerceIn(0f, 1f)
        if (n < DEADZONE) return
        val curve = ((n - DEADZONE) / (1f - DEADZONE))
        val curved = curve * curve
        val speed = curved * maxSpeed
        val ux = knobOx / dist
        val uy = knobOy / dist
        moveRemainX += ux * speed
        moveRemainY += uy * speed
        val dx = moveRemainX.roundToInt()
        val dy = moveRemainY.roundToInt()
        moveRemainX -= dx
        moveRemainY -= dy
        if (dx != 0 || dy != 0) onCommand?.invoke("MOVE $dx $dy")
    }

    private fun animateKnobHome() {
        returnAnimator?.cancel()
        val startX = knobOx
        val startY = knobOy
        returnAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 160
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                knobOx = startX * t
                knobOy = startY * t
                invalidate()
            }
            start()
        }
    }

    private fun sendDpad(dir: Dir) {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onCommand?.invoke("DPAD ${dir.name}")
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(moveFrame)
        removeCallbacks(longPressRunnable)
        removeCallbacks(arrowRepeatRunnable)
        returnAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val DEADZONE = 0.12f
        private const val TAP_MS = 250L
        private const val LONG_PRESS_MS = 550L
        private const val DPAD_HOLD_MS = 400L
        private const val DPAD_REPEAT_MS = 150L
    }
}
