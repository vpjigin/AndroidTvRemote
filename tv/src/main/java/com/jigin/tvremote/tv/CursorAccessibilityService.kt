package com.jigin.tvremote.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/** Draws a cursor overlay and injects tap / swipe / focus gestures for the phone remote. */
class CursorAccessibilityService : AccessibilityService() {

    private enum class GestureOutcome { COMPLETED, REJECTED, CANCELLED, TIMEOUT }
    private enum class Edge { TOP, BOTTOM, LEFT, RIGHT }

    private val mainHandler = Handler(Looper.getMainLooper())
    /** Always obtained from this service in [onServiceConnected] — never applicationContext. */
    private lateinit var windowManager: WindowManager
    private var cursorView: CursorView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var edgeBarView: View? = null
    private var edgeBarLp: WindowManager.LayoutParams? = null
    private var isEdgeBarAttached = false
    /** After one showEdgeBar failure, skip the bar for the rest of this instance's life. */
    private var edgeBarDisabled = false

    private var cursorX = 0f
    private var cursorY = 0f
    private var screenW = 0
    private var screenH = 0

    private var scrollRunning = false
    private var pendingScrollDx = 0
    private var pendingScrollDy = 0
    private var nodeScrollRemainDx = 0
    private var nodeScrollRemainDy = 0

    private var edgeAccumLeft = 0f
    private var edgeAccumRight = 0f
    private var edgeAccumTop = 0f
    private var edgeAccumBottom = 0f
    private var lastEdgeScrollMs = 0L

    /** Once a gesture is cancelled, skip gestures for the rest of the session. */
    @Volatile private var gesturesCancelled = false

    @Volatile private var connected = false

    private val hideRunnable = Runnable {
        if (!connected) return@Runnable
        cursorView?.visibility = View.GONE
    }

    private val hideEdgeBarRunnable = Runnable {
        if (!connected) return@Runnable
        edgeBarView?.visibility = View.GONE
    }

