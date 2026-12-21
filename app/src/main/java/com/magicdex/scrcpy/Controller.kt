package com.magicdex.scrcpy

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

/**
 * Sends scrcpy control messages (v4.1 wire format) and drains device messages.
 *
 * Touch input is translated to MOUSE events (scrcpy's "sdk mouse" model:
 * pointerId -1, hover moves, button state), not finger touches. This matters:
 * One UI 9's desktop-mode shell crashes (SystemUI NPE in
 * DesktopModeVisualIndicator) when a window caption is dragged by a
 * touchscreen pointer, while the mouse drag path works — it's the same reason
 * window dragging works from desktop scrcpy.
 *
 * Gestures: one finger = mouse click/drag; two fingers = scroll wheel.
 *
 * Writes happen on a dedicated thread so touch handling never blocks the UI
 * thread on a socket.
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

        private const val POINTER_ID_MOUSE = -1L

        /**
         * MagicDex: a physical mouse from the phone. The patched server keeps every
         * event from this pointer a real SOURCE_MOUSE event, so a primary-button
         * drag reaches the remote desktop as a mouse selection instead of the
         * finger-touch drag that POINTER_ID_MOUSE produces.
         */
        private const val POINTER_ID_PHYSICAL_MOUSE = -2L
        private const val BUTTON_PRIMARY = 1 // MotionEvent.BUTTON_PRIMARY

        /** Finger travel (in video px) equal to one scroll-wheel notch. */
        private const val SCROLL_PX_PER_TICK = 64f

        /** Border band (view px) inside which a pinned absolute pointer gets nudged. */
        private const val EDGE_PX = 6f

        /** Position change (view px) below which a pointer counts as pinned. */
        private const val PIN_EPS = 0.5f

        /**
         * Hard ceiling on one sample. Only guards against nonsense (a glitch far
         * beyond any hand movement). Batched moves from a real flick land well
         * under it — clamping this low would eat fast swipes.
         */
        private const val MAX_PAD_STEP = 320f

        /**
         * Hard ceiling on finger speed, pad px per ms. A batched flick is ~4-8;
         * the lift-off jump arrives in 1-3 ms and lands in the tens or hundreds,
         * which is what makes the pointer stop dead when the finger leaves.
         */
        private const val MAX_PAD_SPEED = 30f

        /**
         * Net displacement / path length below which a frame counts as contact-patch
         * jitter rather than a movement (see the MOVE handler).
         *
         * Measured on this panel (PadTrace 2026-12-13): a resting or settling finger
         * wanders 2-3 px per frame *back and forth*, so its net displacement stays
         * near zero while its path length grows. A real glide — however slow — is
         * directional and scores near 1. Suppressing by this ratio instead of by a
         * deadband keeps slow movement smooth: nothing is batched into lumps, which
         * is what made the pad feel low-DPI when the deadband was 4 px.
         */
        private const val PAD_DIRECTIONALITY = 0.4f

        /** Frame size (pad px) below which a sharp drop in pace reads as a stop/lift. */
        private const val PAD_TAIL_STEP = 3.5f

        /** Pace (pad px/ms) that must precede that drop for it to be a lift tail. */
        private const val PAD_TAIL_SPEED = 0.35f

        /** A frame this large releases the tail latch (the finger is moving again). */
        private const val PAD_TAIL_RELEASE = 8f

        /** A frame this much smaller than the previous one also reads as a tail. */
        private const val PAD_TAIL_SHRINK = 0.75f

        /** Frames the tail latch survives: long enough for a lift, short enough that a
         *  finger which merely slowed down is not stuck. */
        private const val PAD_TAIL_FRAMES = 6
    }

    private val queue = LinkedBlockingQueue<ByteArray>()

    /** Frames handed to the socket, for the temporary on-screen pointer readout. */
    @Volatile
    var sentCount = 0
        private set

    /** 诊断用：累计发出的按下 / 抬起次数（看点击是否在连发、抬起是否丢）。 */
    @Volatile
    var downCount = 0
        private set

    @Volatile
    var upCount = 0
        private set

    /** 会话健康面板：已发出的按键事件数（按下 / 抬起 / 组合键里的每一发）。 */
    @Volatile
    var keyEvents = 0
        private set

    /** 输入层拦下的重复按键数；与 [keyEvents] 一起算「按键丢包率」。 */
    @Volatile
    var keyDropped = 0
        private set

    /** 控制消息队列当前积压条数（网络卡顿时会涨）。 */
    val queueDepth: Int
        get() = queue.size

    fun recordDroppedKey() {
        keyDropped++
    }

    @Volatile
    private var running = true

    private val senderThread = Thread({
        try {
            while (running) {
                val message = queue.take()
                output.write(message)
                output.flush()
            }
        } catch (e: InterruptedException) {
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
        senderThread.interrupt()
    }

    /** Sends a full key press (down + up) to the mirrored display's focus. */
    fun sendKeyPress(keycode: Int) {
        sendKey(KeyEvent.ACTION_DOWN, keycode)
        sendKey(KeyEvent.ACTION_UP, keycode)
    }

    /** Tells the helper the output Surface in SurfaceBridge changed. */
    fun notifySurfaceChanged() {
        queue.offer(byteArrayOf(TYPE_SURFACE_REFRESH.toByte()))
    }

    /** Forwards a physical keyboard event (including repeat/modifier state). */
    fun sendKeyEvent(action: Int, keycode: Int, repeat: Int, metaState: Int) {
        sendKey(action, keycode, repeat, metaState)
    }

    /**
     * Injects a text string as key events on the device (scrcpy text injection).
     * The server maps characters via KeyCharacterMap, so this covers ASCII-ish
     * input; CJK text should go through the clipboard path instead.
     */
    fun injectText(text: String) {
        if (text.isEmpty()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > 300) return // protocol limit
        val buffer = ByteBuffer.allocate(5 + bytes.size)
        buffer.put(TYPE_INJECT_TEXT.toByte())
        buffer.putInt(bytes.size)
        buffer.put(bytes)
        queue.offer(buffer.array())
    }

    /**
     * Sends a key combination (Ctrl+C, Shift+?, ...) through the same FIFO queue as
     * physical keys: modifiers are held DOWN around the other keys and released
     * afterwards. No shell round-trip, so fast typing keeps its exact order.
     */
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
        val buffer = ByteBuffer.allocate(21)
        buffer.put(TYPE_INJECT_SCROLL_EVENT.toByte())
        buffer.putInt(x)
        buffer.putInt(y)
        buffer.putShort(videoWidth.toShort())
        buffer.putShort(videoHeight.toShort())
        buffer.putShort(scrollToI16FixedPoint(hScroll))
        buffer.putShort(scrollToI16FixedPoint(vScroll))
        buffer.putInt(0) // buttons
        sentCount++
        queue.offer(buffer.array())
    }

    /** Uniform (aspect-preserving) letterbox mapping: view point -> video coords. */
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

    // -- Gesture translation ----------------------------------------------------------

    // -- Full physical-mouse engine --------------------------------------------------
    // Physical mice: native mouse events with a pointer-acceleration curve —
    // slow moves stay precise, fast sweeps cover ground. Lift-and-replace on the
    // phone screen re-bases the delta reference (mouseEnterReset).

    private var mousePressedButton = 0

    /** 诊断用：当前还按着的鼠标键位（非 0 = 按下后 UP 还没发出，可能是卡住了）。 */
    val pressedButton: Int
        get() = mousePressedButton

    private var pendingPointerMove = false
    /** The pending move came from a physical mouse (see POINTER_ID_PHYSICAL_MOUSE). */
    private var pendingPhysicalMouse = false
    private var lastFlushedX = -1
    private var lastFlushedY = -1

    /** Touchpad-only speed selector (0.2 .. 1.0). */
    var pointerSensitivity = 0.5f

    /** Fixed-rate pointer flush (called by the viewer at ~120 Hz). */
    fun flushPointer(videoWidth: Int, videoHeight: Int) {
        if (!pendingPointerMove) return
        pendingPointerMove = false
        val pid = if (pendingPhysicalMouse) POINTER_ID_PHYSICAL_MOUSE else POINTER_ID_MOUSE
        if (cursorX < 0f || videoWidth == 0 || videoHeight == 0) return
        val x = Math.round(cursorX)
        val y = Math.round(cursorY)
        if (mousePressedButton != 0) {
            sendMouse(
                MotionEvent.ACTION_MOVE, x, y, videoWidth, videoHeight, 1f,
                0, mousePressedButton, pointerId = pid
            )
            return
        }
        if (x == lastFlushedX && y == lastFlushedY) return
        lastFlushedX = x
        lastFlushedY = y
        sendMouse(
            MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
            pointerId = pid
        )
    }

    private var lastMouseEvX = 0f
    private var lastMouseEvY = 0f
    private var lastMouseEvT = 0L

    /** Smoothed hand speed (view px/ms) from the last real movement. */
    private var lastMoveSpeed = 0f

    /** Timestamp of that last real movement, for aging the remembered speed. */
    private var lastMoveAt = 0L

    /** Set after a surface/view-size change; the next sample only re-bases. */
    private var rebasePending = false

    /** Drops the delta reference (fold, rotation, surface rebuild). */
    fun resetMouseReference() {
        rebasePending = true
        lastMoveSpeed = 0f
        lastMoveAt = 0L
    }

    /** Re-bases the delta reference (hover enter, press, release). */
    fun mouseEnterReset(event: MotionEvent) {
        lastMouseEvX = event.x
        lastMouseEvY = event.y
        lastMouseEvT = event.eventTime
    }

    private fun mouseAccumulate(
        event: MotionEvent, viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int,
    ) {
        if (cursorX < 0f) {
            cursorX = videoWidth / 2f
            cursorY = videoHeight / 2f
        }
        if (rebasePending) {
            // The view size changed (fold / unfold / rotation): the old reference is
            // meaningless, and using it would fling the cursor across the screen.
            rebasePending = false
            lastMouseEvX = event.x
            lastMouseEvY = event.y
            lastMouseEvT = event.eventTime
            return
        }
        val dx = event.x - lastMouseEvX
        val dy = event.y - lastMouseEvY
        val dist = kotlin.math.hypot(dx, dy)
        // No 8 ms floor: a high-rate mouse delivers samples every 1-2 ms, and flooring
        // dt understated the hand speed (dx/8 instead of dx/1) — which also made the
        // edge walk below run at a fraction of the real speed.
        val dt = (event.eventTime - lastMouseEvT).coerceIn(1L, 100L)
        val speed = dist / dt
        // Remember how fast the hand is actually moving: the edge walk below inherits
        // it, so reaching a border does not change the pointer speed abruptly.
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
        // Walk on only when the hand is pushing straight into the border: the reported
        // position then stops changing entirely (dist ≈ 0). Judging per axis instead
        // made a pointer sliding *along* an edge keep drifting into it, because a
        // stationary x looked identical to "still pushing left".
        if (dist <= PIN_EPS && (atEdgeX || atEdgeY)) {
            // Continue at the speed the hand had just before the border, decayed if the
            // hand has been resting — a stale fast flick must not turn into a runaway.
            val age = event.eventTime - lastMoveAt
            val base = if (age > 500L) lastMoveSpeed * 0.4f else lastMoveSpeed
            speedEff = base.coerceIn(0.35f, 3.5f)
            val step = speedEff * dt.coerceAtMost(50L)
            if (atEdgeX) mdx = if (event.x <= EDGE_PX) -step else step
            if (atEdgeY) mdy = if (event.y <= EDGE_PX) -step else step
        }
        // Uniform gain on both axes: the video is letterboxed (aspect-fit) inside
        // the touchpad view, so one unit of on-screen travel is worth the same
        // number of video pixels in every direction. The speed curve is deliberately
        // gentle: a fast flick used to earn a 2.5x multiplier on top of the ~1.8x
        // letterbox gain, which threw the pointer across the screen. Slow movement
        // now stays at ~1:1 with the phone screen, and fast movement caps at 1.5x.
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
        cursorX = (cursorX + mdx * gain).coerceIn(0f, (videoWidth - 1).toFloat())
        cursorY = (cursorY + mdy * gain).coerceIn(0f, (videoHeight - 1).toFloat())
        lastMouseEvX = event.x
        lastMouseEvY = event.y
        lastMouseEvT = event.eventTime
    }

    /** Forwards any physical mouse event (hover / scroll). */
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
            }
            MotionEvent.ACTION_SCROLL -> {
                val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (h != 0f || v != 0f) {
                    sendScroll(cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, h, v)
                }
            }
        }
    }

    /**
     * Moves the mouse-driven pointer without injecting a button event: used when the
     * desktop shell consumed the press (window drags must not click the app).
     */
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
        }
    }

    /** Forwards a physical mouse button event (down / move / up / cancel). */
    fun mouseButtonEvent(        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The press itself must not move the cursor: snap the reference.
                mouseEnterReset(event)
                if (cursorX < 0f) {
                    cursorX = videoWidth / 2f
                    cursorY = videoHeight / 2f
                }
                val state = event.buttonState
                val button = when {
                    (state and MotionEvent.BUTTON_SECONDARY) != 0 -> 2
                    (state and MotionEvent.BUTTON_TERTIARY) != 0 -> 4
                    else -> BUTTON_PRIMARY
                }
                mousePressedButton = button
                // Hover first so remote apps see the pointer at the click spot.
                sendMouse(
                    MotionEvent.ACTION_HOVER_MOVE,
                    cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f, 0, 0,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
                sendMouse(
                    MotionEvent.ACTION_DOWN,
                    cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 1f, button, button,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
            }
            MotionEvent.ACTION_MOVE -> {
                mouseAccumulate(event, viewWidth, viewHeight, videoWidth, videoHeight)
                if (mousePressedButton != 0) {
                    pendingPhysicalMouse = true
                    pendingPointerMove = true
                }
            }
            MotionEvent.ACTION_UP -> {
                mouseEnterReset(event)
                sendMouse(
                    MotionEvent.ACTION_UP,
                    cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f,
                    mousePressedButton, 0, pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
                mousePressedButton = 0
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mousePressedButton != 0) {
                    sendMouse(
                        MotionEvent.ACTION_UP,
                        cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f,
                        mousePressedButton, 0, pointerId = POINTER_ID_PHYSICAL_MOUSE
                    )
                    mousePressedButton = 0
                }
            }
        }
    }

    /**
     * Pointer gain for physical-mouse motion (1.0 = the default mapping). Applied to
     * the absolute path in [mouseAccumulate]; pointer capture is not used anymore.
     */
    @Volatile
    var mouseSpeed = 1.0f

    /** Extra gain for relative (captured) motion, on top of the letterbox factor. */
    private val CAPTURE_GAIN = 2.4f

    // -- Captured (relative) mouse ---------------------------------------------------
    // With pointer capture the system pointer is hidden and the app receives relative
    // deltas, so the cursor can travel forever and never hits a screen border.

    /** Moves by a relative delta; [buttons] != 0 makes it a drag move. */
    fun moveRelative(
        dx: Float, dy: Float, buttons: Int, videoWidth: Int, videoHeight: Int,
        viewWidth: Int, viewHeight: Int,
    ) {
        if (videoWidth == 0 || videoHeight == 0) return
        if (cursorX < 0f) {
            cursorX = videoWidth / 2f
            cursorY = videoHeight / 2f
        }
        // The absolute path scales screen travel by the letterbox factor so the whole
        // video can be crossed; relative mode needs the same gain, otherwise the
        // pointer crawls at 1 screen px per video px.
        val scale = if (viewWidth > 0 && viewHeight > 0) {
            maxOf(videoWidth.toFloat() / viewWidth, videoHeight.toFloat() / viewHeight)
        } else {
            1f
        }
        val gain = scale * CAPTURE_GAIN * mouseSpeed
        cursorX = (cursorX + dx * gain).coerceIn(0f, (videoWidth - 1).toFloat())
        cursorY = (cursorY + dy * gain).coerceIn(0f, (videoHeight - 1).toFloat())
        val x = Math.round(cursorX)
        val y = Math.round(cursorY)
        if (buttons != 0) {
            sendMouse(
                MotionEvent.ACTION_MOVE, x, y, videoWidth, videoHeight, 1f, 0, buttons,
                pointerId = POINTER_ID_PHYSICAL_MOUSE
            )
            return
        }
        if (x == lastFlushedX && y == lastFlushedY) return
        lastFlushedX = x
        lastFlushedY = y
        sendMouse(
            MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
            pointerId = POINTER_ID_PHYSICAL_MOUSE
        )
    }

    /** Press/release at the current cursor position (relative mode). */
    fun buttonRelative(
        button: Int, pressed: Boolean, buttons: Int, videoWidth: Int, videoHeight: Int,
    ) {
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) return
        val x = cursorX.toInt()
        val y = cursorY.toInt()
        if (pressed) {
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
            // ACTION_BUTTON_RELEASE still reports the button being released; the server
            // only synthesises ACTION_UP when the remaining state is 0.
            sendMouse(
                MotionEvent.ACTION_UP, x, y, videoWidth, videoHeight, 0f, button,
                buttons and button.inv(),
                pointerId = POINTER_ID_PHYSICAL_MOUSE
            )
            mousePressedButton = 0
        }
    }

    /** Wheel scroll at the cursor (relative mode). */
    fun scrollRelative(h: Float, v: Float, videoWidth: Int, videoHeight: Int) {
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) return
        sendScroll(cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, h, v)
    }

    // -- Raw evdev mouse (EVIOCGRAB helper) --------------------------------------------
    // The shell MouseReader grabs the physical mouse's evdev node and streams raw
    // reports over ADB: unbounded relative deltas, buttons and wheel. Android's own
    // pointer capture is not involved, so the focused display stays on the virtual
    // display and the physical keyboard keeps its native path.

    /**
     * 桌面壳对物理鼠标主键的优先仲裁（与触摸板 / 绝对坐标鼠标路径一致）。
     * press 返回 true 表示按下已被桌面壳消费（标题栏按钮、拖窗、窗口边缘缩放、
     * 任务栏、应用抽屉），此时按键不再注入虚拟屏里的 App。
     */
    interface RawMouseDesktop {
        fun press(x: Float, y: Float): Boolean
        fun drag(x: Float, y: Float)
        fun release(x: Float, y: Float, cancelled: Boolean)
    }

    /** 由 ViewerActivity 绑定到桌面壳；非窗口模式或页面销毁后为 null。 */
    @Volatile
    var rawMouseDesktop: RawMouseDesktop? = null

    /** Buttons currently held, as reported by the raw mouse reader (bitmask). */
    private var rawButtons = 0

    /** 已注入给 App 的按键状态（不含被桌面壳消费的主键）。 */
    private var rawAppButtons = 0

    /** 本次主键按下被桌面壳消费：移动/松开都交给桌面壳，不注入 App。 */
    private var rawDesktopGesture = false

    /**
     * One raw evdev report: dx/dy relative counts, wheel/hwheel notches, buttons
     * bitmask (1 left, 2 right, 4 middle, 8 side, 16 extra).
     */
    fun rawMouseReport(
        dx: Int, dy: Int, wheel: Int, hwheel: Int, buttons: Int,
        videoWidth: Int, videoHeight: Int,
    ) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        ensureCursor(videoWidth, videoHeight)
        if (dx != 0 || dy != 0) {
            val scale = maxOf(videoWidth / 1920f, videoHeight / 1080f).coerceAtLeast(1f)
            val gain = mouseSpeed * scale
            cursorX = (cursorX + dx * gain).coerceIn(0f, (videoWidth - 1).toFloat())
            cursorY = (cursorY + dy * gain).coerceIn(0f, (videoHeight - 1).toFloat())
        }
        val old = rawButtons
        val pressed = buttons and old.inv()
        val released = old and buttons.inv()
        rawButtons = buttons
        val x = cursorX.toInt()
        val y = cursorY.toInt()

        // 主键（bit 0）先交给桌面壳：标题栏按钮 / 拖窗 / 窗口边缘缩放 / 任务栏 / 抽屉。
        if ((released and 1) != 0) {
            if (rawDesktopGesture) {
                rawDesktopGesture = false
                rawMouseDesktop?.release(cursorX, cursorY, cancelled = false)
            } else {
                rawAppButtons = rawAppButtons and 1.inv()
                buttonRelative(BUTTON_PRIMARY, false, rawAppButtons, videoWidth, videoHeight)
            }
        }
        if ((pressed and 1) != 0) {
            if (rawMouseDesktop?.press(cursorX, cursorY) == true) {
                rawDesktopGesture = true
            } else {
                rawAppButtons = rawAppButtons or 1
                buttonRelative(BUTTON_PRIMARY, true, rawAppButtons, videoWidth, videoHeight)
            }
        }
        // 右 / 中 / 侧键不参与桌面壳，照旧直通 App。
        for (bit in intArrayOf(2, 4, 8, 16)) {
            if ((released and bit) != 0) {
                rawAppButtons = rawAppButtons and bit.inv()
                buttonRelative(buttonCode(bit), false, rawAppButtons, videoWidth, videoHeight)
            }
        }
        for (bit in intArrayOf(2, 4, 8, 16)) {
            if ((pressed and bit) != 0) {
                rawAppButtons = rawAppButtons or bit
                buttonRelative(buttonCode(bit), true, rawAppButtons, videoWidth, videoHeight)
            }
        }
        if (pressed == 0 && released == 0 && (dx != 0 || dy != 0)) {
            if (rawDesktopGesture) {
                rawMouseDesktop?.drag(cursorX, cursorY)
            } else if (rawAppButtons != 0) {
                sendMouse(
                    MotionEvent.ACTION_MOVE, x, y, videoWidth, videoHeight, 1f, 0, rawAppButtons,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
            } else {
                sendMouse(
                    MotionEvent.ACTION_HOVER_MOVE, x, y, videoWidth, videoHeight, 0f, 0, 0,
                    pointerId = POINTER_ID_PHYSICAL_MOUSE
                )
            }
        }
        if (wheel != 0 || hwheel != 0) {
            sendScroll(x, y, videoWidth, videoHeight, hwheel.toFloat(), wheel.toFloat())
        }
    }

    /**
     * Raw 鼠标流断开 / 会话停止时调用：取消未完成的桌面壳手势，并释放已经注入
     * 给 App 的按键，避免留下按着不放的残留状态。
     */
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
     * Sends a harmless key event into the virtual display so Android makes it the
     * focused display again: the physical keyboard then goes to the virtual display's
     * focused window natively instead of being routed to the phone's touchpad.
     */
    fun restoreInputFocus() {
        sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN, 0, 0)
        sendKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN, 0, 0)
    }

    // -- Touchpad engine --------------------------------------------------------------
    // Laptop-style touchpad: finger movement moves the pointer relatively (not
    // absolute mapping), a tap clicks, a two-finger tap right-clicks and
    // two-finger movement scrolls.

    private var cursorX = -1f
    private var cursorY = -1f
    private var lastPadX = 0f
    private var lastPadY = 0f
    private var padDownX = 0f
    private var padDownY = 0f
    private var twoFinger = false
    private var padMoved = false
    private var padTracking = false

    /** EMA of the finger's speed in pad px per ms; drives the outlier test. */
    private var padAvgSpeed = 0f

    /** Timestamp of the last accepted move sample (speed needs a denominator). */
    private var lastPadT = 0L

    /** Decaying net displacement and path length: their ratio is "directionality". */
    private var padNetX = 0f
    private var padNetY = 0f
    private var padPath = 0f

    /** Set while the finger has decelerated to a stop / is lifting. */
    private var padTailLatch = false
    private var padTailFrames = 0

    /** Previous frame's travel, to recognise a decelerating tail. */
    private var padPrevD = 0f

    /**
     * The last frame that actually drove the pointer (video px), so a lift can undo
     * it: the final frame of a slow, careful placement is contact-patch drift far
     * more often than it is intent, and it is exactly the frame that decides which
     * button the click lands on.
     */
    private var padLastEmitDx = 0f
    private var padLastEmitDy = 0f
    private var padLastEmitD = 0f

    /**
     * Ring buffer of the most recent frames, flushed on lift.
     *
     * The lift tail is invisible after the fact (the frames are gone by the time you
     * notice the jump), so keep the last dozen and print them when the finger goes up.
     * Frames right after touch-down are printed live for the same reason in reverse:
     * that is where the contact patch is still settling.
     */
    private val padTrace = ArrayDeque<String>()
    private var padTraceUntil = 0L

    /**
     * Touchpad diagnostics. Flip to true to log every frame of a gesture
     * (`adb logcat -s PadTrace`): per-frame travel, the directionality ratio, and
     * whether the frame was emitted, held as jitter, or held as a lift tail. It is
     * how the thresholds below were tuned on real hardware.
     */
    private val padTraceOn = false
    private var padTraceBase = ""
    private var padTraceInWindow = false

    /** Records what this frame did (emit / hold / drop) with its raw numbers. */
    private fun traceFrame(action: String) {
        val line = "$action $padTraceBase"
        padTrace.addLast(line)
        if (padTrace.size > 14) padTrace.removeFirst()
        if (padTraceOn && padTraceInWindow) android.util.Log.d("PadTrace", line)
    }

    /** Set when one of two fingers lifts: the rest of the gesture is ignored, so the
     *  centroid jump cannot scroll-jerk or move the cursor at release. */
    private var padDone = false

    /** Touchpad app-drag in progress (button held at the cursor). */
    private var appDragging = false

    fun cursorX(): Int = cursorX.toInt()
    fun cursorY(): Int = cursorY.toInt()

    /**
     * Windows-touchpad drag inside the app: press the primary button at the cursor.
     * Called from the viewer when a content press becomes a deliberate drag
     * (long-press, or the second tap of a double-tap moving). Pointer movement
     * keeps arriving through [forwardTouchpadEvent]; the button is released by
     * [endAppDrag]. This is what makes seek-bar drags and swipe-to-adjust work.
     */
    fun beginAppDrag(videoWidth: Int, videoHeight: Int): Boolean {
        if (appDragging) return true
        if (videoWidth == 0 || videoHeight == 0) return false
        if (cursorX < 0f) return false
        sendMouse(
            MotionEvent.ACTION_HOVER_MOVE,
            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f, 0, 0
        )
        sendMouse(
            MotionEvent.ACTION_DOWN,
            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 1f,
            BUTTON_PRIMARY, BUTTON_PRIMARY
        )
        mousePressedButton = BUTTON_PRIMARY
        appDragging = true
        Log.i(TAG, "app drag began at ${cursorX.toInt()},${cursorY.toInt()}")
        return true
    }

    /** Releases the button injected by [beginAppDrag]. Safe to call when idle. */
    fun endAppDrag(videoWidth: Int, videoHeight: Int) {
        if (!appDragging) return
        appDragging = false
        if (videoWidth == 0 || videoHeight == 0 || cursorX < 0f) {
            mousePressedButton = 0
            return
        }
        sendMouse(
            MotionEvent.ACTION_UP,
            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f,
            BUTTON_PRIMARY, 0
        )
        mousePressedButton = 0
        Log.i(TAG, "app drag ended at ${cursorX.toInt()},${cursorY.toInt()}")
    }

    /** Places the pointer at the middle of the screen if it has never moved. */
    fun ensureCursor(videoWidth: Int, videoHeight: Int) {
        if (cursorX < 0f && videoWidth > 0 && videoHeight > 0) {
            cursorX = videoWidth / 2f
            cursorY = videoHeight / 2f
        }
    }

    /** Right click at the cursor (two-finger tap on the touchpad). */
    private fun sendRightClick(videoWidth: Int, videoHeight: Int) {
        sendMouse(
            MotionEvent.ACTION_DOWN,
            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 1f, 2, 2
        )
        sendMouse(
            MotionEvent.ACTION_UP,
            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f, 2, 0
        )
    }

    /**
     * Handles a touchscreen gesture as a touchpad. The cursor position is
     * readable via [cursorX]/[cursorY] so the viewer can draw it on the
     * external display (virtual displays get no system pointer icon).
     */
    fun forwardTouchpadEvent(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        /**
         * The desktop shell took this press: the pointer still has to move with the
         * finger (that is how a window gets dragged), but the release must not be
         * injected as a click into the app underneath.
         */
        suppressClick: Boolean = false,
    ) {
        if (viewWidth == 0 || viewHeight == 0 || videoWidth == 0 || videoHeight == 0) return
        if (cursorX < 0f) {
            cursorX = videoWidth / 2f
            cursorY = videoHeight / 2f
        }

        // Touchpad sensitivity: slider 0.2..1.0 -> ~1.25x (default) .. 2.5x.
        // 再乘一个分辨率系数：1080p 为 1，1440p 约 1.33，4K 为 2。同一段手指位移
        // 走过的「屏幕比例」在各分辨率下保持一致。以前只按视频像素乘，4K 下手指
        // 划满整个触板指针也只走半屏，长按拖小组件时拖不到右侧（抬手拖拽就结束，
        // 不能分几次划）。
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
                sendMouse(
                    MotionEvent.ACTION_HOVER_MOVE,
                    cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f, 0, 0
                )
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger means scroll: finish any app drag first.
                endAppDrag(videoWidth, videoHeight)
                twoFinger = true
                lastPadX = centroidX()
                lastPadY = centroidY()
                padDownX = lastPadX
                padDownY = lastPadY
                padMoved = false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Dropping to one finger re-centres the centroid; continuing with the
                // remaining finger would jump the scroll (and the cursor). Ignore the
                // rest of this gesture, like a laptop touchpad does.
                if (twoFinger) {
                    if (!padMoved && !suppressClick) {
                        // Two-finger tap: right click at the cursor. Fired on the
                        // first finger lift — by the final ACTION_UP padDone is
                        // already set, so a click emitted there never ran.
                        sendRightClick(videoWidth, videoHeight)
                    }
                    padDone = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (padDone) {
                    // Waiting for the last finger to lift.
                    return
                }
                run {
                    val rd = kotlin.math.hypot(event.x - lastPadX, event.y - lastPadY)
                    val rdt = (event.eventTime - lastPadT).coerceAtLeast(1L)
                    padTraceBase = "d=${rd.toInt()} dt=$rdt trk=$padTracking " +
                        "net=${kotlin.math.hypot(padNetX, padNetY).toInt()} " +
                        "path=${padPath.toInt()} tail=$padTailLatch"
                    padTraceInWindow = event.eventTime < padTraceUntil
                }
                // A finger rolling off the panel loses contact area, and the reported
                // centre jumps for a frame or two. Real touchpads throw that lift tail
                // away — the pointer must not creep as the finger leaves.
                //
                // What does NOT work on this panel (measured 2026-12-13): pressure is
                // a constant 1.0 for the whole gesture, and the reported contact size
                // actually *grows* while the finger is leaving. Only the motion itself
                // carries a usable signal, so the tail is handled by the deadband plus
                // the pace-outlier test below — never by pressure or size thresholds.
                if (!twoFinger) {
                    if (!padTracking) {
                        // Dead zone: a tap or tiny wiggle must not move the cursor.
                        // Kept small (8 px): every pixel swallowed here is also the
                        // lag felt right after a long-press engages, because the
                        // first move of a gesture only opens tracking.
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
                        val d = kotlin.math.hypot(dx, dy)
                        val dt = (event.eventTime - lastPadT).coerceAtLeast(1L)
                        val speed = d / dt

                        // 2) Lift-tail rejection. The panel deliberately batches
                        // moves, so a fast flick arrives as one 100 px step over
                        // 25 ms (~4 px/ms) and must go through; a lift tail is tens
                        // of px inside a couple of ms.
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

                        // 3) Jitter and lift-tail suppression — without batching.
                        //
                        // A deadband that *accumulates* travel and emits it in lumps
                        // freezes the twitch but turns a slow glide into visible steps
                        // ("the pad feels low-DPI"). So nothing is batched here: every
                        // frame that is genuinely part of a movement is emitted at its
                        // own size, and only frames that are *not* movement are dropped.
                        //
                        //  a) Directional consistency. A settling contact patch wanders
                        //     back and forth: net displacement stays small while the
                        //     path length grows. A real glide is directional: net ≈ path.
                        //     The ratio of the two, over a short decaying window, is
                        //     what separates them.
                        padNetX = padNetX * 0.7f + dx
                        padNetY = padNetY * 0.7f + dy
                        padPath = padPath * 0.7f + d
                        val directional = if (padPath > 0.5f) {
                            kotlin.math.hypot(padNetX, padNetY) / padPath
                        } else 1f
                        val jitter = directional < PAD_DIRECTIONALITY && d < 12f

                        //  b) Deceleration tail. Right before a lift (or a stop) the
                        //     frame size collapses from a moving pace to a couple of
                        //     px — still directional, so (a) lets it through, and that
                        //     is the last-frame twitch. Latch on it for a bounded
                        //     stretch: a lift happens within a few frames, whereas a
                        //     finger that merely slowed down must be able to carry on,
                        //     so the latch expires on its own (or on a real movement).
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
                        cursorX = (cursorX + dx * sens).coerceIn(0f, (videoWidth - 1).toFloat())
                        cursorY = (cursorY + dy * sens).coerceIn(0f, (videoHeight - 1).toFloat())
                        if (appDragging) {
                            // The button is held: emit a button MOVE, never a hover.
                            pendingPhysicalMouse = false
                            pendingPointerMove = true
                        } else {
                            sendMouse(
                                MotionEvent.ACTION_HOVER_MOVE,
                                cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f, 0, 0
                            )
                        }
                        lastPadX = event.x
                        lastPadY = event.y
                        lastPadT = event.eventTime
                    }
                } else {
                    val cx = centroidX()
                    val cy = centroidY()
                    val dx = cx - lastPadX
                    val dy = cy - lastPadY
                    if (dx != 0f || dy != 0f) {
                        sendScroll(
                            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight,
                            dx / SCROLL_PX_PER_TICK,
                            dy / SCROLL_PX_PER_TICK,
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
                    // Undo the final sub-threshold frame: when someone is placing the
                    // pointer on a title-bar button, that frame is drift, and it is the
                    // one that decides what the click hits.
                    cursorX = (cursorX - padLastEmitDx).coerceIn(0f, (videoWidth - 1).toFloat())
                    cursorY = (cursorY - padLastEmitDy).coerceIn(0f, (videoHeight - 1).toFloat())
                }
                padLastEmitD = 0f
                if (appDragging) {
                    // The viewer-injected press ends here; no tap click follows.
                    endAppDrag(videoWidth, videoHeight)
                } else if (!padDone && !suppressClick) {
                    if (twoFinger) {
                        // Fallback: a two-finger lift normally reports POINTER_UP
                        // first (that is where the right click fires).
                        if (!padMoved) sendRightClick(videoWidth, videoHeight)
                    } else if (!padTracking) {
                        // A tap only when the cursor never moved: once the finger left
                        // the dead zone the release must not click (that stray click
                        // was the "jump" felt at the end of every swipe).
                        sendMouse(
                            MotionEvent.ACTION_DOWN,
                            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 1f,
                            BUTTON_PRIMARY, BUTTON_PRIMARY
                        )
                        sendMouse(
                            MotionEvent.ACTION_UP,
                            cursorX.toInt(), cursorY.toInt(), videoWidth, videoHeight, 0f,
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

    /**
     * Forwards a [MotionEvent] from a view of size [viewWidth]x[viewHeight] that shows
     * the video letterbox-free (the viewer sizes its SurfaceView to the exact aspect
     * ratio, so a plain scale maps view space to video space).
     */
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
                gesture = Gesture.MOUSE
                lastX = videoX(0)
                lastY = videoY(0)
                Log.d(TAG, "touch down -> mouse down at $lastX,$lastY (video ${videoWidth}x$videoHeight)")
                // Move the pointer to the spot first, like a real mouse would.
                sendMouse(MotionEvent.ACTION_HOVER_MOVE, lastX, lastY, videoWidth, videoHeight, 0f, 0, 0)
                sendMouse(MotionEvent.ACTION_DOWN, lastX, lastY, videoWidth, videoHeight, 1f, BUTTON_PRIMARY, BUTTON_PRIMARY)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.MOUSE) {
                    // Second finger: this is a scroll, not a drag — release the button.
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
                    // Dropping back to one finger; ignore the remainder of the gesture.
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

    /** The wire encodes scroll values as i16 fixed point over the range [-16, 16]. */
    private fun scrollToI16FixedPoint(value: Float): Short {
        val clamped = (value / 16f).coerceIn(-1f, 1f)
        return if (clamped == 1f) 0x7fff.toShort() else (clamped * 0x8000).toInt().coerceIn(-0x8000, 0x7fff).toShort()
    }
}
