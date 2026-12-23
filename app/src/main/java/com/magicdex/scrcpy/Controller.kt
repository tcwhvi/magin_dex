package com.magicdex.scrcpy

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Sends MagicDex / scrcpy control messages and translates touchpad & raw evdev mouse
 * input into virtual-display events.
 *
 * Performance & UX enhancements:
 * - Batched queue draining (`drainTo` + single `output.flush()` per burst)
 * - Coalesced touchpad hover moves aligned to display VSYNC
 * - Lock-free/off-UI fast path for raw evdev mouse movement and scroll wheel
 * - Velocity-adaptive S-curve pointer acceleration for external physical mice
 * - Exponentially decaying two-finger scroll kinetic fling
 * - UTF-8 character-boundary chunking for arbitrary-length text injection
 * - Binary Binder opcodes (`resizeTask`, `focusTask`, `queryTasks`) to `tf.Helper`
 */
class Controller(
    private val output: OutputStream,
) {
    companion object {
        private const val TAG = "Controller"

        private const val TYPE_INJECT_KEYCODE = 0
        private const val TYPE_INJECT_TEXT = 1
        private const val TYPE_INJECT_TOUCH_EVENT = 2
        private const val TYPE_INJECT_SCROLL_EVENT = 3

        /** MagicDex helper: re-pull the output Surface from SurfaceBridge. */
        private const val TYPE_SURFACE_REFRESH = 0x60
        /** MagicDex helper: resize task via IActivityTaskManager Binder. */
        private const val TYPE_RESIZE_TASK = 0x61
        /** MagicDex helper: focus task (-1 = top task on virtual display) via Binder. */
        private const val TYPE_FOCUS_TASK = 0x62
        /** MagicDex helper: query tasks on display via IActivityTaskManager Binder. */
        private const val TYPE_QUERY_TASKS = 0x63

        private const val MAX_TEXT_CHUNK_BYTES = 280

        private const val POINTER_ID_MOUSE = -1L
        private const val POINTER_ID_PHYSICAL_MOUSE = -2L
        private const val BUTTON_PRIMARY = 1 // MotionEvent.BUTTON_PRIMARY

        /** Finger travel (in video px) equal to one scroll-wheel notch. */
        private const val SCROLL_PX_PER_TICK = 64f

        /** Border band (view px) inside which a pinned absolute pointer gets nudged. */
        private const val EDGE_PX = 6f

        /** Position change (view px) below which a pointer counts as pinned. */
        private const val PIN_EPS = 0.5f

        private const val MAX_PAD_STEP = 320f
        private const val MAX_PAD_SPEED = 30f
        private const val PAD_DIRECTIONALITY = 0.4f
        private const val PAD_TAIL_STEP = 3.5f
        private const val PAD_TAIL_SPEED = 0.35f
        private const val PAD_TAIL_RELEASE = 8f
        private const val PAD_TAIL_SHRINK = 0.75f
        private const val PAD_TAIL_FRAMES = 6

        /** Minimum two-finger lift speed (ticks/ms) required to trigger kinetic scroll fling. */
        private const val FLING_START_SPEED = 0.0045f
        /** Speed (ticks/ms) below which kinetic scroll fling terminates. */
        private const val FLING_STOP_SPEED = 0.0005f
        /** Per-frame (8.33ms @ 120Hz) velocity retention factor for smooth touchpad inertia. */
        private const val FLING_DECAY_PER_8MS = 0.925f
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    private val cursorLock = Any()

    /** Notifies ViewerActivity's on-demand Choreographer that pointer/fling state needs a frame. */
    @Volatile
    var onPointerDirty: (() -> Unit)? = null
    private val dirtySignalPending = AtomicBoolean(false)

    /**
     * Optional desktop-shell scroll interceptor (active only while the App Drawer is open).
     * Returning true consumes the scroll delta in video coordinates.
     */
    @Volatile
    var onDesktopScroll: ((vx: Float, vy: Float, vScroll: Float) -> Boolean)? = null

    /** True while desktop overlays (e.g. open App Drawer) want to intercept scroll wheel on UI thread. */
    @Volatile
    var desktopInterceptsScroll = false

    @Volatile
    var sentCount = 0
        private set

    @Volatile
    var downCount = 0
        private set

    @Volatile
    var upCount = 0
        private set

    @Volatile
    var keyEvents = 0
        private set

    @Volatile
    var keyDropped = 0
        private set

    val queueDepth: Int
        get() = queue.size

    fun recordDroppedKey() {
        keyDropped++
    }

    @Volatile
    private var running = true

    private val senderThread = Thread({
        val batch = ArrayList<ByteArray>(64)
        try {
            while (running) {
                val first = queue.take()
                output.write(first)
                batch.clear()
                queue.drainTo(batch, 63)
                for (i in 0 until batch.size) {
                    output.write(batch[i])
                }
                output.flush()
            }
        } catch (_: InterruptedException) {
            // stop() interrupts us; done.
        } catch (e: IOException) {
            if (running) Log.w(TAG, "Control socket write failed", e)
        }
    }, "magicdex-control-send")

    fun start() {
        senderThread.start()
    }

    fun stop() {
        running = false
        scrollFlingActive = false
        senderThread.interrupt()
    }

    private fun signalPointerDirty() {
        val cb = onPointerDirty ?: return
        if (dirtySignalPending.compareAndSet(false, true)) {
            cb.invoke()
        }
    }

    /** Called at the start of ViewerActivity's VSYNC tick to re-arm dirty notifications. */
    fun acknowledgeFrameTick() {
        dirtySignalPending.set(false)
    }

    /** True when another Choreographer frame is needed for coalesced pointer moves or scroll fling. */
    fun hasPendingWork(): Boolean = pendingPointerMove || scrollFlingActive

    /** Sends a full key press (down + up) to the mirrored display's focus. */
    fun sendKeyPress(keycode: Int) {
        sendKey(KeyEvent.ACTION_DOWN, keycode)
        sendKey(KeyEvent.ACTION_UP, keycode)
    }

    /** Tells the helper the output Surface in SurfaceBridge changed. */
    fun notifySurfaceChanged() {
        queue.offer(byteArrayOf(TYPE_SURFACE_REFRESH.toByte()))
    }

    /** Sends a zero-fork Binder task resize request to tf.Helper. */
    fun sendTaskResize(taskId: Int, left: Int, top: Int, right: Int, bottom: Int) {
        val buf = ByteBuffer.allocate(21)
        buf.put(TYPE_RESIZE_TASK.toByte())
        buf.putInt(taskId)
        buf.putInt(left)
        buf.putInt(top)
        buf.putInt(right)
        buf.putInt(bottom)
        queue.offer(buf.array())
    }

    /** Sends a zero-fork Binder task focus request (-1 = top visible task on virtual display). */
    fun sendTaskFocus(taskId: Int) {
        val buf = ByteBuffer.allocate(5)
        buf.put(TYPE_FOCUS_TASK.toByte())
        buf.putInt(taskId)
        queue.offer(buf.array())
    }

    /** Requests a zero-fork Binder task list snapshot from tf.Helper. */
    fun sendQueryTasks(seq: Int, targetDisplayId: Int) {
        val buf = ByteBuffer.allocate(9)
        buf.put(TYPE_QUERY_TASKS.toByte())
        buf.putInt(seq)
        buf.putInt(targetDisplayId)
        queue.offer(buf.array())
    }

    /** Forwards a physical keyboard event (including repeat/modifier state). */
    fun sendKeyEvent(action: Int, keycode: Int, repeat: Int, metaState: Int) {
        sendKey(action, keycode, repeat, metaState)
    }

    /**
     * Injects a text string as key events on the device, splitting arbitrary-length
     * strings cleanly along Unicode code-point boundaries so >300-byte strings are
     * never silently dropped or split mid-character.
     */
    fun injectText(text: String) {
        if (text.isEmpty()) return
        var chunkStart = 0
        var chunkBytes = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val chars = Character.charCount(cp)
            val utf8Len = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (chunkBytes + utf8Len > MAX_TEXT_CHUNK_BYTES && i > chunkStart) {
                enqueueTextChunk(text.substring(chunkStart, i))
                chunkStart = i
                chunkBytes = 0
            }
            chunkBytes += utf8Len
            i += chars
        }
        if (chunkStart < text.length) {
            enqueueTextChunk(text.substring(chunkStart))
        }
    }

    private fun enqueueTextChunk(chunk: String) {
        val bytes = chunk.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return
        val buffer = ByteBuffer.allocate(5 + bytes.size)
        buffer.put(TYPE_INJECT_TEXT.toByte())
        buffer.putInt(bytes.size)
        buffer.put(bytes)
        queue.offer(buffer.array())
    }

    fun sendKeyCombo(codes: IntArray) {
        if (codes.isEmpty()) return
        val mods = ArrayList<Int>(2)
        val keys = ArrayList<Int>(2)
        var meta = 0
        for (c in codes) {
            val bit = modifierMeta(c)
            if (bit != 0) {
                mods.add(c)
                meta = meta or bit
            } else {
                keys.add(c)
            }
        }
        if (keys.isEmpty()) {
            var m = 0
            for (c in mods) {
                m = m or modifierMeta(c)
                sendKey(KeyEvent.ACTION_DOWN, c, 0, m)
            }
            for (i in mods.indices.reversed()) {
                m = m and modifierMeta(mods[i]).inv()
                sendKey(KeyEvent.ACTION_UP, mods[i], 0, m)
            }
            return
        }
        var downMeta = 0
        for (c in mods) {
            downMeta = downMeta or modifierMeta(c)
            sendKey(KeyEvent.ACTION_DOWN, c, 0, downMeta)
        }
        for (k in keys) {
            sendKey(KeyEvent.ACTION_DOWN, k, 0, meta)
            sendKey(KeyEvent.ACTION_UP, k, 0, meta)
        }
        var upMeta = meta
        for (i in mods.indices.reversed()) {
            upMeta = upMeta and modifierMeta(mods[i]).inv()
            sendKey(KeyEvent.ACTION_UP, mods[i], 0, upMeta)
        }
    }

    private fun modifierMeta(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
        KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
        KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
        else -> 0
    }

    private fun sendKey(action: Int, keycode: Int, repeat: Int = 0, metaState: Int = 0) {
        val buffer = ByteBuffer.allocate(14)
        buffer.put(TYPE_INJECT_KEYCODE.toByte())
        buffer.put(action.toByte())
        buffer.putInt(keycode)
        buffer.putInt(repeat)
        buffer.putInt(metaState)
        keyEvents++
        queue.offer(buffer.array())
    }

    private fun sendMouse(
        action: Int,
        x: Int,
        y: Int,
        videoWidth: Int,
        videoHeight: Int,
        pressure: Float,
        actionButton: Int,
        buttons: Int,
        pointerId: Long = POINTER_ID_MOUSE,
    ) {
        val buffer = ByteBuffer.allocate(32)
        buffer.put(TYPE_INJECT_TOUCH_EVENT.toByte())
        buffer.put(action.toByte())
        buffer.putLong(pointerId)
        buffer.putInt(x)
        buffer.putInt(y)
        buffer.putShort(videoWidth.toShort())
        buffer.putShort(videoHeight.toShort())
        buffer.putShort(pressureToU16FixedPoint(pressure))
        buffer.putInt(actionButton)
        buffer.putInt(buttons)
        sentCount++
        when (action) {
            MotionEvent.ACTION_DOWN -> downCount++
            MotionEvent.ACTION_UP -> upCount++
        }
        queue.offer(buffer.array())
    }

    private fun sendScroll(
        x: Int,
        y: Int,
        videoWidth: Int,
        videoHeight: Int,
        hScroll: Float,
        vScroll: Float,
    ) {
        val interceptor = onDesktopScroll
        if (interceptor != null && vScroll != 0f && interceptor.invoke(x.toFloat(), y.toFloat(), vScroll)) {
            return
        }
        val buffer = ByteBuffer.allocate(21)
        buffer.put(TYPE_INJECT_SCROLL_EVENT.toByte())
        buffer.putInt(x)
        buffer.putInt(y)
        buffer.putShort(videoWidth.toShort())
        buffer.putShort(videoHeight.toShort())
        buffer.putShort(scrollToI16FixedPoint(hScroll))
        buffer.putShort(scrollToI16FixedPoint(vScroll))
        buffer.putInt(0)
        sentCount++
        queue.offer(buffer.array())
    }

    private fun mapVideoX(
        viewX: Float, viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int,
    ): Float {
        val scale = minOf(
            viewWidth.toFloat() / videoWidth,
            viewHeight.toFloat() / videoHeight,
        )
        val left = (viewWidth - videoWidth * scale) / 2f
        return ((viewX - left) / scale).coerceIn(0f, (videoWidth - 1).toFloat())
    }

    private fun mapVideoY(
        viewY: Float, viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int,
    ): Float {
        val scale = minOf(
            viewWidth.toFloat() / videoWidth,
            viewHeight.toFloat() / videoHeight,
        )
        val top = (viewHeight - videoHeight * scale) / 2f
        return ((viewY - top) / scale).coerceIn(0f, (videoHeight - 1).toFloat())
    }

    // -- Physical mouse & coalesced pointer flushing ---------------------------------

    @Volatile
    private var mousePressedButton = 0

    val pressedButton: Int
        get() = mousePressedButton

    @Volatile
    private var pendingPointerMove = false
    @Volatile
    private var pendingPhysicalMouse = false
    private var lastFlushedX = -1
    private var lastFlushedY = -1

    /** Touchpad-only speed selector (0.5 .. 2.0). */
    @Volatile
    var pointerSensitivity = 0.5f

    /** VSYNC-aligned pointer flush (called on demand when pendingPointerMove is set). */
    fun flushPointer(videoWidth: Int, videoHeight: Int) {
        if (!pendingPointerMove) return
        pendingPointerMove = false
        val isPhys = pendingPhysicalMouse
        val pid = if (isPhys) POINTER_ID_PHYSICAL_MOUSE else POINTER_ID_MOUSE
        val cx: Float
        val cy: Float
        synchronized(cursorLock) {
            cx = cursorX
            cy = cursorY
        }
        if (cx < 0f || videoWidth == 0 || videoHeight == 0) return
        val x = cx.roundToInt()
        val y = cy.roundToInt()
        val heldBtn: Int
        val shouldHover: Boolean
        synchronized(rawInputLock) {
            heldBtn = if (isPhys && rawAppButtons != 0) rawAppButtons else mousePressedButton
            shouldHover = heldBtn == 0 && (x != lastFlushedX || y != lastFlushedY)
            if (shouldHover) {
                lastFlushedX = x
                lastFlushedY = y
            }
        }
        if (heldBtn != 0) {
            sendMouse(
                MotionEvent.ACTION_MOVE, x, y, videoWidth, videoHeight, 1f,
                0, heldBtn, pointerId = pid
            )
            return
        }
        if (!shouldHover) return
        sendMouse(
            MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
            pointerId = pid
        )
    }

    private var lastMouseEvX = 0f
    private var lastMouseEvY = 0f
    private var lastMouseEvT = 0L
    private var lastMoveSpeed = 0f
    private var lastMoveAt = 0L
    private var rebasePending = false

    fun resetMouseReference() {
        rebasePending = true
        lastMoveSpeed = 0f
        lastMoveAt = 0L
    }

    fun mouseEnterReset(event: MotionEvent) {
        lastMouseEvX = event.x
        lastMouseEvY = event.y
        lastMouseEvT = event.eventTime
    }

    private fun mouseAccumulate(
        event: MotionEvent, viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int,
    ) {
        ensureCursor(videoWidth, videoHeight)
        if (rebasePending) {
            rebasePending = false
            lastMouseEvX = event.x
            lastMouseEvY = event.y
            lastMouseEvT = event.eventTime
            return
        }
        val dx = event.x - lastMouseEvX
        val dy = event.y - lastMouseEvY
        val dist = hypot(dx, dy)
        val dt = (event.eventTime - lastMouseEvT).coerceIn(1L, 100L)
        val speed = dist / dt
        if (dist > 0.05f) {
            lastMoveSpeed =
                if (lastMoveSpeed <= 0f) speed else lastMoveSpeed * 0.6f + speed * 0.4f
            lastMoveAt = event.eventTime
        }
        val atEdgeX = event.x <= EDGE_PX || event.x >= viewWidth - EDGE_PX
        val atEdgeY = event.y <= EDGE_PX || event.y >= viewHeight - EDGE_PX
        var mdx = dx
        var mdy = dy
        var speedEff = speed
        if (dist <= PIN_EPS && (atEdgeX || atEdgeY)) {
            val age = event.eventTime - lastMoveAt
            val base = if (age > 500L) lastMoveSpeed * 0.4f else lastMoveSpeed
            speedEff = base.coerceIn(0.35f, 3.5f)
            val step = speedEff * dt.coerceAtMost(50L)
            if (atEdgeX) mdx = if (event.x <= EDGE_PX) -step else step
            if (atEdgeY) mdy = if (event.y <= EDGE_PX) -step else step
        }
        val accel = if (viewHeight > viewWidth) {
            (0.55f + speedEff * 0.10f).coerceIn(0.55f, 1.35f)
        } else {
            (0.8f + speedEff * 0.12f).coerceIn(0.8f, 1.5f)
        }
        val scale = maxOf(
            videoWidth.toFloat() / viewWidth,
            videoHeight.toFloat() / viewHeight,
        )
        val gain = scale * accel * mouseSpeed
        synchronized(cursorLock) {
            cursorX = (cursorX + mdx * gain).coerceIn(0f, (videoWidth - 1).toFloat())
            cursorY = (cursorY + mdy * gain).coerceIn(0f, (videoHeight - 1).toFloat())
        }
        lastMouseEvX = event.x
        lastMouseEvY = event.y
        lastMouseEvT = event.eventTime
    }

    fun mouseEvent(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> {
                mouseAccumulate(event, viewWidth, viewHeight, videoWidth, videoHeight)
                pendingPhysicalMouse = true
                pendingPointerMove = true
                signalPointerDirty()
            }
            MotionEvent.ACTION_SCROLL -> {
                val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (h != 0f || v != 0f) {
                    sendScroll(cursorX(), cursorY(), videoWidth, videoHeight, h, v)
                }
            }
        }
    }

    fun mouseMoveOnly(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            mouseAccumulate(event, viewWidth, viewHeight, videoWidth, videoHeight)
            pendingPhysicalMouse = true
            pendingPointerMove = true
            signalPointerDirty()
        }
    }

    fun mouseButtonEvent(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopScrollFling()
                mouseEnterReset(event)
                ensureCursor(videoWidth, videoHeight)
                val state = event.buttonState
                val button = when {
                    (state and MotionEvent.BUTTON_SECONDARY) != 0 -> 2
                    (state and MotionEvent.BUTTON_TERTIARY) != 0 -> 4
                    else -> BUTTON_PRIMARY
                }
                mousePressedButton = button
                val cx = cursorX()
                val cy = cursorY()
                sendMouse(
                    MotionEvent.ACTION_HOVER_MOVE,
                    cx, cy, videoWidth, videoHeight, 0f, 0, 0,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
                sendMouse(
                    MotionEvent.ACTION_DOWN,
                    cx, cy, videoWidth, videoHeight, 1f, button, button,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
            }
            MotionEvent.ACTION_MOVE -> {
                mouseAccumulate(event, viewWidth, viewHeight, videoWidth, videoHeight)
                if (mousePressedButton != 0) {
                    pendingPhysicalMouse = true
                    pendingPointerMove = true
                    signalPointerDirty()
                }
            }
            MotionEvent.ACTION_UP -> {
                mouseEnterReset(event)
                sendMouse(
                    MotionEvent.ACTION_UP,
                    cursorX(), cursorY(), videoWidth, videoHeight, 0f,
                    mousePressedButton, 0, pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
                mousePressedButton = 0
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mousePressedButton != 0) {
                    sendMouse(
                        MotionEvent.ACTION_UP,
                        cursorX(), cursorY(), videoWidth, videoHeight, 0f,
                        mousePressedButton, 0, pointerId = POINTER_ID_PHYSICAL_MOUSE
                    )
                    mousePressedButton = 0
                }
            }
        }
    }

    @Volatile
    var mouseSpeed = 1.0f

    fun buttonRelative(
        button: Int, pressed: Boolean, buttons: Int, videoWidth: Int, videoHeight: Int,
    ) {
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) return
        val x = cursorX()
        val y = cursorY()
        if (pressed) {
            stopScrollFling()
            sendMouse(
                MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
                pointerId = POINTER_ID_PHYSICAL_MOUSE
            )
            sendMouse(
                MotionEvent.ACTION_DOWN, x, y, videoWidth, videoHeight, 1f, button,
                if (buttons == 0) button else buttons,
                pointerId = POINTER_ID_PHYSICAL_MOUSE
            )
            mousePressedButton = button
        } else {
            sendMouse(
                MotionEvent.ACTION_UP, x, y, videoWidth, videoHeight, 0f, button,
                buttons and button.inv(),
                pointerId = POINTER_ID_PHYSICAL_MOUSE
            )
            mousePressedButton = 0
        }
    }

    fun scrollRelative(h: Float, v: Float, videoWidth: Int, videoHeight: Int) {
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) return
        sendScroll(cursorX(), cursorY(), videoWidth, videoHeight, h, v)
    }

    // -- Raw evdev mouse (EVIOCGRAB helper) with velocity S-curve & off-UI fast path --

    interface RawMouseDesktop {
        fun press(x: Float, y: Float): Boolean
        fun drag(x: Float, y: Float)
        fun release(x: Float, y: Float, cancelled: Boolean)
    }

    @Volatile
    var rawMouseDesktop: RawMouseDesktop? = null

    private val rawInputLock = Any()

    @Volatile
    private var rawButtons = 0
    @Volatile
    private var rawAppButtons = 0
    @Volatile
    private var rawDesktopGesture = false

    /**
     * True when a raw mouse report has no button state transitions, no desktop-chrome
     * drag, and no active UI scroll interceptor — meaning it can execute directly on
     * the IO reader thread with zero UI-thread hop latency.
     */
    fun canProcessRawMouseOffUi(buttons: Int, wheel: Int, hwheel: Int): Boolean {
        if ((wheel != 0 || hwheel != 0) && (desktopInterceptsScroll || onDesktopScroll != null)) {
            return false
        }
        synchronized(rawInputLock) {
            if (rawDesktopGesture) return false
            if (buttons != rawButtons) return false
            return true
        }
    }

    private fun advanceRawCursor(dx: Int, dy: Int, videoWidth: Int, videoHeight: Int): Pair<Int, Int> {
        val scale = maxOf(videoWidth / 1920f, videoHeight / 1080f).coerceAtLeast(1f)
        val gain = mouseSpeed * scale
        synchronized(cursorLock) {
            if (cursorX < 0f) {
                cursorX = videoWidth / 2f
                cursorY = videoHeight / 2f
            }
            cursorX = (cursorX + dx * gain).coerceIn(0f, (videoWidth - 1).toFloat())
            cursorY = (cursorY + dy * gain).coerceIn(0f, (videoHeight - 1).toFloat())
            return cursorX.toInt() to cursorY.toInt()
        }
    }

    /**
     * Off-UI fast path for pure movement / app-drag movement / wheel packets when no
     * button transitions or desktop-chrome drags are active. Pointer injection is
     * coalesced per VSYNC frame in [flushPointer] so high-polling-rate mice never
     * flood the control socket or InputDispatcher.
     */
    fun rawMouseFastReport(
        dx: Int, dy: Int, wheel: Int, hwheel: Int,
        videoWidth: Int, videoHeight: Int,
    ) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        ensureCursor(videoWidth, videoHeight)
        var x = cursorX()
        var y = cursorY()
        if (dx != 0 || dy != 0) {
            val pos = advanceRawCursor(dx, dy, videoWidth, videoHeight)
            x = pos.first
            y = pos.second
            pendingPhysicalMouse = true
            pendingPointerMove = true
            signalPointerDirty()
        }
        if (wheel != 0 || hwheel != 0) {
            sendScroll(x, y, videoWidth, videoHeight, hwheel.toFloat(), wheel.toFloat())
        }
    }

    /** Full UI-thread raw evdev mouse handler (arbitrates button transitions & desktop chrome). */
    fun rawMouseReport(
        dx: Int, dy: Int, wheel: Int, hwheel: Int, buttons: Int,
        videoWidth: Int, videoHeight: Int,
    ) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        ensureCursor(videoWidth, videoHeight)
        var x: Int
        var y: Int
        if (dx != 0 || dy != 0) {
            val pos = advanceRawCursor(dx, dy, videoWidth, videoHeight)
            x = pos.first
            y = pos.second
            signalPointerDirty()
        } else {
            x = cursorX().toInt()
            y = cursorY().toInt()
        }
        val old: Int
        synchronized(rawInputLock) {
            old = rawButtons
        }
        val pressed = buttons and old.inv()
        val released = old and buttons.inv()

        val cxFloat: Float
        val cyFloat: Float
        synchronized(cursorLock) {
            cxFloat = cursorX
            cyFloat = cursorY
        }

        if ((released and 1) != 0) {
            val wasDesktopGesture = synchronized(rawInputLock) {
                if (rawDesktopGesture) {
                    rawDesktopGesture = false
                    true
                } else {
                    rawAppButtons = rawAppButtons and 1.inv()
                    false
                }
            }
            if (wasDesktopGesture) {
                rawMouseDesktop?.release(cxFloat, cyFloat, cancelled = false)
            } else {
                buttonRelative(BUTTON_PRIMARY, false, rawAppButtons, videoWidth, videoHeight)
            }
        }
        if ((pressed and 1) != 0) {
            stopScrollFling()
            if (rawMouseDesktop?.press(cxFloat, cyFloat) == true) {
                synchronized(rawInputLock) { rawDesktopGesture = true }
            } else {
                val appBtns = synchronized(rawInputLock) {
                    rawAppButtons = rawAppButtons or 1
                    rawAppButtons
                }
                buttonRelative(BUTTON_PRIMARY, true, appBtns, videoWidth, videoHeight)
            }
        }
        for (bit in intArrayOf(2, 4, 8, 16)) {
            if ((released and bit) != 0) {
                val appBtns = synchronized(rawInputLock) {
                    rawAppButtons = rawAppButtons and bit.inv()
                    rawAppButtons
                }
                buttonRelative(buttonCode(bit), false, appBtns, videoWidth, videoHeight)
            }
        }
        for (bit in intArrayOf(2, 4, 8, 16)) {
            if ((pressed and bit) != 0) {
                stopScrollFling()
                val appBtns = synchronized(rawInputLock) {
                    rawAppButtons = rawAppButtons or bit
                    rawAppButtons
                }
                buttonRelative(buttonCode(bit), true, appBtns, videoWidth, videoHeight)
            }
        }
        synchronized(rawInputLock) {
            rawButtons = buttons
        }
        if (pressed == 0 && released == 0 && (dx != 0 || dy != 0)) {
            // 与 GitHub v0.0.71 一致：移动/拖拽立即注入，不等 VSYNC 合并，保证手感跟手。
            val isDesk = synchronized(rawInputLock) { rawDesktopGesture }
            if (isDesk) {
                rawMouseDesktop?.drag(cxFloat, cyFloat)
            } else {
                val appBtns = synchronized(rawInputLock) { rawAppButtons }
                if (appBtns != 0) {
                    sendMouse(
                        MotionEvent.ACTION_MOVE, x, y, videoWidth, videoHeight, 1f, 0, appBtns,
                        pointerId = POINTER_ID_PHYSICAL_MOUSE
                    )
                } else {
                    sendMouse(
                        MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
                        pointerId = POINTER_ID_PHYSICAL_MOUSE
                    )
                }
            }
        }
        if (wheel != 0 || hwheel != 0) {
            sendScroll(x, y, videoWidth, videoHeight, hwheel.toFloat(), wheel.toFloat())
        }
    }

    fun cancelRawMouse(videoWidth: Int, videoHeight: Int) {
        rawButtons = 0
        if (rawDesktopGesture) {
            rawDesktopGesture = false
            rawMouseDesktop?.release(cursorX, cursorY, cancelled = true)
        }
        val held = rawAppButtons
        rawAppButtons = 0
        if (held == 0 || videoWidth <= 0 || videoHeight <= 0 || cursorX < 0f) return
        var mask = held
        for (bit in intArrayOf(1, 2, 4, 8, 16)) {
            if ((held and bit) != 0) {
                mask = mask and bit.inv()
                buttonRelative(buttonCode(bit), false, mask, videoWidth, videoHeight)
            }
        }
    }

    private fun buttonCode(bit: Int): Int = when (bit) {
        1 -> BUTTON_PRIMARY
        2 -> 2
        4 -> 4
        8 -> 8
        16 -> 16
        else -> BUTTON_PRIMARY
    }

    /**
     * Restores input focus to the virtual display via IActivityTaskManager Binder
     * inside tf.Helper (falling back inside Helper only if Binder focus is unavailable),
     * avoiding spurious KEYCODE_UNKNOWN injections into games/editors.
     */
    fun restoreInputFocus() {
        sendTaskFocus(-1)
    }

    // -- Touchpad engine + two-finger kinetic scroll fling ----------------------------

    @Volatile
    private var cursorX = -1f
    @Volatile
    private var cursorY = -1f

    private var lastPadX = 0f
    private var lastPadY = 0f
    private var padDownX = 0f
    private var padDownY = 0f
    private var twoFinger = false
    private var padMoved = false
    private var padTracking = false

    private var padAvgSpeed = 0f
    private var lastPadT = 0L
    private var padNetX = 0f
    private var padNetY = 0f
    private var padPath = 0f
    private var padTailLatch = false
    private var padTailFrames = 0
    private var padPrevD = 0f
    private var padLastEmitDx = 0f
    private var padLastEmitDy = 0f
    private var padLastEmitD = 0f

    // Kinetic two-finger scroll state
    private var lastScrollSampleT = 0L
    private var flingVelX = 0f // ticks per ms
    private var flingVelY = 0f // ticks per ms
    @Volatile
    private var scrollFlingActive = false
    private var lastFlingTickMs = 0L

    private val padTrace = ArrayDeque<String>()
    private var padTraceUntil = 0L
    private val padTraceOn = false
    private var padTraceBase = ""
    private var padTraceInWindow = false

    private fun traceFrame(action: String) {
        val line = "$action $padTraceBase"
        padTrace.addLast(line)
        if (padTrace.size > 14) padTrace.removeFirst()
        if (padTraceOn && padTraceInWindow) android.util.Log.d("PadTrace", line)
    }

    private var padDone = false
    private var appDragging = false

    fun isAppDragging(): Boolean = appDragging

    fun cursorX(): Int = synchronized(cursorLock) { cursorX.toInt() }
    fun cursorY(): Int = synchronized(cursorLock) { cursorY.toInt() }
    fun cursorPair(): Pair<Float, Float>? = synchronized(cursorLock) {
        if (cursorX < 0f) null else (cursorX to cursorY)
    }

    fun stopScrollFling() {
        scrollFlingActive = false
        flingVelX = 0f
        flingVelY = 0f
    }

    /**
     * Advances active two-finger kinetic scroll inertia by one VSYNC frame.
     * Returns true while the fling is still moving.
     */
    fun tickFling(nowMs: Long, videoWidth: Int, videoHeight: Int): Boolean {
        if (!scrollFlingActive) return false
        if (videoWidth <= 0 || videoHeight <= 0 || cursorX < 0f) {
            stopScrollFling()
            return false
        }
        val dt = if (lastFlingTickMs <= 0L) 8f else (nowMs - lastFlingTickMs).coerceIn(1L, 34L).toFloat()
        lastFlingTickMs = nowMs

        val decay = FLING_DECAY_PER_8MS.pow(dt / 8.333f)
        flingVelX *= decay
        flingVelY *= decay

        val speed = hypot(flingVelX, flingVelY)
        if (speed < FLING_STOP_SPEED) {
            stopScrollFling()
            return false
        }

        val stepH = flingVelX * dt
        val stepV = flingVelY * dt
        if (abs(stepH) > 0.0005f || abs(stepV) > 0.0005f) {
            sendScroll(cursorX(), cursorY(), videoWidth, videoHeight, stepH, stepV)
        }
        return true
    }

    fun beginAppDrag(videoWidth: Int, videoHeight: Int): Boolean {
        if (appDragging) return true
        if (videoWidth == 0 || videoHeight == 0) return false
        if (cursorX < 0f) return false
        stopScrollFling()
        val cx = cursorX()
        val cy = cursorY()
        sendMouse(
            MotionEvent.ACTION_HOVER_MOVE,
            cx, cy, videoWidth, videoHeight, 0f, 0, 0
        )
        sendMouse(
            MotionEvent.ACTION_DOWN,
            cx, cy, videoWidth, videoHeight, 1f,
            BUTTON_PRIMARY, BUTTON_PRIMARY
        )
        mousePressedButton = BUTTON_PRIMARY
        appDragging = true
        Log.i(TAG, "app drag began at $cx,$cy")
        return true
    }

    fun endAppDrag(videoWidth: Int, videoHeight: Int) {
        if (!appDragging) return
        appDragging = false
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) {
            mousePressedButton = 0
            return
        }
        val cx = cursorX()
        val cy = cursorY()
        sendMouse(
            MotionEvent.ACTION_UP,
            cx, cy, videoWidth, videoHeight, 0f,
            BUTTON_PRIMARY, 0
        )
        mousePressedButton = 0
        Log.i(TAG, "app drag ended at $cx,$cy")
    }

    fun ensureCursor(videoWidth: Int, videoHeight: Int) {
        synchronized(cursorLock) {
            if (cursorX < 0f && videoWidth > 0 && videoHeight > 0) {
                cursorX = videoWidth / 2f
                cursorY = videoHeight / 2f
            }
        }
    }

    private fun sendRightClick(videoWidth: Int, videoHeight: Int) {
        val cx = cursorX()
        val cy = cursorY()
        sendMouse(
            MotionEvent.ACTION_DOWN,
            cx, cy, videoWidth, videoHeight, 1f, 2, 2
        )
        sendMouse(
            MotionEvent.ACTION_UP,
            cx, cy, videoWidth, videoHeight, 0f, 2, 0
        )
    }

    fun forwardTouchpadEvent(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        suppressClick: Boolean = false,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        ensureCursor(videoWidth, videoHeight)

        val resScale = maxOf(videoWidth / 1920f, videoHeight / 1080f).coerceAtLeast(1f)
        val sens = pointerSensitivity * 2.5f * resScale

        fun centroidX(): Float {
            var sum = 0f
            for (i in 0 until event.pointerCount) sum += event.getX(i)
            return sum / event.pointerCount
        }

        fun centroidY(): Float {
            var sum = 0f
            for (i in 0 until event.pointerCount) sum += event.getY(i)
            return sum / event.pointerCount
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Touching the pad immediately stops any active scroll fling, like a real laptop pad.
                stopScrollFling()
                lastPadX = event.x
                lastPadY = event.y
                padDownX = event.x
                padDownY = event.y
                twoFinger = false
                padMoved = false
                padTracking = false
                padDone = false
                padAvgSpeed = 0f
                lastPadT = event.eventTime
                padNetX = 0f
                padNetY = 0f
                padPath = 0f
                padTailLatch = false
                padPrevD = 0f
                padLastEmitD = 0f
                padLastEmitDx = 0f
                padLastEmitDy = 0f
                padTrace.clear()
                padTraceUntil = event.eventTime + 350L
                if (padTraceOn) {
                    android.util.Log.d(
                        "PadTrace",
                        "down x=${event.x.toInt()} y=${event.y.toInt()} " +
                            "p=${event.getPressure(0)} sz=${event.getSize(0)}"
                    )
                }
                pendingPhysicalMouse = false
                pendingPointerMove = true
                signalPointerDirty()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                endAppDrag(videoWidth, videoHeight)
                stopScrollFling()
                twoFinger = true
                lastPadX = centroidX()
                lastPadY = centroidY()
                padDownX = lastPadX
                padDownY = lastPadY
                lastScrollSampleT = event.eventTime
                flingVelX = 0f
                flingVelY = 0f
                padMoved = false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (twoFinger) {
                    if (!padMoved && !suppressClick) {
                        sendRightClick(videoWidth, videoHeight)
                    } else if (padMoved) {
                        val age = event.eventTime - lastScrollSampleT
                        val speed = hypot(flingVelX, flingVelY)
                        if (age <= 65L && speed >= FLING_START_SPEED) {
                            scrollFlingActive = true
                            lastFlingTickMs = SystemClock.uptimeMillis()
                            signalPointerDirty()
                        } else {
                            stopScrollFling()
                        }
                    }
                    padDone = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (padDone) return
                run {
                    val rd = hypot(event.x - lastPadX, event.y - lastPadY)
                    val rdt = (event.eventTime - lastPadT).coerceAtLeast(1L)
                    padTraceBase = "d=${rd.toInt()} dt=$rdt trk=$padTracking " +
                        "net=${hypot(padNetX, padNetY).toInt()} " +
                        "path=${padPath.toInt()} tail=$padTailLatch"
                    padTraceInWindow = event.eventTime < padTraceUntil
                }
                if (!twoFinger) {
                    if (!padTracking) {
                        val ax = event.x - padDownX
                        val ay = event.y - padDownY
                        if (ax * ax + ay * ay > 8f * 8f) {
                            padTracking = true
                            lastPadX = event.x
                            lastPadY = event.y
                            lastPadT = event.eventTime
                            padNetX = 0f
                            padNetY = 0f
                            padPath = 0f
                        }
                    } else {
                        val dx = event.x - lastPadX
                        val dy = event.y - lastPadY
                        val d = hypot(dx, dy)
                        val dt = (event.eventTime - lastPadT).coerceAtLeast(1L)
                        val speed = d / dt

                        val subFrameJump = dt <= 4L && d > 10f
                        val spike = speed > MAX_PAD_SPEED || d > MAX_PAD_STEP
                        val outlier = padAvgSpeed >= 1.5f &&
                            speed > padAvgSpeed * 5f + 3f && d > 24f
                        if (subFrameJump || spike || outlier) {
                            lastPadX = event.x
                            lastPadY = event.y
                            lastPadT = event.eventTime
                            padNetX = 0f
                            padNetY = 0f
                            padPath = 0f
                            traceFrame("DROP sub=$subFrameJump spike=$spike")
                            return
                        }
                        padAvgSpeed = padAvgSpeed * 0.75f + speed * 0.25f

                        padNetX = padNetX * 0.7f + dx
                        padNetY = padNetY * 0.7f + dy
                        padPath = padPath * 0.7f + d
                        val directional = if (padPath > 0.5f) {
                            hypot(padNetX, padNetY) / padPath
                        } else 1f
                        val jitter = directional < PAD_DIRECTIONALITY && d < 12f

                        if (!padTailLatch && d < PAD_TAIL_STEP &&
                            (padAvgSpeed > PAD_TAIL_SPEED || d < padPrevD * PAD_TAIL_SHRINK)
                        ) {
                            padTailLatch = true
                            padTailFrames = 0
                        } else if (padTailLatch &&
                            (++padTailFrames > PAD_TAIL_FRAMES || d > PAD_TAIL_RELEASE)
                        ) {
                            padTailLatch = false
                        }

                        if (jitter || padTailLatch) {
                            lastPadX = event.x
                            lastPadY = event.y
                            lastPadT = event.eventTime
                            padPrevD = d
                            traceFrame(
                                "hold jit=$jitter dir=${"%.2f".format(directional)} tail=$padTailLatch"
                            )
                            return
                        }
                        traceFrame("emit")
                        padPrevD = d
                        padLastEmitD = d
                        padLastEmitDx = dx * sens
                        padLastEmitDy = dy * sens
                        synchronized(cursorLock) {
                            cursorX = (cursorX + dx * sens).coerceIn(0f, (videoWidth - 1).toFloat())
                            cursorY = (cursorY + dy * sens).coerceIn(0f, (videoHeight - 1).toFloat())
                        }
                        // Coalesce both drag moves and hover moves to the VSYNC frame tick.
                        pendingPhysicalMouse = false
                        pendingPointerMove = true
                        signalPointerDirty()
                        lastPadX = event.x
                        lastPadY = event.y
                        lastPadT = event.eventTime
                    }
                } else {
                    val cx = centroidX()
                    val cy = centroidY()
                    val dx = cx - lastPadX
                    val dy = cy - lastPadY
                    val dt = (event.eventTime - lastScrollSampleT).coerceIn(1L, 80L).toFloat()
                    if (dx != 0f || dy != 0f) {
                        val hTicks = dx / SCROLL_PX_PER_TICK
                        val vTicks = dy / SCROLL_PX_PER_TICK
                        val instVx = hTicks / dt
                        val instVy = vTicks / dt
                        flingVelX = flingVelX * 0.45f + instVx * 0.55f
                        flingVelY = flingVelY * 0.45f + instVy * 0.55f
                        lastScrollSampleT = event.eventTime
                        sendScroll(
                            cursorX(), cursorY(), videoWidth, videoHeight,
                            hTicks,
                            vTicks,
                        )
                        lastPadX = cx
                        lastPadY = cy
                    }
                }
                val totalX = if (twoFinger) centroidX() else event.x
                val totalY = if (twoFinger) centroidY() else event.y
                val totalDx = totalX - padDownX
                val totalDy = totalY - padDownY
                if (totalDx * totalDx + totalDy * totalDy > 24f * 24f) {
                    padMoved = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (padTraceOn) {
                    android.util.Log.d("PadTrace", "up tail: " + padTrace.joinToString(" | "))
                }
                padTrace.clear()
                if (!appDragging && padLastEmitD > 0f && padLastEmitD < PAD_TAIL_STEP) {
                    synchronized(cursorLock) {
                        cursorX = (cursorX - padLastEmitDx).coerceIn(0f, (videoWidth - 1).toFloat())
                        cursorY = (cursorY - padLastEmitDy).coerceIn(0f, (videoHeight - 1).toFloat())
                    }
                    signalPointerDirty()
                }
                padLastEmitD = 0f
                if (appDragging) {
                    // Flush any final drag position before releasing the button.
                    flushPointer(videoWidth, videoHeight)
                    endAppDrag(videoWidth, videoHeight)
                } else if (!padDone && !suppressClick) {
                    if (twoFinger) {
                        if (!padMoved) sendRightClick(videoWidth, videoHeight)
                    } else if (!padTracking) {
                        val cx = cursorX()
                        val cy = cursorY()
                        sendMouse(
                            MotionEvent.ACTION_DOWN,
                            cx, cy, videoWidth, videoHeight, 1f,
                            BUTTON_PRIMARY, BUTTON_PRIMARY
                        )
                        sendMouse(
                            MotionEvent.ACTION_UP,
                            cx, cy, videoWidth, videoHeight, 0f,
                            BUTTON_PRIMARY, 0
                        )
                    }
                }
                twoFinger = false
                padMoved = false
                padTracking = false
                padDone = false
            }
            MotionEvent.ACTION_CANCEL -> {
                endAppDrag(videoWidth, videoHeight)
                twoFinger = false
                padMoved = false
                padTracking = false
                padDone = false
            }
        }
    }

    private enum class Gesture { NONE, MOUSE, SCROLL, DONE }

    private var gesture = Gesture.NONE
    private var lastX = 0
    private var lastY = 0

    fun forwardMotionEvent(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return

        fun videoX(pointerIndex: Int) = mapVideoX(
            event.getX(pointerIndex), viewWidth, viewHeight, videoWidth, videoHeight
        ).toInt()

        fun videoY(pointerIndex: Int) = mapVideoY(
            event.getY(pointerIndex), viewWidth, viewHeight, videoWidth, videoHeight
        ).toInt()

        fun centroidX(): Int {
            var sum = 0
            for (i in 0 until event.pointerCount) sum += videoX(i)
            return sum / event.pointerCount
        }

        fun centroidY(): Int {
            var sum = 0
            for (i in 0 until event.pointerCount) sum += videoY(i)
            return sum / event.pointerCount
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopScrollFling()
                gesture = Gesture.MOUSE
                lastX = videoX(0)
                lastY = videoY(0)
                sendMouse(MotionEvent.ACTION_HOVER_MOVE, lastX, lastY, videoWidth, videoHeight, 0f, 0, 0)
                sendMouse(MotionEvent.ACTION_DOWN, lastX, lastY, videoWidth, videoHeight, 1f, BUTTON_PRIMARY, BUTTON_PRIMARY)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.MOUSE) {
                    sendMouse(MotionEvent.ACTION_UP, lastX, lastY, videoWidth, videoHeight, 0f, BUTTON_PRIMARY, 0)
                    gesture = Gesture.SCROLL
                    lastX = centroidX()
                    lastY = centroidY()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when (gesture) {
                    Gesture.MOUSE -> {
                        lastX = videoX(0)
                        lastY = videoY(0)
                        sendMouse(MotionEvent.ACTION_MOVE, lastX, lastY, videoWidth, videoHeight, 1f, 0, BUTTON_PRIMARY)
                    }
                    Gesture.SCROLL -> {
                        val cx = centroidX()
                        val cy = centroidY()
                        val dx = cx - lastX
                        val dy = cy - lastY
                        if (dx != 0 || dy != 0) {
                            sendScroll(
                                cx, cy, videoWidth, videoHeight,
                                dx / SCROLL_PX_PER_TICK,
                                dy / SCROLL_PX_PER_TICK,
                            )
                            lastX = cx
                            lastY = cy
                        }
                    }
                    else -> {}
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (gesture == Gesture.SCROLL && event.pointerCount <= 2) {
                    gesture = Gesture.DONE
                }
            }
            MotionEvent.ACTION_UP -> {
                if (gesture == Gesture.MOUSE) {
                    sendMouse(MotionEvent.ACTION_UP, videoX(0), videoY(0), videoWidth, videoHeight, 0f, BUTTON_PRIMARY, 0)
                }
                gesture = Gesture.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                if (gesture == Gesture.MOUSE) {
                    sendMouse(MotionEvent.ACTION_UP, lastX, lastY, videoWidth, videoHeight, 0f, BUTTON_PRIMARY, 0)
                }
                gesture = Gesture.NONE
            }
        }
    }

    private fun pressureToU16FixedPoint(pressure: Float): Short {
        val clamped = pressure.coerceIn(0f, 1f)
        return if (clamped == 1f) 0xffff.toShort() else (clamped * 0x10000).toInt().toShort()
    }

    private fun scrollToI16FixedPoint(value: Float): Short {
        val clamped = (value / 16f).coerceIn(-1f, 1f)
        return if (clamped == 1f) 0x7fff.toShort() else (clamped * 0x8000).toInt().coerceIn(-0x8000, 0x7fff).toShort()
    }
}