    private val scrollTimeoutRunnable = Runnable {
        if (!connected) return@Runnable
        if (scrollRunning) {
            Log.i(TAG, "scroll gesture timed out with no callback; clearing in-flight flag")
            scrollRunning = false
            val dx = pendingScrollDx
            val dy = pendingScrollDy
            pendingScrollDx = 0
            pendingScrollDy = 0
            if (dx != 0 || dy != 0) dispatchScroll(dx, dy)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Must use the AccessibilityService itself — never applicationContext / window contexts.
        windowManager = this.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val caps = serviceInfo.capabilities
        val canGestures =
            (caps and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        Log.i(TAG, "serviceInfo.capabilities=$caps canPerformGestures=$canGestures")
        connected = true
        createOverlay(isRetry = false)
        // Publish only after this instance is fully ready (avoids stale-instance races).
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlay()
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    fun move(dx: Int, dy: Int) {
        mainHandler.post {
            if (!connected) return@post
            ensureOverlay()
            val maxX = (screenW - 1).toFloat().coerceAtLeast(0f)
            val maxY = (screenH - 1).toFloat().coerceAtLeast(0f)
            val requestedX = cursorX + dx
            val requestedY = cursorY + dy
            val clampedX = requestedX.coerceIn(0f, maxX)
            val clampedY = requestedY.coerceIn(0f, maxY)
            val overflowX = requestedX - clampedX
            val overflowY = requestedY - clampedY
            cursorX = clampedX
            cursorY = clampedY
            updateOverlayPosition()
            showCursor()
            handleEdgeOverflow(overflowX, overflowY)
        }
    }

    /** Blocks up to ~1 s. Call from a background thread. */
    fun click(): String = runClickOrLongPress(long = false)

    /** Blocks up to ~1 s. Call from a background thread. */
    fun longPress(): String = runClickOrLongPress(long = true)

    /** Blocks up to ~1 s. Call from a background thread. */
    fun dpad(dir: String): String = runOnMainBlocking {
        if (dir.equals("CENTER", ignoreCase = true)) performDpadCenter()
        else performDpad(dir)
    }

    fun scroll(dx: Int, dy: Int) {
        mainHandler.post {
            if (!connected) return@post
            ensureOverlay()
            showCursor()
            if (gesturesCancelled) {
                nodeScroll(dx, dy)
                return@post
            }
            if (scrollRunning) {
                pendingScrollDx += dx
                pendingScrollDy += dy
                return@post
            }
            dispatchScroll(dx, dy)
        }
    }

    private fun runClickOrLongPress(long: Boolean): String {
        val label = if (long) "LONGPRESS" else "CLICK"
        if (gesturesCancelled) {
            return runOnMainBlocking { performNodeClick(long) }
        }
        val outcome = runTapGesture(label, durationMs = 100)
        return when (outcome) {
            GestureOutcome.COMPLETED -> "OK gesture"
            GestureOutcome.REJECTED, GestureOutcome.CANCELLED, GestureOutcome.TIMEOUT -> {
                if (outcome == GestureOutcome.CANCELLED) markGesturesCancelled()
                runOnMainBlocking { performNodeClick(long) }
            }
        }
    }

    private fun runTapGesture(label: String, durationMs: Long): GestureOutcome {
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<GestureOutcome?>(null)

        mainHandler.post {
            if (!connected) {
                if (outcome.compareAndSet(null, GestureOutcome.REJECTED)) latch.countDown()
                return@post
            }
            ensureOverlay()
            showCursor()
            val x = cursorX
            val y = cursorY
            // Tiny path — some TVs reject zero-length strokes.
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y + 1f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    Log.i(
                        TAG,
                        "$label onCompleted start=($x,$y) end=(${x + 1},${y + 1}) bounds=${screenW}x$screenH"
                    )
                    if (outcome.compareAndSet(null, GestureOutcome.COMPLETED)) latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.i(
                        TAG,
                        "$label onCancelled start=($x,$y) end=(${x + 1},${y + 1}) bounds=${screenW}x$screenH"
                    )
                    if (outcome.compareAndSet(null, GestureOutcome.CANCELLED)) latch.countDown()
                }
            }
            val accepted = dispatchGesture(gesture, callback, null)
            Log.i(
                TAG,
                "$label dispatchGesture=$accepted start=($x,$y) end=(${x + 1},${y + 1}) bounds=${screenW}x$screenH"
            )
            if (!accepted) {
                if (outcome.compareAndSet(null, GestureOutcome.REJECTED)) latch.countDown()
            }
        }

        if (!latch.await(1, TimeUnit.SECONDS)) {
            Log.i(TAG, "$label gesture timeout (no callback within 1s)")
            return GestureOutcome.TIMEOUT
        }
        return outcome.get() ?: GestureOutcome.TIMEOUT
    }

    private fun markGesturesCancelled() {
        if (!gesturesCancelled) {
            gesturesCancelled = true
            Log.i(TAG, "gestures cancelled once; skipping to node actions for the rest of the session")
        }
    }

    // ---------- Edge scrolling (from MOVE overflow) ----------

    private fun handleEdgeOverflow(overflowX: Float, overflowY: Float) {
        if (overflowX == 0f && overflowY == 0f) {
            edgeAccumLeft = 0f
            edgeAccumRight = 0f
            edgeAccumTop = 0f
            edgeAccumBottom = 0f
            return
        }
        if (overflowX < 0f) {
            edgeAccumLeft += -overflowX
            edgeAccumRight = 0f
        } else if (overflowX > 0f) {
            edgeAccumRight += overflowX
            edgeAccumLeft = 0f
        } else {
            edgeAccumLeft = 0f
            edgeAccumRight = 0f
        }
        if (overflowY < 0f) {
            edgeAccumTop += -overflowY
            edgeAccumBottom = 0f
        } else if (overflowY > 0f) {
            edgeAccumBottom += overflowY
            edgeAccumTop = 0f
        } else {
            edgeAccumTop = 0f
            edgeAccumBottom = 0f
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastEdgeScrollMs < EDGE_SCROLL_THROTTLE_MS) return

        val edge = when {
            edgeAccumBottom > EDGE_SCROLL_THRESHOLD -> {
                edgeAccumBottom -= EDGE_SCROLL_THRESHOLD
                Edge.BOTTOM
            }
            edgeAccumTop > EDGE_SCROLL_THRESHOLD -> {
                edgeAccumTop -= EDGE_SCROLL_THRESHOLD
                Edge.TOP
            }
            edgeAccumRight > EDGE_SCROLL_THRESHOLD -> {
                edgeAccumRight -= EDGE_SCROLL_THRESHOLD
                Edge.RIGHT
            }
            edgeAccumLeft > EDGE_SCROLL_THRESHOLD -> {
                edgeAccumLeft -= EDGE_SCROLL_THRESHOLD
                Edge.LEFT
            }
            else -> null
        } ?: return

        lastEdgeScrollMs = now
        edgeScroll(edge)
    }

    private fun edgeScroll(edge: Edge) {
        val dir = edge.name.lowercase()
        val vertical = edge == Edge.TOP || edge == Edge.BOTTOM
        val positive = edge == Edge.BOTTOM || edge == Edge.RIGHT

        // a) scrollable ancestor of the node at the cursor
        var via = "a"
        var scrollable = scrollableAt(cursorX, cursorY)

        // b) node 150 px inside the edge (toward centre) and its scrollable ancestor
        if (scrollable == null) {
            via = "b"
            val (ix, iy) = inwardPoint(edge, 150f)
            scrollable = scrollableAt(ix, iy)
        }

        // c) largest suitable visible scrollable in active windows
        if (scrollable == null) {
            via = "c"
            scrollable = findBestScrollable(edge)
        }

        if (scrollable != null) {
            try {
                val ok = performScrollAction(scrollable, vertical = vertical, positive = positive)
                Log.i(TAG, "edgeScroll dir=$dir via=$via result=$ok")
            } finally {
                scrollable.recycle()
            }
        } else {
            // d) Leanback-style focus navigation (same as DPAD)
            via = "dpad"
            val dpadDir = when (edge) {
                Edge.TOP -> "UP"
                Edge.BOTTOM -> "DOWN"
                Edge.LEFT -> "LEFT"
                Edge.RIGHT -> "RIGHT"
            }
            val ok = performDpad(dpadDir).startsWith("OK")
            Log.i(TAG, "edgeScroll dir=$dir via=$via result=$ok")
        }

        try {
            if (!edgeBarDisabled) showEdgeBar(edge)
        } catch (e: Exception) {
            Log.e(TAG, "showEdgeBar failed: ${e.javaClass.simpleName}: ${e.message}", e)
            edgeBarDisabled = true
        }
    }

    private fun scrollableAt(x: Float, y: Float): AccessibilityNodeInfo? {
        val leaf = nodeAt(x, y) ?: return null
        return try {
            findAncestor(leaf) { it.isScrollable }
        } finally {
            leaf.recycle()
        }
    }

    private fun inwardPoint(edge: Edge, inset: Float): Pair<Float, Float> {
        val maxX = (screenW - 1).toFloat().coerceAtLeast(0f)
        val maxY = (screenH - 1).toFloat().coerceAtLeast(0f)
        return when (edge) {
            Edge.TOP -> cursorX.coerceIn(0f, maxX) to inset.coerceIn(0f, maxY)
            Edge.BOTTOM -> cursorX.coerceIn(0f, maxX) to (maxY - inset).coerceIn(0f, maxY)
            Edge.LEFT -> inset.coerceIn(0f, maxX) to cursorY.coerceIn(0f, maxY)
            Edge.RIGHT -> (maxX - inset).coerceIn(0f, maxX) to cursorY.coerceIn(0f, maxY)
        }
    }

    private fun findBestScrollable(edge: Edge): AccessibilityNodeInfo? {
        val candidates = ArrayList<AccessibilityNodeInfo>()
        fun absorbRoot(root: AccessibilityNodeInfo?) {
            if (root == null) return
            collectScrollables(root, candidates)
            root.recycle()
        }
        absorbRoot(rootInActiveWindow)
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!wins.isNullOrEmpty()) {
            for (window in wins) {
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                absorbRoot(window.root)
            }
        }
        if (candidates.isEmpty()) return null

        val dirActionId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            when (edge) {
                Edge.BOTTOM -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                Edge.TOP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                Edge.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                Edge.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
            }
        } else {
            -1
        }

        fun hasDirectional(node: AccessibilityNodeInfo): Boolean =
            dirActionId >= 0 && node.actionList.any { it.id == dirActionId }

        fun overlapsCursorStrip(node: AccessibilityNodeInfo): Boolean {
            val b = Rect()
            node.getBoundsInScreen(b)
            return when (edge) {
                Edge.LEFT, Edge.RIGHT -> b.top <= cursorY && b.bottom >= cursorY
                Edge.TOP, Edge.BOTTOM -> b.left <= cursorX && b.right >= cursorX
            }
        }

        fun area(node: AccessibilityNodeInfo): Int {
            val b = Rect()
            node.getBoundsInScreen(b)
            return (b.width().coerceAtLeast(0) * b.height().coerceAtLeast(0))
        }

        fun rank(node: AccessibilityNodeInfo): Int {
            val dir = hasDirectional(node)
            val ov = overlapsCursorStrip(node)
            return when {
                dir && ov -> 3
                dir -> 2
                ov -> 1
                else -> 0
            }
        }

        var best: AccessibilityNodeInfo? = null
        var bestRank = -1
        var bestArea = -1
        for (node in candidates) {
            val r = rank(node)
            val a = area(node)
            if (r > bestRank || (r == bestRank && a > bestArea)) {
                best?.recycle()
                best = node
                bestRank = r
                bestArea = a
            } else {
                node.recycle()
            }
        }
        return best
    }

    private fun collectScrollables(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isScrollable && node.isVisibleToUser) {
            out.add(AccessibilityNodeInfo.obtain(node))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectScrollables(child, out)
            child.recycle()
        }
    }

    private fun showEdgeBar(edge: Edge) {
        if (!connected || edgeBarDisabled) return
        if (!::windowManager.isInitialized) return
        refreshScreenSize()
        val bar = 6
        val w: Int
        val h: Int
        val px: Int
        val py: Int
        when (edge) {
            Edge.TOP -> {
                w = screenW; h = bar; px = 0; py = 0
            }
            Edge.BOTTOM -> {
                w = screenW; h = bar; px = 0; py = (screenH - bar).coerceAtLeast(0)
            }
            Edge.LEFT -> {
                w = bar; h = screenH; px = 0; py = 0
            }
            Edge.RIGHT -> {
                w = bar; h = screenH; px = (screenW - bar).coerceAtLeast(0); py = 0
            }
        }

        if (!isEdgeBarAttached) {
            val view = View(this).apply { setBackgroundColor(Color.parseColor("#F5B544")) }
            val lp = WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = px
                y = py
            }
            if (!wmAddView(view, lp)) return
            edgeBarView = view
            edgeBarLp = lp
            isEdgeBarAttached = true
        } else {
            val view = edgeBarView ?: return
            val lp = edgeBarLp ?: return
            lp.width = w
            lp.height = h
            lp.x = px
            lp.y = py
            wmUpdateViewLayout(view, lp)
        }
        edgeBarView?.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideEdgeBarRunnable)
        mainHandler.postDelayed(hideEdgeBarRunnable, 300)
    }

    // ---------- DPAD focus navigation ----------

    private fun hideCursorOverlay() {
        cursorView?.visibility = View.GONE
        mainHandler.removeCallbacks(hideRunnable)
    }

    private fun performDpadCenter(): String {
        hideCursorOverlay()
        val focused = findFocusAcrossWindows(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            try {
                val focusedName = focused.className?.toString() ?: "?"
                val clickable = findAncestor(focused) {
                    it.isClickable || hasAction(it, AccessibilityNodeInfo.ACTION_CLICK)
                }
                val target = clickable ?: focused
                try {
                    val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    logNodeAction("ACTION_CLICK (dpad CENTER)", target, ok)
                    Log.i(
                        TAG,
                        "dpad CENTER focused=$focusedName next=null via=focus result=$ok"
                    )
                    return if (ok) "OK" else "ERR click failed"
                } finally {
                    if (clickable != null) clickable.recycle()
                }
            } finally {
                focused.recycle()
            }
        }
        // Nothing focused → click at cursor (node path; already on main thread).
        val result = performNodeClick(long = false)
        val ok = result.startsWith("OK")
        Log.i(TAG, "dpad CENTER focused=null next=null via=none result=$ok")
        return if (ok) "OK" else result
    }

    private fun performDpad(dir: String): String {
        hideCursorOverlay()
        val focusDir = when (dir.uppercase()) {
            "UP" -> View.FOCUS_UP
            "DOWN" -> View.FOCUS_DOWN
            "LEFT" -> View.FOCUS_LEFT
            "RIGHT" -> View.FOCUS_RIGHT
            else -> return "ERR unknown direction"
        }
        val edge = when (dir.uppercase()) {
            "UP" -> Edge.TOP
            "DOWN" -> Edge.BOTTOM
            "LEFT" -> Edge.LEFT
            "RIGHT" -> Edge.RIGHT
            else -> Edge.BOTTOM
        }

        var focused = findFocusAcrossWindows(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused == null) {
            focused = nearestFocusableToCursor()
            if (focused != null) {
                val ok = focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                logNodeAction("ACTION_FOCUS (nearest)", focused, ok)
            }
        }

        val focusedName = focused?.className?.toString() ?: "null"
        if (focused != null) {
            try {
                val next = focused.focusSearch(focusDir)
                if (next != null) {
                    try {
                        val ok = next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        logNodeAction("ACTION_FOCUS (dpad $dir)", next, ok)
                        Log.i(
                            TAG,
                            "dpad $dir focused=$focusedName next=${next.className} via=focus result=$ok"
                        )
                        return if (ok) "OK" else "ERR no focusable in that direction"
                    } finally {
                        next.recycle()
                    }
                }
                val scrolled = dpadScrollFallback(focused, edge)
                Log.i(
                    TAG,
                    "dpad $dir focused=$focusedName next=null via=scroll result=$scrolled"
                )
                return if (scrolled) "OK" else "ERR no focusable in that direction"
            } finally {
                focused.recycle()
            }
        }
        Log.i(TAG, "dpad $dir focused=null next=null via=none result=false")
        return "ERR no focusable in that direction"
    }

    private fun dpadScrollFallback(from: AccessibilityNodeInfo, edge: Edge): Boolean {
        val scrollable = findAncestor(from) { it.isScrollable } ?: return false
        try {
            val ok = when (edge) {
                Edge.BOTTOM -> performScrollAction(scrollable, vertical = true, positive = true)
                Edge.TOP -> performScrollAction(scrollable, vertical = true, positive = false)
                Edge.RIGHT -> performScrollAction(scrollable, vertical = false, positive = true)
                Edge.LEFT -> performScrollAction(scrollable, vertical = false, positive = false)
            }
            try {
                if (!edgeBarDisabled) showEdgeBar(edge)
            } catch (e: Exception) {
                Log.e(TAG, "showEdgeBar failed: ${e.javaClass.simpleName}: ${e.message}", e)
                edgeBarDisabled = true
            }
            return ok
        } finally {
            scrollable.recycle()
        }
    }

    private fun findFocusAcrossWindows(focusType: Int): AccessibilityNodeInfo? {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!wins.isNullOrEmpty()) {
            for (i in wins.indices.reversed()) {
                val window = wins[i]
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = window.root ?: continue
                val focused = root.findFocus(focusType)
                root.recycle()
                if (focused != null) return focused
            }
        }
        return rootInActiveWindow?.findFocus(focusType)
    }

    private fun nearestFocusableToCursor(): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestDist = Float.MAX_VALUE
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        fun considerRoot(root: AccessibilityNodeInfo) {
            collectFocusables(root) { node ->
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val nx = bounds.exactCenterX()
                val ny = bounds.exactCenterY()
                val d = hypot(nx - cursorX, ny - cursorY)
                if (d < bestDist) {
                    best?.recycle()
                    best = AccessibilityNodeInfo.obtain(node)
                    bestDist = d
                }
            }
            root.recycle()
        }
        if (!wins.isNullOrEmpty()) {
            for (window in wins) {
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = window.root ?: continue
                considerRoot(root)
            }
        } else {
            rootInActiveWindow?.let { considerRoot(it) }
        }
        return best
    }

    private fun collectFocusables(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        if (node.isFocusable && node.isVisibleToUser) visit(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectFocusables(child, visit)
            child.recycle()
        }
    }

    private fun moveCursorToNodeCenter(node: AccessibilityNodeInfo) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        cursorX = bounds.exactCenterX().coerceIn(0f, (screenW - 1).toFloat().coerceAtLeast(0f))
        cursorY = bounds.exactCenterY().coerceIn(0f, (screenH - 1).toFloat().coerceAtLeast(0f))
        updateOverlayPosition()
        showCursor()
    }

    // ---------- Node helpers ----------

    private fun nodeAt(x: Float, y: Float): AccessibilityNodeInfo? {
        val ix = x.toInt()
        val iy = y.toInt()
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!wins.isNullOrEmpty()) {
            // Topmost first.
            for (i in wins.indices.reversed()) {
                val window = wins[i]
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = window.root ?: continue
                val found = deepestNodeAt(root, ix, iy)
                root.recycle()
                if (found != null) return found
            }
        }
        val root = rootInActiveWindow ?: return null
        val found = deepestNodeAt(root, ix, iy)
        root.recycle()
        return found
    }

    private fun deepestNodeAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null

        var best: AccessibilityNodeInfo? = null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = deepestNodeAt(child, x, y)
            child.recycle()
            if (found != null) {
                best?.recycle()
                best = found
            }
        }
        return best ?: AccessibilityNodeInfo.obtain(node)
    }

    private fun performNodeClick(long: Boolean): String {
        val err = "ERR nothing clickable at cursor"
        val leaf = nodeAt(cursorX, cursorY) ?: return err
        try {
            val target = if (long) {
                findAncestor(leaf) { it.isLongClickable || hasAction(it, AccessibilityNodeInfo.ACTION_LONG_CLICK) }
                    ?: findAncestor(leaf) { it.isFocusable }
            } else {
                findAncestor(leaf) { it.isClickable || hasAction(it, AccessibilityNodeInfo.ACTION_CLICK) }
                    ?: findAncestor(leaf) { it.isFocusable }
            } ?: return err

            try {
                val focusOk = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                logNodeAction("ACTION_FOCUS", target, focusOk)
                val action = if (long) {
                    AccessibilityNodeInfo.ACTION_LONG_CLICK
                } else {
                    AccessibilityNodeInfo.ACTION_CLICK
                }
                val actionName = if (long) "ACTION_LONG_CLICK" else "ACTION_CLICK"
                val ok = target.performAction(action)
                logNodeAction(actionName, target, ok)
                return if (ok) "OK node" else err
            } finally {
                target.recycle()
            }
        } finally {
            leaf.recycle()
        }
    }

    private fun findAncestor(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        while (current != null) {
            if (predicate(current)) return current
            val parent = current.parent
            current.recycle()
            current = parent
        }
        return null
    }

    private fun hasAction(node: AccessibilityNodeInfo, actionId: Int): Boolean =
        node.actionList.any { it.id == actionId }

    private fun nodeScroll(dx: Int, dy: Int) {
        nodeScrollRemainDx += dx
        nodeScrollRemainDy += dy

        val leaf = nodeAt(cursorX, cursorY) ?: return
        val scrollable = try {
            findAncestor(leaf) { it.isScrollable } ?: return
        } finally {
            leaf.recycle()
        }

        try {
            var actions = 0
            while (actions < 3) {
                val useY = abs(nodeScrollRemainDy) >= SCROLL_STEP_PX &&
                    abs(nodeScrollRemainDy) >= abs(nodeScrollRemainDx)
                val useX = abs(nodeScrollRemainDx) >= SCROLL_STEP_PX
                if (!useY && !useX) break

                val ok = if (useY) {
                    val dirDown = nodeScrollRemainDy < 0 // fingers up → content up → SCROLL_DOWN
                    val performed = performScrollAction(scrollable, vertical = true, positive = dirDown)
                    if (performed) {
                        nodeScrollRemainDy -= sign(nodeScrollRemainDy.toFloat()).toInt() * SCROLL_STEP_PX
                    }
                    performed
                } else {
                    val dirRight = nodeScrollRemainDx < 0 // fingers left → content left → SCROLL_RIGHT
                    val performed = performScrollAction(scrollable, vertical = false, positive = dirRight)
                    if (performed) {
                        nodeScrollRemainDx -= sign(nodeScrollRemainDx.toFloat()).toInt() * SCROLL_STEP_PX
                    }
                    performed
                }
                if (!ok) break
                actions++
            }
        } finally {
            scrollable.recycle()
        }
    }

    /**
     * @param positive for vertical: true = ACTION_SCROLL_DOWN; for horizontal: true = ACTION_SCROLL_RIGHT
     */
    private fun performScrollAction(
        node: AccessibilityNodeInfo,
        vertical: Boolean,
        positive: Boolean,
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val directional = when {
                vertical && positive -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                vertical && !positive -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                !vertical && positive -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                else -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            }
            if (node.actionList.any { it.id == directional.id }) {
                val ok = node.performAction(directional.id)
                logNodeAction(directional.label?.toString() ?: "SCROLL_DIR", node, ok)
                if (ok) return true
            }
        }
        // Fall back to forward/backward.
        val action = if (positive) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val name = if (positive) "ACTION_SCROLL_FORWARD" else "ACTION_SCROLL_BACKWARD"
        val ok = node.performAction(action)
        logNodeAction(name, node, ok)
        return ok
    }

    private fun logNodeAction(method: String, node: AccessibilityNodeInfo, result: Boolean) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        Log.i(
            TAG,
            "nodeAction method=$method className=${node.className} " +
                "viewIdResourceName=${node.viewIdResourceName} bounds=$bounds result=$result"
        )
    }

    private fun runOnMainBlocking(block: () -> String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return if (connected) block() else "ERR accessibility off"
        }
        val latch = CountDownLatch(1)
        val result = AtomicReference("ERR accessibility off")
        mainHandler.post {
            try {
                if (connected) result.set(block())
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
        return result.get()
    }

    // ---------- Gesture scroll ----------

    private fun dispatchScroll(dx: Int, dy: Int) {
        val margin = 10f
        val minX = margin
        val maxX = (screenW - 1).toFloat().coerceAtLeast(minX) - margin
        val minY = margin
        val maxY = (screenH - 1).toFloat().coerceAtLeast(minY) - margin
        if (maxX < minX || maxY < minY) return

        val startX = cursorX.coerceIn(minX, maxX)
        val startY = cursorY.coerceIn(minY, maxY)
        val endX = (cursorX - dx).coerceIn(minX, maxX)
        val endY = (cursorY - dy).coerceIn(minY, maxY)
        if (hypot(endX - startX, endY - startY) < 5f) return

        scrollRunning = true
        mainHandler.removeCallbacks(scrollTimeoutRunnable)
        mainHandler.postDelayed(scrollTimeoutRunnable, 1_000)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 200)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.i(
                    TAG,
                    "SCROLL onCompleted start=($startX,$startY) end=($endX,$endY) bounds=${screenW}x$screenH"
                )
                mainHandler.post {
                    if (!connected) return@post
                    mainHandler.removeCallbacks(scrollTimeoutRunnable)
                    onScrollGestureFinished()
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.i(
                    TAG,
                    "SCROLL onCancelled start=($startX,$startY) end=($endX,$endY) bounds=${screenW}x$screenH"
                )
                mainHandler.post {
                    if (!connected) return@post
                    mainHandler.removeCallbacks(scrollTimeoutRunnable)
                    markGesturesCancelled()
                    scrollRunning = false
                    val pdx = pendingScrollDx + dx
                    val pdy = pendingScrollDy + dy
                    pendingScrollDx = 0
                    pendingScrollDy = 0
                    nodeScroll(pdx, pdy)
                }
            }
        }
        val accepted = dispatchGesture(gesture, callback, null)
        Log.i(
            TAG,
            "SCROLL dispatchGesture=$accepted start=($startX,$startY) end=($endX,$endY) bounds=${screenW}x$screenH"
        )
        if (!accepted) {
            mainHandler.removeCallbacks(scrollTimeoutRunnable)
            scrollRunning = false
            markGesturesCancelled()
            val pdx = pendingScrollDx + dx
            val pdy = pendingScrollDy + dy
            pendingScrollDx = 0
            pendingScrollDy = 0
            nodeScroll(pdx, pdy)
        }
    }

    private fun onScrollGestureFinished() {
        scrollRunning = false
        val dx = pendingScrollDx
        val dy = pendingScrollDy
        pendingScrollDx = 0
        pendingScrollDy = 0
        if (dx != 0 || dy != 0) dispatchScroll(dx, dy)
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    private fun createOverlay(isRetry: Boolean) {
        if (!connected) return
        if (!::windowManager.isInitialized) return
        if (cursorView != null) return
        refreshScreenSize()
        cursorX = screenW / 2f
        cursorY = screenH / 2f

        val sizePx = (28 * resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val cx = cursorX.toInt()
        val cy = cursorY.toInt()
        val view = CursorView(this)
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cx
            y = cy
        }
        if (!wmAddView(view, lp)) {
            if (!isRetry && connected) {
                mainHandler.postDelayed({
                    if (!connected) return@postDelayed
                    createOverlay(isRetry = true)
                }, 500)
            }
            return
        }
        cursorView = view
        layoutParams = lp
        view.visibility = View.GONE
    }

    private fun ensureOverlay() {
        if (!connected) return
        if (cursorView == null) createOverlay(isRetry = false)
        else refreshScreenSize()
    }

    private fun removeOverlay() {
        if (::windowManager.isInitialized) {
            cursorView?.let { wmRemoveView(it) }
            edgeBarView?.let { wmRemoveView(it) }
        }
        cursorView = null
        layoutParams = null
        edgeBarView = null
        edgeBarLp = null
        isEdgeBarAttached = false
    }

    private fun updateOverlayPosition() {
        if (!connected) return
        val view = cursorView ?: return
        val lp = layoutParams ?: return
        lp.x = cursorX.toInt()
        lp.y = cursorY.toInt()
        wmUpdateViewLayout(view, lp)
    }

    private fun showCursor() {
        if (!connected) return
        cursorView?.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, 5000)
    }

    private fun refreshScreenSize() {
        if (!::windowManager.isInitialized) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.currentWindowMetrics.bounds
                screenW = bounds.width()
                screenH = bounds.height()
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)
                screenW = metrics.widthPixels
                screenH = metrics.heightPixels
            }
        } catch (e: Exception) {
            Log.e(TAG, "refreshScreenSize failed", e)
        }
    }

    private fun wmAddView(view: View, lp: WindowManager.LayoutParams): Boolean {
        Log.i(
            TAG,
            "addView type=${lp.type} wmFrom=${this.javaClass.simpleName} connected=$connected"
        )
        return try {
            windowManager.addView(view, lp)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "addView failed: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "addView failed: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        } catch (e: IllegalStateException) {
            Log.e(TAG, "addView failed: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    private fun wmUpdateViewLayout(view: View, lp: WindowManager.LayoutParams) {
        if (!isEdgeBarAttached && view === edgeBarView) return
        try {
            windowManager.updateViewLayout(view, lp)
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "updateViewLayout failed: ${e.javaClass.simpleName}: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "updateViewLayout failed: ${e.javaClass.simpleName}: ${e.message}", e)
        } catch (e: IllegalStateException) {
            Log.e(TAG, "updateViewLayout failed: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    private fun wmRemoveView(view: View) {
        try {
            windowManager.removeView(view)
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "removeView failed: ${e.javaClass.simpleName}: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "removeView failed: ${e.javaClass.simpleName}: ${e.message}", e)
        } catch (e: IllegalStateException) {
            Log.e(TAG, "removeView failed: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    /** White arrow with a dark outline; tip is at the top-left (cursor hotspot). */
    private class CursorView(context: android.content.Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            path.reset()
            path.moveTo(1f, 1f)
            path.lineTo(1f, h * 0.85f)
            path.lineTo(w * 0.32f, h * 0.62f)
            path.lineTo(w * 0.55f, h * 0.98f)
            path.lineTo(w * 0.72f, h * 0.90f)
            path.lineTo(w * 0.42f, h * 0.52f)
            path.lineTo(w * 0.95f, h * 0.52f)
            path.close()
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
        }
    }

    companion object {
        private const val TAG = "TvRemote"
        private const val SCROLL_STEP_PX = 120
        private const val EDGE_SCROLL_THRESHOLD = 60f
        private const val EDGE_SCROLL_THROTTLE_MS = 180L

        @Volatile
        var instance: CursorAccessibilityService? = null
    }
}
