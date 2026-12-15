package com.magicdex

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.Presentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.os.SystemClock
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.magicdex.desktop.DesktopController
import com.magicdex.desktop.DesktopOverlayView
import com.magicdex.desktop.DexShell
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Fullscreen view of the DeX display.
 *
 * If an external display is connected the DeX video is presented there at the
 * display's native resolution (Presentation API); the phone screen becomes a
 * touchpad (one finger = click/drag, two fingers = scroll). Without an external
 * display the video is shown on the phone screen as before.
 *
 * Touch is forwarded to the DeX display; the system Back gesture/button is
 * forwarded as a DeX Back key. Closing happens through the ✕ button (with
 * confirmation) or the persistent notification's Stop action.
 */
class ViewerActivity : AppCompatActivity() {

    companion object {
        private const val TOUCHPAD_HINT =
            "整屏都是触摸板：单指点按=单击，双指滑=滚轮，双指长按=键盘。\n" +
                "移动窗口：在标题栏上长按到震动再拖（或双击后拖）。\n" +
                "应用内拖动（拖进度条等）：在内容上长按到震动再拖，或双击后按住拖。\n" +
                "屏幕默认黑屏省电；触摸或呼键盘会立刻亮。"

        /** Touchpad long-press before an armed press turns into a drag. */
        private const val PAD_LONG_PRESS_MS = 800L

        /**
         * Finger travel (pad px, Euclidean) that permanently disqualifies a press
         * from becoming a long-press.
         *
         * Moving and holding are two different gestures: once the finger has
         * genuinely moved it may only ever drive the pointer for the rest of this
         * press — stopping afterwards must NOT arm a drag, which is what the old
         * 46 px window allowed (a short slow slide kept the press "armed" and the
         * 800 ms tick then grabbed the window).
         *
         * The tolerance cannot be tight, though: a finger resting on the panel
         * drifts as the contact patch settles under pressure. 6 px made holding
         * still impossible (the previous build: the long-press simply never fired);
         * 18 px ≈ 6 mm is still far below any deliberate pointer move.
         */
        private const val PAD_HOLD_SLOP = 18f
    }

    private lateinit var root: FrameLayout
    private lateinit var touchpadArea: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var closeButton: ImageButton
    private lateinit var launchButton: android.widget.TextView
    private lateinit var padSpeedButton: android.widget.TextView
    private lateinit var mouseSpeedButton: android.widget.TextView
    private lateinit var keyboardButton: android.widget.TextView
    private lateinit var hotkeyButton: android.widget.TextView
    private lateinit var keyboardPanel: LinearLayout

    // DeX-style desktop shell (only when the session runs apps as windows).
    private var dexShell: DexShell? = null
    private var desktop: DesktopController? = null
    private var desktopOverlay: DesktopOverlayView? = null
    private var phoneCursor: ImageView? = null
    private var desktopGesture = false
    private var shellStarted = false
    private var ownDisplayId = -1
    private var presentationOverlay: DesktopOverlayView? = null

    /** Repaints every desktop overlay (phone and, when present, the external display). */
    private fun invalidateChrome() {
        // Called from the shell's polling thread: postInvalidate, never invalidate.
        desktopOverlay?.postInvalidate()
        presentationOverlay?.postInvalidate()
    }

    private val IDLE_DIM_MS = 5_000L

    /** Flip 5 cover display id, same value DexService watches for fold state. */
    private val COVER_DISPLAY_ID = 1

    /**
     * Idle blackout: the OLED is dimmed to 0 brightness this long after the last
     * finger touch. Mouse motion deliberately does not count — the screen should stay
     * dark while only the pointer moves.
     */
    private val dimRunnable = Runnable {
        if (!keyboardVisible && winKeyboardDialog == null) setDimmed(true)
    }

    private fun armDimTimer() {
        root.removeCallbacks(dimRunnable)
        root.postDelayed(dimRunnable, IDLE_DIM_MS)
    }

    /** Keeps the shell's clock and anything not repainted by the input paths fresh. */
    private val desktopTicker = object : Runnable {
        override fun run() {
            invalidateChrome()
            root.postDelayed(this, 500)
        }
    }

    private var surfaceReady = false
    private var surfaceGivenToDecoder = false

    private var displayManager: DisplayManager? = null
    private var presentation: Presentation? = null
    private var presentationSurfaceView: SurfaceView? = null
    private var presentationSurfaceReady = false
    private var presentationSurfaceGiven = false
    private var presentationDisplayId = -1
    private var cursorView: View? = null

    private val session: ScrcpySession?
        get() = ScrcpySession.current

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            refreshPresentation()
        }

        override fun onDisplayChanged(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == presentationDisplayId) {
                closePresentation()
            }
        }
    }

    private var mouseSens = 0.5f

    /** Pointer gain for a physical mouse (independent of [mouseSens]). */
    private var mouseSpeed = 1.0f

    // -- Temporary pointer diagnostics -----------------------------------------------
    private var debugHud: TextView? = null
    private var dbgGeneric = 0
    private var dbgLastKey = 0

    private val hudTicker = object : Runnable {
        override fun run() {
            val hud = debugHud
            if (hud != null && hud.visibility == View.VISIBLE) {
                val ctrl = session?.controller
                hud.text = buildString {
                    append("ev=").append(dbgGeneric)
                    append(" cap=")
                        .append(if (::touchpadArea.isInitialized &&
                            touchpadArea.hasPointerCapture()) 1 else 0)
                    append(" capEv=").append(dbgCaptured)
                    append(" k=").append(dbgLastKey)
                    append(" cur=").append(ctrl?.cursorX()?.toInt()).append(',')
                        .append(ctrl?.cursorY()?.toInt())
                    append(" sent=").append(ctrl?.sentCount ?: 0)
                    append(" spd=").append(mouseSpeed)
                }
            }
            root.postDelayed(this, 500)
        }
    }
    private var screenDimmed = false
    private var winKeyboardDialog: Dialog? = null
    private lateinit var keyboardInput: RawInputEditText
    private var keyboardVisible = false
    private val stickyMods = mutableSetOf<Int>()
    private val heldMods = mutableSetOf<Int>()
    private val lockedMods = mutableSetOf<Int>()
    private val lastModTap = mutableMapOf<Int, Long>()
    /** Modifiers that were held down while another key was pressed. */
    private val heldUsedMods = mutableSetOf<Int>()
    private val modButtons = mutableMapOf<Int, android.widget.TextView>()
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var maxPointers = 0
    private var gestureMoved = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var launcherAutoShown = false
    private var padHoldFired = false

    /** The desktop took the pad press and it may become a window drag on long-press. */
    private var padPressArmed = false

    /** The press landed on app content: a long-press may start an in-app drag. */
    private var contentPressArmed = false

    /**
     * Set once this press has moved past [PAD_HOLD_SLOP]. Latches for the whole
     * gesture: a press that moved is a pointer move, and parking the finger
     * afterwards must not turn it into a hold.
     */
    private var pressTraveled = false

    private val twoFingerHold = Runnable {
        if (maxPointers == 2 && !gestureMoved) {
            padHoldFired = true
            toggleKeyboard()
        }
    }

    /**
     * Fires while the finger is parked on a title bar / window edge / app content:
     * that is the deliberate "grab" for the touchpad, so swiping the pad never
     * drags windows or app elements by accident. Haptic tick = the press is now
     * held down and will follow the pointer (window drag or in-app drag).
     */
    private val padLongPress = Runnable {
        // Belt and braces: the press may have travelled after the timer was posted
        // (a lost MOVE, a re-post). A moved press is never a hold.
        if (pressTraveled) {
            padPressArmed = false
            contentPressArmed = false
            return@Runnable
        }
        val ctrl = session?.controller
        val shellController = desktop
        if (desktopGesture && padPressArmed) {
            if (ctrl != null && shellController != null &&
                shellController.beginPadDrag(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat())
            ) {
                touchpadArea.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                invalidateChrome()
            }
        } else if (contentPressArmed && ctrl != null) {
            val s = session
            if (s != null && ctrl.beginAppDrag(s.videoWidth, s.videoHeight)) {
                touchpadArea.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
        padPressArmed = false
        contentPressArmed = false
    }

    private var tickCursorX = Int.MIN_VALUE
    private var tickCursorY = Int.MIN_VALUE
    private var tickIdle = 0

    /** Fixed-rate pointer flusher: mouse motion is emitted evenly, not per event. */
    private val pointerTicker = object : Runnable {
        override fun run() {
            val s = session
            val ctrl = s?.controller
            if (s != null && ctrl != null && s.videoWidth > 0) {
                ctrl.flushPointer(s.videoWidth, s.videoHeight)
                val cx = ctrl.cursorX()
                val cy = ctrl.cursorY()
                // Redraw hover/cursor only when something changed — or occasionally
                // while the pointer rests (fullscreen reveal timeouts still need ticks).
                // Doing updateHover + cursor views 125 times a second for a still
                // pointer was a constant UI-thread burn while the mouse moved.
                tickIdle++
                if (cx != tickCursorX || cy != tickCursorY || tickIdle >= 16) {
                    tickCursorX = cx
                    tickCursorY = cy
                    tickIdle = 0
                    desktop?.updateHover(cx.toFloat(), cy.toFloat())
                    showCursorAt(cx, cy)
                    showPhoneCursorAt(cx, cy)
                }
            }
            root.postDelayed(this, 8)
        }
    }

    /**
     * Rewrites a mouse event's coordinates into touchpad space.
     *
     * The system delivers a mouse event to whichever view is under the pointer, so
     * `event.x/y` is relative to *that* view — while the controller scales against
     * the touchpad's size. Crossing from one view into another therefore changes the
     * coordinate origin mid-gesture: the delta collapses and the pointer appears to
     * hit an invisible line, until a fast move steps across it in a single event.
     * Anchoring everything to the touchpad's on-screen origin removes the seam.
     */
    private fun toTouchpadSpace(event: MotionEvent) {
        val loc = IntArray(2)
        touchpadArea.getLocationOnScreen(loc)
        event.offsetLocation(
            event.rawX - event.x - loc[0],
            event.rawY - event.y - loc[1]
        )
    }

    /** Physical mouse hover / scroll: route into DeX instead of the phone screen. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            dbgGeneric++
            val nowMs = android.os.SystemClock.uptimeMillis()
            if ((event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
                    event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) &&
                nowMs - genLogAt > 400
            ) {
                genLogAt = nowMs
                val c = session?.controller
                Log.i(
                    "PadCapture",
                    "gen action=${event.actionMasked} x=${event.rawX} y=${event.rawY} " +
                        "cur=${c?.cursorX()},${c?.cursorY()} " +
                        "hasCapture=${touchpadArea.hasPointerCapture()}"
                )
            }
            // Mouse motion must NOT wake the blacked-out screen: the OLED should stay
            // dark while only the pointer moves. A finger touch still wakes it.
            val s = session
            if (s != null && s.videoWidth > 0) {
                val ctrl = s.controller
                if (ctrl != null) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER -> {
                            // Re-base the delta reference (lift-and-replace resets).
                            ctrl.pointerSensitivity = mouseSens
                            toTouchpadSpace(event)
                            ctrl.mouseEnterReset(event)
                            return true
                        }
                        MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_SCROLL -> {
                            ctrl.pointerSensitivity = mouseSens
                            toTouchpadSpace(event)
                            ctrl.mouseEvent(
                                event, touchpadArea.width, touchpadArea.height,
                                s.videoWidth, s.videoHeight
                            )
                            showCursorAt(ctrl.cursorX(), ctrl.cursorY())
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // -- Pointer capture (relative mouse) -------------------------------------------
    // touchpadArea is focusable on purpose: on several builds an unfocused view makes
    // requestPointerCapture() fail silently while the system pointer still disappears,
    // which looks exactly like "the mouse is dead".

    private var dbgCaptured = 0
    private var captureAttempts = 0

    /**
     * Master switch for the pointer-capture (relative mouse) path.
     */
    private val CAPTURE_ENABLED = true

    /** Button currently held in relative mode (guards double press/release). */
    private var capHeld = 0

    private var capLogAt = 0L
    private var genLogAt = 0L

    /** Uptime of the last click injected into the virtual display (focus steal clue). */
    private var lastCapClickAt = 0L

    /**
     * Releases a captured press whose release got lost when focus (and with it the
     * capture) was momentarily taken away. Delayed so that a drag survives the short
     * focus bounce that clicking a window on the virtual display causes.
     */
    private val captureReleaseIfHeld = Runnable {
        if (capHeld == 0 && !capDesktopGesture) return@Runnable
        if (::touchpadArea.isInitialized && touchpadArea.hasPointerCapture()) {
            Log.i("PadCapture", "deferred release skipped: capture is back")
            return@Runnable
        }
        Log.i("PadCapture", "deferred release capHeld=$capHeld desktop=$capDesktopGesture")
        releaseCapturedButton()
    }

    private fun syncCapture() {
        if (!CAPTURE_ENABLED) return
        if (!::touchpadArea.isInitialized || !::root.isInitialized) return
        if (!hasWindowFocus()) return
        if (touchpadArea.hasPointerCapture()) return
        touchpadArea.requestFocus()
        touchpadArea.requestPointerCapture()
        captureAttempts++
        Log.i(
            "PadCapture",
            "syncCapture attempt=$captureAttempts hasCapture=${touchpadArea.hasPointerCapture()}"
        )
        if (!touchpadArea.hasPointerCapture() && captureAttempts < 8) {
            root.removeCallbacks(captureRetry)
            root.postDelayed(captureRetry, 500)
        }
    }

    private val captureRetry = Runnable { syncCapture() }

    private var captureHeld = false

    /**
     * Input focus belongs to one display at a time. When an activity resumes on the
     * virtual display (the launcher at session start, or any app window the user
     * opens) the focused display moves there, this window loses focus and the system
     * drops the pointer capture. If our own display then has NO focused window at
     * all — an in-app dialog, the IME or the system UI would still be reported as
     * one — pull the focus back with a shell start of ourselves.
     */
    private val captureReclaim = Runnable {
        if (!CAPTURE_ENABLED || hasWindowFocus()) return@Runnable
        val s = session ?: return@Runnable
        val myDisplay = display?.displayId ?: Display.DEFAULT_DISPLAY
        // A click we just injected into the virtual display is what moved the focused
        // display there: skip the (expensive) dumpsys check and reclaim right away —
        // each dismissed step is ~200 ms less time with the capture dropped.
        val quick = android.os.SystemClock.uptimeMillis() - lastCapClickAt < 1500
        lifecycleScope.launch {
            try {
                var mineNull = quick
                if (!quick) {
                    val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        s.shell(
                            "dumpsys window displays | grep -E 'Display: mDisplayId=|mCurrentFocus='",
                            4000L
                        )
                    }
                    var inMine = false
                    for (line in out.lineSequence()) {
                        val m = Regex("Display: mDisplayId=([0-9]+)").find(line)
                        if (m != null) {
                            inMine = m.groupValues[1].toInt() == myDisplay
                            continue
                        }
                        if (inMine && line.contains("mCurrentFocus=")) {
                            mineNull = line.contains("mCurrentFocus=null")
                            break
                        }
                    }
                }
                Log.i("PadCapture", "reclaim check display=$myDisplay mineNull=$mineNull quick=$quick")
                if (mineNull && !hasWindowFocus()) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        s.shell("am start --display $myDisplay -n $packageName/.ViewerActivity", 5000L)
                    }
                    Log.i("PadCapture", "reclaimed focus on display $myDisplay")
                }
            } catch (e: Exception) {
                Log.w("PadCapture", "reclaim failed", e)
            }
        }
    }

    /**
     * The system drops the capture without a focus change in some cases (e.g. a
     * disappearing overlay window): re-arm as soon as the state flips to lost.
     */
    private val captureWatchdog = object : Runnable {
        override fun run() {
            if (CAPTURE_ENABLED && ::touchpadArea.isInitialized) {
                val has = touchpadArea.hasPointerCapture()
                if (has != captureHeld) {
                    captureHeld = has
                    Log.i("PadCapture", "captureHeld=$has")
                    if (has) {
                        // The capture is back before the deferred release fired: the
                        // press survived the focus bounce.
                        root.removeCallbacks(captureReleaseIfHeld)
                    }
                    if (!has && hasWindowFocus()) {
                        captureAttempts = 0
                        syncCapture()
                    }
                }
            }
            root.postDelayed(this, 500)
        }
    }

    /** Drops a relative-mode press that can no longer receive its release. */
    private fun releaseCapturedButton() {
        if (capHeld == 0 && !capDesktopGesture) return
        closeCapturedPress(cancelled = true)
    }

    /** Ends the captured press currently tracked (button or desktop gesture). */
    private fun closeCapturedPress(cancelled: Boolean) {
        val s = session
        val ctrl = s?.controller
        if (capDesktopGesture) {
            if (ctrl != null) {
                desktop?.release(
                    ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(), cancelled = cancelled
                )
            }
            capDesktopGesture = false
            invalidateChrome()
        } else if (capHeld != 0 && ctrl != null && s != null) {
            ctrl.buttonRelative(capHeld, false, 0, s.videoWidth, s.videoHeight)
        }
        capHeld = 0
    }

    /** Starts a captured press: desktop chrome first, else the remote app. */
    private fun startCapturedPress(ctrl: com.magicdex.scrcpy.Controller, vw: Int, vh: Int) {
        lastCapClickAt = android.os.SystemClock.uptimeMillis()
        val onChrome = capHeld == MotionEvent.BUTTON_PRIMARY &&
            desktop?.press(
                ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(), padMode = false
            )?.let { it != DesktopController.PressResult.NONE } == true
        if (onChrome) {
            capDesktopGesture = true
            invalidateChrome()
        } else {
            ctrl.buttonRelative(capHeld, true, capHeld, vw, vh)
        }
    }

    /** Button held in relative mode that landed on our own desktop chrome (drag/resize). */
    private var capDesktopGesture = false

    /** Relative deltas from the captured pointer: no screen border, no letterbox gain. */
    private fun handleCapturedPointer(event: MotionEvent): Boolean {
        dbgCaptured++
        val amNow = event.actionMasked
        val now = android.os.SystemClock.uptimeMillis()
        if ((amNow != MotionEvent.ACTION_MOVE && amNow != MotionEvent.ACTION_HOVER_MOVE) ||
            now - capLogAt > 400
        ) {
            capLogAt = now
            Log.i(
                "PadCapture",
                "cap action=$amNow x=${event.x} y=${event.y} h=${event.historySize} " +
                    "bs=${event.buttonState} ab=${event.actionButton}"
            )
        }
        // Mouse motion must not wake the blacked-out screen (same rule as the
        // absolute path): only a finger touch lights it.
        val s = session ?: return false
        val ctrl = s.controller ?: return false
        if (s.videoWidth == 0 || s.videoHeight == 0) return false
        val vw = s.videoWidth
        val vh = s.videoHeight
        val tw = touchpadArea.width
        val th = touchpadArea.height
        when (amNow) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                // The release may have happened while the capture was momentarily
                // dropped (the dispatcher then delivers it to nobody, and its hover
                // re-entry does not carry a button state): sync from buttonState.
                if (capHeld != 0 && (event.buttonState and capHeld) == 0) {
                    Log.i("PadCapture", "button went up during gap capHeld=$capHeld")
                    closeCapturedPress(cancelled = true)
                }
                // A batched MotionEvent keeps the older samples in its history; the
                // event's own x/y is only the last one. Dropping them loses most of
                // the travel on a slow main thread and makes the leftover sample land
                // as one big jump.
                var dx = 0f
                var dy = 0f
                for (i in 0 until event.historySize) {
                    dx += event.getHistoricalX(i)
                    dy += event.getHistoricalY(i)
                }
                dx += event.x
                dy += event.y
                ctrl.moveRelative(dx, dy, event.buttonState, vw, vh, tw, th)
                if (capDesktopGesture) {
                    if (desktop?.drag(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat()) == false) {
                        capDesktopGesture = false
                    }
                    invalidateChrome()
                }
            }
            // Captured streams deliver both the button-flavoured pair and DOWN/UP;
            // the `capHeld` guard keeps the two forms from doubling a press.
            // NB: the first button pressed — whatever it is — arrives as ACTION_DOWN
            // with actionButton 0 (the button is only in buttonState).
            MotionEvent.ACTION_DOWN -> {
                // A DOWN is always a fresh press (the dispatcher only emits it when a
                // button went up->down). If we still think one is held, its release
                // was lost in a focus gap — close it first.
                if (capHeld != 0) {
                    Log.i("PadCapture", "stale press replaced by new DOWN capHeld=$capHeld")
                    closeCapturedPress(cancelled = true)
                }
                capHeld = buttonOf(event)
                // The desktop shell has priority over the app, exactly like the
                // absolute mouse path: title-bar buttons, dragging a window by its
                // bar and dragging a window edge to resize.
                startCapturedPress(ctrl, vw, vh)
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                // Some builds send only the button-flavoured pair. After an
                // ACTION_DOWN the matching BUTTON_PRESS arrives right behind it and
                // `capHeld` is already set then, so the duplicate is skipped.
                if (capHeld == 0) {
                    capHeld = buttonOf(event)
                    startCapturedPress(ctrl, vw, vh)
                }
            }
            MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP -> {
                if (capHeld != 0 || capDesktopGesture) closeCapturedPress(cancelled = false)
            }
            MotionEvent.ACTION_SCROLL ->
                ctrl.scrollRelative(
                    event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                    event.getAxisValue(MotionEvent.AXIS_VSCROLL), vw, vh
                )
            else -> return false
        }
        // Motion events are covered by pointerTicker (8 ms) which redraws hover/cursor
        // only when the cursor actually moved; doing it for every captured event too
        // multiplied that work by the mouse's report rate (125-1000 Hz).
        if (amNow != MotionEvent.ACTION_HOVER_MOVE && amNow != MotionEvent.ACTION_MOVE) {
            updateCursorViews()
        }
        return true
    }

    /** MotionEvent 的按钮常量与 scrcpy 的 actionButton 编码一致。 */
    private fun buttonOf(event: MotionEvent): Int {
        val b = event.actionButton
        if (b != 0) return b
        // ACTION_DOWN carries the pressed button only in buttonState (actionButton
        // is 0 there); the lowest set bit is that button's BUTTON_* constant.
        val held = event.buttonState
        if (held != 0) return held and -held
        return MotionEvent.BUTTON_PRIMARY
    }

    private fun updateCursorViews() {
        val ctrl = session?.controller ?: return
        desktop?.updateHover(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat())
        showCursorAt(ctrl.cursorX(), ctrl.cursorY())
        showPhoneCursorAt(ctrl.cursorX(), ctrl.cursorY())
    }

    private var mouseCaptured = false

    /** Physical mouse buttons: full event forwarding (all buttons, drag, release). */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            !ev.isFromSource(InputDevice.SOURCE_MOUSE)
        ) {
            // 按一下黑掉的屏幕必须马上亮：调黑只是把亮度置 0（省电），不是真息屏，
            // 触摸事件照常送达，所以能在这里第一时间恢复亮度。鼠标不参与点亮。
            setDimmed(false)
            armDimTimer()
        }
        if (!ev.isFromSource(InputDevice.SOURCE_MOUSE) &&
            (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL)
        ) {
            // Long gestures must not dim mid-way: restart the idle window on release.
            armDimTimer()
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val down = ev.actionMasked == MotionEvent.ACTION_DOWN
            val ending = ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            // A physical mouse always drives the remote pointer — even a click that
            // lands on the phone's own bar (键盘 / Win / 桌面 / 触板 / 鼠标) must reach
            // the remote desktop. The bar is meant to be tapped with a finger.
            if (down && !mouseCaptured) {
                mouseCaptured = true
            }
            if (mouseCaptured) {
                val s = session
                val ctrl = s?.controller
                if (s != null && ctrl != null && s.videoWidth > 0 && touchpadArea.width > 0) {
                    ctrl.pointerSensitivity = mouseSens
                    // Same seam as the hover path: the event's own coordinates are
                    // relative to whichever view the pointer is over.
                    toTouchpadSpace(ev)
                    if (down) {
                        ctrl.ensureCursor(s.videoWidth, s.videoHeight)
                        ctrl.mouseEnterReset(ev)
                        desktopGesture = desktop?.press(
                            ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(), padMode = false
                        ) != DesktopController.PressResult.NONE
                    }
                    if (desktopGesture) {
                        // The press landed on our chrome: move the pointer, never click
                        // through to the app, and let the desktop track the drag.
                        ctrl.mouseMoveOnly(
                            ev, touchpadArea.width, touchpadArea.height,
                            s.videoWidth, s.videoHeight
                        )
                        if (desktop?.drag(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat()) == false) {
                            desktopGesture = false
                        }
                        // Repaint the drag preview immediately: `am task resize` lags by
                        // an ADB round trip, so waiting for the 120 ms shell ticker makes
                        // the window feel like it is lagging behind the pointer.
                        invalidateChrome()
                        if (ending) {
                            desktop?.release(
                                ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(),
                                cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                            )
                            desktopGesture = false
                            desktopOverlay?.invalidate()
                        }
                    } else {
                        ctrl.mouseButtonEvent(
                            ev, touchpadArea.width, touchpadArea.height,
                            s.videoWidth, s.videoHeight
                        )
                    }
                    showCursorAt(ctrl.cursorX(), ctrl.cursorY())
                    showPhoneCursorAt(ctrl.cursorX(), ctrl.cursorY())
                }
                if (ending) mouseCaptured = false
                return true
            }
            if (ending) mouseCaptured = false
        }
        return super.dispatchTouchEvent(ev)
    }

    private var cursorMaskShown = -1
    private var cursorSizePx = 17

    /**
     * Draws our own cursor on the external display: virtual displays don't get a
     * system pointer icon, so without this the user can't see where input lands.
     * The glyph follows the window edge under the pointer (resize arrows).
     */
    private fun showCursorAt(videoX: Int, videoY: Int) {
        val cv = cursorView ?: return
        val sv = presentationSurfaceView ?: return
        val s = session ?: return
        if (s.videoWidth == 0 || sv.width == 0 || sv.height == 0) return
        val px = videoX.toFloat() * sv.width / s.videoWidth
        val py = videoY.toFloat() * sv.height / s.videoHeight
        val mask = desktop?.resizeCursorMask() ?: 0
        if (mask == 0) {
            // Hotspot at the arrow tip (top-left of the drawable).
            cv.x = px - 2f * resources.displayMetrics.density
            cv.y = py - 2f * resources.displayMetrics.density
        } else {
            // The resize glyph is centred on the pointer.
            cv.x = px - cursorSizePx / 2f
            cv.y = py - cursorSizePx / 2f
        }
        if (mask != cursorMaskShown) {
            cursorMaskShown = mask
            if (mask == 0) {
                cv.setBackgroundResource(R.drawable.cursor_arrow)
                cv.rotation = 0f
            } else {
                cv.setBackgroundResource(R.drawable.cursor_resize)
                val left = mask and 1 != 0
                val top = mask and 2 != 0
                val right = mask and 4 != 0
                val bottom = mask and 8 != 0
                cv.rotation = when {
                    (left || right) && (top || bottom) ->
                        if ((left && top) || (right && bottom)) 45f else -45f
                    left || right -> 0f
                    else -> 90f
                }
            }
        }
        cv.visibility = View.VISIBLE
    }

    /**
     * Pointer for the phone-screen case: the video is drawn by [surfaceView] inside
     * the touchpad, so the pointer maps onto that view's box.
     */
    private fun showPhoneCursorAt(videoX: Int, videoY: Int) {
        val cv = phoneCursor ?: return
        val s = session ?: return
        if (presentation != null || s.videoWidth == 0) {
            if (cv.visibility != View.GONE) cv.visibility = View.GONE
            return
        }
        val sv = surfaceView
        if (sv.width == 0 || sv.height == 0) return
        val d = resources.displayMetrics.density
        cv.x = sv.left + videoX.toFloat() * sv.width / s.videoWidth - 3f * d
        cv.y = sv.top + videoY.toFloat() * sv.height / s.videoHeight - 2f * d
        if (cv.visibility != View.VISIBLE) cv.visibility = View.VISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {        super.onCreate(savedInstanceState)
        // Folded, this screen lands on the cover display; stay above the keyguard.
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val activeSession = session
        if (activeSession == null) {
            finish()
            return
        }

        setContentView(R.layout.activity_viewer)
        root = findViewById(R.id.viewerRoot)
        touchpadArea = findViewById(R.id.touchpadArea)
        // Focusable + focused is a precondition for pointer capture on some builds.
        touchpadArea.isFocusable = true
        touchpadArea.isFocusableInTouchMode = true
        if (CAPTURE_ENABLED) {
            touchpadArea.setOnCapturedPointerListener { _, event -> handleCapturedPointer(event) }
        }
        surfaceView = findViewById(R.id.surfaceView)
        statusText = findViewById(R.id.viewerStatus)
        closeButton = findViewById(R.id.closeButton)
        launchButton = findViewById(R.id.launchButton)
        launchButton.setOnClickListener {
            // Bring the external-screen launcher to the front.
            session?.launchActivity("com.magicdex/.LauncherActivity")
        }
        padSpeedButton = findViewById(R.id.padSpeedButton)
        padSpeedButton.setOnClickListener { showPadSpeedPicker() }
        // Long-press toggles the pointer diagnostic readout (see hudTicker).
        padSpeedButton.setOnLongClickListener {
            debugHud?.visibility =
                if (debugHud?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            true
        }
        mouseSpeedButton = findViewById(R.id.mouseSpeedButton)
        mouseSpeedButton.setOnClickListener { showMouseSpeedPicker() }
        keyboardButton = findViewById(R.id.keyboardButton)
        keyboardButton.setOnClickListener { toggleKeyboard() }
        hotkeyButton = findViewById(R.id.hotkeyButton)
        hotkeyButton.setOnClickListener { showWinKeyboard() }
        keyboardPanel = findViewById(R.id.keyboardPanel)
        mouseSens = Prefs.getMouseSensitivity(this)
        // The touchpad speed setting lives on the controller; apply it before any
        // pointer event so the first gesture already moves at the chosen speed.
        activeSession.controller?.pointerSensitivity = mouseSens
        mouseSpeed = Prefs.getMouseSpeed(this).coerceIn(0.25f, 1.2f)
        activeSession.controller?.mouseSpeed = mouseSpeed

        // DeX-style shell: title bars + taskbar painted over the video, and the window
        // operations behind them. Only meaningful when the display is freeform.
        desktopOverlay = findViewById(R.id.desktopOverlay)
        phoneCursor = findViewById(R.id.phoneCursor)
        if (activeSession.isWindowed) {
            val shell = DexShell(this, activeSession)
            val shellController = DesktopController(this, shell)
            dexShell = shell
            desktop = shellController
            desktopOverlay?.controller = shellController
            shell.addListener { invalidateChrome() }
            root.postDelayed(desktopTicker, 120)
        } else {
            desktopOverlay?.visibility = View.GONE
        }

        // Orientation follows the system / gravity sensor: the pointer path is
        // relative (and the absolute fallback scales by the touchpad's own size),
        // so nothing here needs a forced orientation any more.

        // Arm the relative-mouse capture (retries until the window has focus).
        syncCapture()

        // Idle blackout: 5 s after the last finger touch the OLED is dimmed to save
        // power; any touch (see dispatchTouchEvent) lights it again and re-arms this.
        armDimTimer()
        root.postDelayed(pointerTicker, 8)

        // Temporary diagnostic readout for the "mouse freezes" report: it shows
        // whether samples arrive through the captured channel (capEv) or the
        // fallback (gen), where the pointer sits, and how many frames were sent.
        debugHud = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 10f
            setBackgroundColor(0x66000000.toInt())
            setPadding(8, 4, 8, 4)
            // Hidden by default: long-press the touchpad-speed button to show it.
            visibility = View.GONE
        }
        root.addView(
            debugHud,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP or android.view.Gravity.START
            )
        )
        root.postDelayed(hudTicker, 500)
        root.postDelayed(captureWatchdog, 500)

        keyboardInput = findViewById(R.id.keyboardInput)
        // WeChat IME's own Enter is greyed out, so give the input row its own ↵.
        findViewById<android.widget.TextView>(R.id.enterButton).setOnClickListener {
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
        }
        // RawInputEditText swallows the IME's commit (the field never receives the
        // committed text), so buffer it here; the debounce pastes the batch.
        keyboardInput.onCommitText = { text ->
            keyboardInput.text?.clear()
            pendingImeText.append(text)
            schedulePaste(600)
        }
        keyboardInput.onImeKey = { keyCode ->
            val ctrl = session?.controller
            when (keyCode) {
                KeyEvent.KEYCODE_DEL -> ctrl?.sendKeyPress(KeyEvent.KEYCODE_DEL)
                KeyEvent.KEYCODE_ENTER -> ctrl?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            }
        }
        keyboardInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val ed = s ?: return
                if (ed.isEmpty()) return
                schedulePaste(1_200)
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        keyboardInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                root.removeCallbacks(pasteDebounce)
                sendPasteThenEnter()
                true
            } else {
                false
            }
        }
        // In edge-to-edge mode the system doesn't resize the window for the IME,
        // so pad the root by the keyboard height to keep the input field visible
        // above it. Also hide the panel once the IME is gone.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // Landscape puts the nav buttons on the right edge; portrait at the
            // bottom. Keep the button bar clear of both.
            root.setPadding(0, 0, bars.right, maxOf(imeInsets.bottom, bars.bottom))
            val imeShown = insets.isVisible(WindowInsetsCompat.Type.ime())
            // 键盘一露头就把屏幕点亮：省电黑屏下看不清自己在打什么。
            if (imeShown) setDimmed(false)
            if (!imeShown && keyboardVisible) {
                root.postDelayed({
                    if (keyboardVisible && winKeyboardDialog == null && !imeStillVisible()) {
                        keyboardPanel.visibility = View.GONE
                        keyboardVisible = false
                        keyboardInput.clearFocus()
                        setDimmed(true)
                    }
                }, 300)
            }
            insets
        }

        // The screen stays on (the touchpad dies once the display sleeps), but
        // MagicDex no longer dims it to black by itself.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                surfaceGivenToDecoder = false
                offerSurface()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                surfaceGivenToDecoder = false
                session?.clearOutputSurface(holder.surface)
            }
        })

        // The whole touchpad area acts as a laptop touchpad. The keyboard row below
        // consumes its own touches.
        touchpadArea.setOnTouchListener { _, event ->
            val s = session ?: return@setOnTouchListener false
            if (s.videoWidth == 0 || touchpadArea.width == 0) return@setOnTouchListener false
            val ctrl = s.controller ?: return@setOnTouchListener false

            // Folded onto the cover display with no external screen: the video is right
            // here, so touches land where the finger is — the cover works like a real
            // touchscreen instead of a trackpad. (With glasses attached the video goes
            // there and this screen stays a trackpad.)
            // The cover display is the trackpad, never a touch surface: folding must land
            // straight on the pad (the desktop stays on the glasses).

            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                maxPointers = 1
                gestureMoved = false
                gestureStartX = event.x
                gestureStartY = event.y
                padHoldFired = false
                pressTraveled = false
                // Touching the pad ends any tapped-modifier arming, so a stale
                // Ctrl/Win can't leak into the keys pressed afterwards.
                if (stickyMods.isNotEmpty()) {
                    stickyMods.clear()
                    updateModHighlights()
                }
            } else {
                maxPointers = maxOf(maxPointers, event.pointerCount)
                if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    root.removeCallbacks(padLongPress)
                    contentPressArmed = false
                    if (event.pointerCount == 2) {
                        root.postDelayed(twoFingerHold, 600)
                    }
                }
            }

            // The desktop shell gets the press first: a title bar, a taskbar icon or the
            // app drawer. Anything else belongs to the app underneath (or to the pad).
            var swallowed = false
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !desktopGesture) {
                val shellController = desktop
                if (shellController != null) {
                    ctrl.ensureCursor(s.videoWidth, s.videoHeight)
                    val result = shellController.press(
                        ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(), padMode = true
                    )
                    desktopGesture = result != DesktopController.PressResult.NONE
                    padPressArmed = result == DesktopController.PressResult.ARM_MOVE ||
                        result == DesktopController.PressResult.ARM_RESIZE
                }
            }
                if (desktopGesture) {
                    swallowed = true
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            // The shell took the press, but the controller still needs
                            // this gesture's pad origin. Without it the first move
                            // computes its delta from the previous gesture and the
                            // pointer (and any dragged window) jumps across the screen.
                            ctrl.forwardTouchpadEvent(
                                event, touchpadArea.width, touchpadArea.height,
                                s.videoWidth, s.videoHeight, suppressClick = true
                            )
                            // An armed press becomes the drag only if the finger parks:
                            // this is the timer the move handler below cancels.
                            if (padPressArmed) {
                                root.postDelayed(padLongPress, PAD_LONG_PRESS_MS)
                            }
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            // A second finger means scroll, not drag: drop the armed
                            // press and let the pad engine take the gesture.
                            root.removeCallbacks(padLongPress)
                            padPressArmed = false
                            desktop?.cancelPress()
                            desktopGesture = false
                            desktopOverlay?.invalidate()
                            swallowed = false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val travel = kotlin.math.hypot(
                                event.x - gestureStartX, event.y - gestureStartY
                            )
                            if (travel > PAD_HOLD_SLOP) pressTraveled = true
                            if (!pressTraveled || !padPressArmed) {
                                // Keep the pointer following the finger: that is what
                                // drags the window once the press is engaged.
                                ctrl.forwardTouchpadEvent(
                                    event, touchpadArea.width, touchpadArea.height,
                                    s.videoWidth, s.videoHeight, suppressClick = true
                                )
                                if (desktop?.drag(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat()) == false) {
                                    desktopGesture = false
                                    padPressArmed = false
                                    root.removeCallbacks(padLongPress)
                                }
                            } else {
                                // The finger is moving: this was never a hold. Hand the
                                // gesture back to the pointer (no click, no drag).
                                root.removeCallbacks(padLongPress)
                                padPressArmed = false
                                desktop?.cancelPress()
                                desktopGesture = false
                                swallowed = false
                            }
                            desktopOverlay?.invalidate()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            root.removeCallbacks(padLongPress)
                            padPressArmed = false
                            val clickThrough = desktop?.release(
                                ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(),
                                cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                            ) == true
                            if (clickThrough && event.actionMasked == MotionEvent.ACTION_UP) {
                                // Tapped a window edge: that click belongs to the app
                                // (e.g. a player's fullscreen button in the corner).
                                ctrl.forwardTouchpadEvent(
                                    event, touchpadArea.width, touchpadArea.height,
                                    s.videoWidth, s.videoHeight
                                )
                            }
                            desktopGesture = false
                            desktopOverlay?.invalidate()
                        }
                    }
                }
            if (swallowed) return@setOnTouchListener true

            // The press belongs to app content (or to the pad itself). Arm the
            // "deliberate drag" model there too: long-press, or double-tap and keep
            // the second tap down, presses the primary button so seek bars and
            // swipe-to-adjust gestures work — while a plain swipe stays a pointer move.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                contentPressArmed = !desktopGesture
                root.removeCallbacks(padLongPress)
                if (contentPressArmed) root.postDelayed(padLongPress, PAD_LONG_PRESS_MS)
            } else if (event.actionMasked == MotionEvent.ACTION_MOVE && !desktopGesture) {
                val travel = kotlin.math.hypot(
                    event.x - gestureStartX, event.y - gestureStartY
                )
                if (travel > PAD_HOLD_SLOP) pressTraveled = true
                if (contentPressArmed && pressTraveled) {
                    // Steering the pointer, not holding to drag.
                    root.removeCallbacks(padLongPress)
                    contentPressArmed = false
                }
            }

            // Three-finger tap: toggle keyboard (and screen dimming). Not forwarded.
            if (maxPointers >= 3) {
                root.removeCallbacks(twoFingerHold)
                root.removeCallbacks(padLongPress)
                contentPressArmed = false
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.getX(0) - gestureStartX
                        val dy = event.getY(0) - gestureStartY
                        if (dx * dx + dy * dy > 60f * 60f) gestureMoved = true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!gestureMoved) toggleKeyboard()
                        maxPointers = 0
                        gestureMoved = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        maxPointers = 0
                        gestureMoved = false
                    }
                }
                return@setOnTouchListener true
            }

            // Two-finger hold fired: swallow the rest of this gesture.
            if (padHoldFired) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    padHoldFired = false
                }
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dxm = event.getX(0) - gestureStartX
                    val dym = event.getY(0) - gestureStartY
                    if (dxm * dxm + dym * dym > 40f * 40f) root.removeCallbacks(twoFingerHold)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    root.removeCallbacks(twoFingerHold)
                    root.removeCallbacks(padLongPress)
                }
            }

            // Touchscreen gestures behave like a laptop touchpad (relative cursor).
            ctrl.forwardTouchpadEvent(
                event, touchpadArea.width, touchpadArea.height,
                s.videoWidth, s.videoHeight
            )

            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                contentPressArmed = false
            }
            showCursorAt(ctrl.cursorX(), ctrl.cursorY())
            true
        }

        makeCloseButtonDraggable()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager?.registerDisplayListener(displayListener, null)
        refreshPresentation()

        // Fold/unfold changes the container size without recreating the activity
        // (configChanges); keep the video surface at the video's aspect ratio.
        touchpadArea.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                val s = session ?: return@addOnLayoutChangeListener
                if (s.videoWidth > 0) applyAspectRatio(s.videoWidth, s.videoHeight)
            }
        }

        lifecycleScope.launch {
            activeSession.state.collectLatest { state ->
                when (state) {
                    is ScrcpySession.State.Starting -> {
                        if (presentation == null) {
                            statusText.visibility = View.VISIBLE
                            statusText.text = state.message
                        }
                    }
                    is ScrcpySession.State.Running -> {
                        applyAspectRatio(state.videoWidth, state.videoHeight)
                        offerSurface()
                        updateStatusVisibility()
                        if (!shellStarted && state.displayId >= 0) {
                            shellStarted = true
                            dexShell?.start(state.displayId)
                        }
                        session?.controller?.pointerSensitivity = mouseSens
                        // Open our launcher on the external screen once the virtual
                        // display is up, so the user picks apps there. While folded
                        // the system would put it on the cover display and hide the
                        // touchpad, so only do this when the phone is open.
                        if (!launcherAutoShown && state.displayId >= 0) {
                            launcherAutoShown = true
                            val onDefault = (display?.displayId ?: Display.DEFAULT_DISPLAY) ==
                                Display.DEFAULT_DISPLAY
                            if (onDefault) {
                                // 桌面（应用列表）整屏铺满，App 以窗口浮在它上面。
                                // 但桌面必须是自由窗口而不是全屏任务：这台 ROM 上
                                // 自由窗口任务全是 isAlwaysOnTopFreeform，全屏任务
                                // 永远盖不过它们 —— 那样最小化（把桌面提到前面）就
                                // 成了空操作。自由窗口的桌面由 DexShell 拉满全屏。
                                activeSession.launchActivity(
                                    "com.magicdex/.LauncherActivity",
                                    fullscreen = false
                                )
                            }
                        }
                    }
                    is ScrcpySession.State.Stopped -> {
                        if (state.error != null) {
                            val dialog = AlertDialog.Builder(this@ViewerActivity)
                                .setTitle("会话已结束")
                                .setMessage(state.error)
                                .setPositiveButton("OK") { _, _ -> finish() }
                                .setOnDismissListener { finish() }
                                .create()
                            pinToBottom(dialog)
                            dialog.show()
                        } else {
                            finish()
                        }
                    }
                }
            }
        }
    }

    /** Creates or tears down the external-display presentation as needed. */
    private fun refreshPresentation() {
        val dm = displayManager ?: return
        val displays = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        // The scrcpy virtual display advertises PRESENTATION too, and so does the
        // Flip's cover display — which reports a scaled-up app size when folded.
        // Pick the largest candidate so the real external screen wins.
        // Never present onto the display this activity already occupies (folded, that
        // is the cover display): the video belongs on the glasses.
        val myDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val target: Display? = displays
            .filter { d ->
                d.displayId != Display.DEFAULT_DISPLAY &&
                    d.displayId != myDisplayId &&
                    // The Flip's cover display reports PRESENTATION too, and after an
                    // unfold it can win by size — the video then lands on a screen
                    // nobody is looking at.
                    d.displayId != COVER_DISPLAY_ID &&
                    !d.name.equals("scrcpy", ignoreCase = true)
            }
            .maxByOrNull { it.width.toLong() * it.height }
        android.util.Log.i(
            "ViewerActivity",
            "presentation target: " +
                displays.joinToString { "${it.displayId}:${it.width}x${it.height}:${it.name}" } +
                " -> " + (target?.displayId ?: "none")
        )

        if (target == null) {
            closePresentation()
            surfaceView.visibility = View.VISIBLE
            desktopOverlay?.visibility = if (desktop != null) View.VISIBLE else View.GONE
            updateStatusVisibility()
            return
        }
        if (presentation != null && presentationDisplayId == target.displayId) return

        closePresentation()
        presentationDisplayId = target.displayId

        // Phone screen no longer shows the video; it becomes the touchpad.
        surfaceView.visibility = View.GONE
        desktopOverlay?.visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.text = TOUCHPAD_HINT

        val pres = Presentation(this, target)
        val container = FrameLayout(pres.context)
        container.setBackgroundColor(Color.BLACK)
        val sv = SurfaceView(pres.context)
        container.addView(
            sv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // The desktop shell belongs on the display the user is looking at.
        desktop?.let { shellController ->
            val overlay = DesktopOverlayView(pres.context)
            overlay.controller = shellController
            container.addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            presentationOverlay = overlay
        }

        // Self-drawn cursor: virtual displays don't get a system pointer icon.
        // Use a classic Windows-style arrow (hotspot at the tip).
        val cursor = View(pres.context)
        val cursorSize = (44 * pres.context.resources.displayMetrics.density).toInt()
        cursorSizePx = cursorSize
        cursor.layoutParams = FrameLayout.LayoutParams(cursorSize, cursorSize)
        cursor.setBackgroundResource(R.drawable.cursor_arrow)
        cursor.visibility = View.GONE
        container.addView(cursor)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                presentationSurfaceReady = true
                presentationSurfaceGiven = false
                offerSurface()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                presentationSurfaceReady = false
                presentationSurfaceGiven = false
                session?.clearOutputSurface(holder.surface)
            }
        })
        // External displays with a touchscreen (e.g. portable monitors) can be
        // used directly; the coordinates are mapped to video space.
        sv.setOnTouchListener { v, event ->
            val s = session ?: return@setOnTouchListener false
            s.controller?.forwardMotionEvent(event, v.width, v.height, s.videoWidth, s.videoHeight)
            true
        }
        pres.setOnDismissListener {
            if (presentation === pres) {
                presentationOverlay = null
                presentation = null
                presentationSurfaceView = null
                cursorView = null
                presentationSurfaceReady = false
                presentationSurfaceGiven = false
                presentationDisplayId = -1
                // Fall back to showing the video on the phone screen.
                surfaceView.visibility = View.VISIBLE
                desktopOverlay?.visibility = if (desktop != null) View.VISIBLE else View.GONE
                surfaceView.post {
                    // A replacement presentation may already own the video (this fires
                    // when folding rebuilds the surfaces); do not steal it back.
                    if (presentation != null) return@post
                    val s = session
                    if (s != null && s.videoWidth > 0) {
                        applyAspectRatio(s.videoWidth, s.videoHeight)
                        session?.setOutputSurface(surfaceView.holder.surface)
                        surfaceGivenToDecoder = true
                        updateStatusVisibility()
                    }
                }
            }
        }
        pres.setContentView(container)
        try {
            pres.show()
        } catch (e: Exception) {
            // The display vanished between the lookup and show() (e.g. cable
            // re-plug); just fall back to the phone screen.
            android.util.Log.w("ViewerPres", "Presentation show failed", e)
            presentation = null
            presentationSurfaceView = null
            cursorView = null
            presentationSurfaceReady = false
            presentationSurfaceGiven = false
            presentationDisplayId = -1
            surfaceView.visibility = View.VISIBLE
            updateStatusVisibility()
            return
        }
        presentation = pres
        presentationSurfaceView = sv
        cursorView = cursor
        cursorMaskShown = -1
    }

    private fun closePresentation() {
        presentationOverlay = null
        val pres = presentation ?: return
        presentation = null
        presentationSurfaceView = null
        cursorView = null
        presentationSurfaceReady = false
        presentationSurfaceGiven = false
        presentationDisplayId = -1
        try {
            pres.dismiss()
        } catch (e: Exception) {
            // Already dismissed.
        }
    }

    private fun updateStatusVisibility() {
        if (presentation != null) {
            statusText.visibility = View.VISIBLE
            statusText.text = TOUCHPAD_HINT
        } else {
            val s = session
            if (s != null && s.videoWidth > 0) {
                statusText.visibility = View.GONE
            }
        }
    }

    /** Hands the surface to the virtual display once both exist. Idempotent. */
    private fun offerSurface() {
        val s = session ?: return
        val pres = presentation
        if (pres != null) {
            if (presentationSurfaceReady && !presentationSurfaceGiven) {
                presentationSurfaceView?.let { s.setOutputSurface(it.holder.surface) }
                presentationSurfaceGiven = true
            }
        } else {
            if (surfaceReady && !surfaceGivenToDecoder) {
                s.setOutputSurface(surfaceView.holder.surface)
                surfaceGivenToDecoder = true
            }
        }
    }

    /** Sizes the phone-screen SurfaceView to the video aspect ratio, centered. */
    private fun applyAspectRatio(videoWidth: Int, videoHeight: Int) {
        if (videoWidth == 0 || videoHeight == 0) return
        root.post {
            val containerWidth = root.width
            val containerHeight = root.height
            if (containerWidth == 0 || containerHeight == 0) return@post

            val scale = minOf(
                containerWidth.toFloat() / videoWidth,
                containerHeight.toFloat() / videoHeight
            )
            val params = surfaceView.layoutParams as FrameLayout.LayoutParams
            params.width = (videoWidth * scale).toInt()
            params.height = (videoHeight * scale).toInt()
            params.gravity = android.view.Gravity.CENTER
            surfaceView.layoutParams = params
        }
    }

    /**
     * Tap: stop dialog. Tap-and-hold: drag the button anywhere — it sits where DeX
     * draws its window controls, so it has to be able to get out of the way.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeCloseButtonDraggable() {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        val startDrag = Runnable {
            dragging = true
            closeButton.alpha = 0.9f
            closeButton.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }

        closeButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = view.translationX
                    startTy = view.translationY
                    dragging = false
                    view.postDelayed(startDrag, 350)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        view.translationX = startTx + dx
                        view.translationY = startTy + dy
                    } else if (dx * dx + dy * dy > slop * slop) {
                        // Moved before the hold completed: not a tap, not a drag.
                        view.removeCallbacks(startDrag)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(startDrag)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        dragging = false
                        view.alpha = 0.5f
                    } else if (dx * dx + dy * dy <= slop * slop) {
                        confirmStop()
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(startDrag)
                    if (dragging) {
                        dragging = false
                        view.alpha = 0.5f
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Anchors a dialog to the bottom of the screen, clear of the video and of the
     * hardware's own cutout / damaged bands in the top-middle of the inner display.
     */
    private fun pinToBottom(dialog: android.app.Dialog, heightFraction: Float? = null) {
        dialog.setOnShowListener {
            val w = dialog.window ?: return@setOnShowListener
            w.setGravity(android.view.Gravity.BOTTOM)
            if (heightFraction != null) {
                val lp = w.attributes
                lp.height = (resources.displayMetrics.heightPixels * heightFraction).toInt()
                w.attributes = lp
            }
        }
    }

    private fun confirmStop() {
        val displayId = session?.displayId ?: -1
        val displayNote = if (displayId >= 0) "\n\n虚拟显示器 ID：$displayId" else ""
        val dialog = AlertDialog.Builder(this)
            .setTitle("停止 DeX？")
            .setMessage(
                "这会结束会话并移除虚拟显示器。也可以先回桌面，稍后从通知栏回来。$displayNote"
            )
            .setPositiveButton("停止") { _, _ ->
                DexService.stop(this)
            }
            .setNegativeButton("取消", null)
            .create()
        pinToBottom(dialog)
        dialog.show()
    }

    /** Physical keyboard: forward every key into DeX (Back keeps working as Back). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        dbgLastKey = keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
            return true
        }
        // Esc is the desktop-wide "leave fullscreen", like a browser's video player —
        // but only as a bare Esc: with a modifier held it belongs to the remote
        // (Alt+Esc switches windows there, and Android does not intercept it).
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0 &&
            event.metaState == 0 && desktop?.exitFullscreenFromKeyboard() == true
        ) {
            return true
        }
        val ctrl = session?.controller ?: return super.onKeyDown(keyCode, event)
        // Alt+Tab: give it to a remote-desktop app in front (the remote OS does its own
        // window switching); otherwise cycle our own desktop windows — the system's
        // Alt+Tab Task Switcher on the virtual display gets stuck there.
        if (keyCode == KeyEvent.KEYCODE_TAB && event.repeatCount == 0 &&
            (event.metaState and KeyEvent.META_ALT_ON) != 0 &&
            !isRemoteDesktopPkg(desktop?.frontPackage())
        ) {
            desktop?.cycleWindows()
            return true
        }
        // Only the press is forwarded: the remote OS repeats a held key by itself, and
        // forwarding Android's repeat frames as well doubled the rate. A repeated
        // DOWN also re-armed keys whose UP had been lost, which is what made the
        // remote "stick" on one character.
        if (event.repeatCount == 0) {
            keysDown.add(keyCode)
            ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, 0, event.metaState)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val wasDown = keysDown.remove(keyCode)
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        val ctrl = session?.controller ?: return super.onKeyUp(keyCode, event)
        // A key we intercepted on the way down (Alt+Tab cycling) must not leave an
        // orphan UP on the remote.
        if (!wasDown) return true
        ctrl.sendKeyEvent(KeyEvent.ACTION_UP, keyCode, 0, event.metaState)
        return true
    }

    /** Apps that are remote-desktop clients: Alt+Tab belongs to them, not to us. */
    private fun isRemoteDesktopPkg(pkg: String?): Boolean {
        if (pkg == null) return false
        val p = pkg.lowercase()
        return p.startsWith("com.greenteng.gtwall") || p.contains("remote") ||
            p.contains("rdp") || p.contains("vnc") || p.contains("parsec") ||
            p.contains("teamviewer") || p.contains("sunlogin")
    }

    /** Keys the remote currently believes are held, so they can always be released. */
    private val keysDown = mutableSetOf<Int>()

    /**
     * Sends the missing UP for every key still held. Losing focus (dialog, IME,
     * another window) swallows the release, and the remote then repeats that key
     * forever — the "stuck key" symptom.
     */
    private fun releaseAllKeys() {
        if (keysDown.isEmpty()) return
        val ctrl = session?.controller
        for (code in keysDown) {
            ctrl?.sendKeyEvent(KeyEvent.ACTION_UP, code, 0, 0)
        }
        keysDown.clear()
    }

    private fun showPadSpeedPicker() {
        val values = arrayOf(0.5f, 0.75f, 1.0f, 1.3f, 1.6f, 2.0f)
        val labels = arrayOf("0.5（慢）", "0.75", "1.0", "1.3", "1.6（快）", "2.0（最快）")
        showSpeedOverlay("触摸板速度", values, labels, mouseSens) { picked ->
            mouseSens = picked
            Prefs.setMouseSensitivity(this, mouseSens)
            session?.controller?.pointerSensitivity = mouseSens
        }
    }

    private fun showMouseSpeedPicker() {
        // Motion already gets acceleration, so the useful range stops around 1.2;
        // the old 1.7 / 2.2 tiers were unusably fast.
        val values = arrayOf(0.25f, 0.4f, 0.6f, 0.8f, 1.0f, 1.2f)
        val labels = arrayOf(
            "0.25（很慢）", "0.4", "0.6", "0.8（默认）", "1.0", "1.2（最快）"
        )
        showSpeedOverlay("鼠标速度", values, labels, mouseSpeed) { picked ->
            mouseSpeed = picked
            Prefs.setMouseSpeed(this, mouseSpeed)
            session?.controller?.mouseSpeed = mouseSpeed
        }
    }

    private var speedOverlay: View? = null

    private fun dismissSpeedOverlay() {
        speedOverlay?.let { root.removeView(it) }
        speedOverlay = null
    }

    /**
     * Speed chooser drawn inside the viewer window instead of an AlertDialog.
     *
     * A dialog is a separate window: showing it steals window focus, which revokes
     * the pointer capture, and on many builds the capture could not be re-armed
     * afterwards — picking a speed then left the mouse dead. An in-window overlay
     * never changes focus, so the capture survives untouched.
     */
    private fun showSpeedOverlay(
        title: String,
        values: Array<Float>,
        labels: Array<String>,
        current: Float,
        onPick: (Float) -> Unit,
    ) {
        dismissSpeedOverlay()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val scrim = FrameLayout(this)
        scrim.isClickable = true
        scrim.setOnClickListener { dismissSpeedOverlay() }

        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setBackgroundColor(0xEE1B2430.toInt())
        card.setPadding(dp(18), dp(12), dp(18), dp(12))

        val titleView = TextView(this)
        titleView.text = title
        titleView.setTextColor(0xFFFFFFFF.toInt())
        titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
        titleView.setPadding(0, 0, 0, dp(6))
        card.addView(titleView)

        values.forEachIndexed { i, value ->
            val row = TextView(this)
            val selected = kotlin.math.abs(value - current) < 0.001f
            row.text = if (selected) "${labels[i]}  ✓" else labels[i]
            row.setTextColor(if (selected) 0xFF6FB3FF.toInt() else 0xFFE9ECF1.toInt())
            row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            row.setPadding(dp(4), dp(10), dp(4), dp(10))
            row.setOnClickListener {
                onPick(value)
                dismissSpeedOverlay()
            }
            card.addView(row)
        }

        val cardLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        cardLp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        cardLp.bottomMargin = dp(72)
        scrim.addView(card, cardLp)

        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        speedOverlay = scrim
    }

    private fun imeStillVisible(): Boolean {
        val insets = root.rootWindowInsets ?: return false
        return insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        if (keyboardVisible) {
            imm.hideSoftInputFromWindow(root.windowToken, 0)
            keyboardInput.clearFocus()
            keyboardPanel.visibility = View.GONE
            keyboardVisible = false
            setDimmed(true)
        } else {
            setDimmed(false)
            keyboardPanel.visibility = View.VISIBLE
            keyboardInput.requestFocus()
            keyboardInput.postDelayed({
                imm.showSoftInput(keyboardInput, InputMethodManager.SHOW_IMPLICIT)
            }, 120)
            keyboardVisible = true
        }
    }

    private fun setDimmed(dim: Boolean) {
        // 输入法正在显示时绝不熄屏（不管是哪个入口把键盘叫出来的）。
        if (dim && imeStillVisible()) return
        if (screenDimmed == dim) return
        // When the phone is folded this activity lands on the cover display, where
        // the touchpad must stay lit for the cover pad on top of it.
        val onCover = (display?.displayId ?: Display.DEFAULT_DISPLAY) != Display.DEFAULT_DISPLAY
        if (onCover) return
        screenDimmed = dim
        val attrs = window.attributes
        attrs.screenBrightness =
            if (dim) 0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
    }

    /**
     * ASCII text is injected as key events. Everything is mirrored to the
     * clipboard by the TextWatcher; for non-ASCII text a full Ctrl+V key
     * sequence is injected (Ctrl down, V down/up, Ctrl up) — a lone V with
     * metaState is dropped as a literal 'v' by remote-desktop apps, but the
     * full physical sequence usually survives. The field keeps its text so the
     * user can see what they typed; the send action clears it.
     */
    /** Committed IME text waiting for the debounce to paste it into the remote. */
    private val pendingImeText = StringBuilder()

    /** Debounced after typing stops: take everything typed, empty it, paste it. */
    private val pasteDebounce = Runnable { runPaste() }
    private var composeRetries = 0

    private fun schedulePaste(delayMs: Long) {
        root.removeCallbacks(pasteDebounce)
        root.postDelayed(pasteDebounce, delayMs)
    }

    private fun runPaste() {
        val ed = keyboardInput.text
        // Still composing (pinyin in progress): retry briefly, then force it so a
        // stuck composition span can't block input forever. Only the on-screen
        // composition lives in the field; committed text is buffered separately.
        val composing = ed != null &&
            android.view.inputmethod.BaseInputConnection.getComposingSpanStart(ed) >= 0
        val raw = pendingImeText.toString() + (ed?.toString() ?: "")
        if (raw.isEmpty()) {
            composeRetries = 0
            return
        }
        android.util.Log.i("ViewerPaste", "runPaste len=${raw.length} composing=$composing retries=$composeRetries")
        if (composing && composeRetries < 8) {
            composeRetries++
            root.postDelayed(pasteDebounce, 400)
            return
        }
        composeRetries = 0
        pendingImeText.setLength(0)
        keyboardInput.setText("")
        if (raw.all { it.code < 128 }) {
            android.util.Log.i("ViewerPaste", "injectText ascii")
            session?.controller?.injectText(raw)
            return
        }
        lifecycleScope.launch {
            try {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("dex", raw))
            } catch (e: Exception) {
                // Clipboard unavailable.
            }
            android.util.Log.i("ViewerPaste", "clipboard set, pasting after sync delay")
            // Let the remote-desktop app sync its clipboard before pasting.
            kotlinx.coroutines.delay(700)
            session?.sendKeyCombination(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V)
        }
    }

    /**
     * IME send action: paste whatever was typed, then press Enter in the remote.
     * CJK goes through the clipboard, which takes time, so Enter must be chained
     * after the paste — firing it first would submit before the text arrives.
     */
    private fun sendPasteThenEnter() {
        val ed = keyboardInput.text
        val raw = pendingImeText.toString() + (ed?.toString() ?: "")
        composeRetries = 0
        if (raw.isEmpty()) {
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            return
        }
        pendingImeText.setLength(0)
        keyboardInput.setText("")
        if (raw.all { it.code < 128 }) {
            android.util.Log.i("ViewerPaste", "send: injectText ascii + enter")
            session?.controller?.injectText(raw)
            lifecycleScope.launch {
                kotlinx.coroutines.delay(120)
                session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            }
            return
        }
        lifecycleScope.launch {
            try {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("dex", raw))
            } catch (e: Exception) {
                // Clipboard unavailable.
            }
            android.util.Log.i("ViewerPaste", "send: clipboard + ctrl-v + enter")
            kotlinx.coroutines.delay(700)
            session?.sendKeyCombination(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V)
            kotlinx.coroutines.delay(150)
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
        }
    }

    /** Modifiers that apply to the next key: held (finger down), tapped, or locked. */
    private fun activeMods(): List<Int> = (heldMods + stickyMods + lockedMods).toList()

    /** Highlights the modifier buttons (white key while active). */
    private fun updateModHighlights() {
        for ((code, b) in modButtons) {
            val active = stickyMods.contains(code) ||
                heldMods.contains(code) || lockedMods.contains(code)
            b.setBackgroundResource(if (active) R.drawable.key_bg_active else R.drawable.key_bg_special)
            b.setTextColor(if (active) 0xFF141414.toInt() else 0xFFEDEDED.toInt())
        }
    }

    /**
     * On-screen Windows keyboard laid out like a phone IME: dark rounded keys,
     * press ripple, haptic tap and a magnified key preview above the finger.
     * Keys go straight to the remote via the system keycombination path.
     */
    private fun showWinKeyboard() {
        // Coming straight from the system IME: flush whatever was typed, then close
        // the IME ourselves so its "IME closed" listener cannot hide the panel
        // ~300 ms later while the dialog is open.
        root.removeCallbacks(pasteDebounce)
        runPaste()
        if (keyboardVisible) {
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(keyboardInput.windowToken, 0)
            keyboardPanel.visibility = View.GONE
            keyboardInput.clearFocus()
            keyboardVisible = false
        }
        setDimmed(false)
        // A fresh dialog: drop modifiers left over from a previous open,
        // otherwise a later key press would silently carry Ctrl/Shift.
        stickyMods.clear()
        heldMods.clear()
        lockedMods.clear()
        heldUsedMods.clear()
        lastModTap.clear()
        modButtons.clear()
        class K(
            val label: String,
            val codes: IntArray,
            val mod: Boolean = false,
            val weight: Float = 1f,
            val special: Boolean = false,
            val spacer: Boolean = false,
            val arrow: Boolean = false,
            val size: Float = 0f,
            /** Swipe-up alternate (number/punctuation), like a phone IME's flick key. */
            val swipeCodes: IntArray? = null,
            val swipeLabel: String? = null,
            val onClick: (() -> Unit)? = null,
        )

        var dialogRef: Dialog? = null

        fun k(label: String, vararg codes: Int) = K(label, codes)
        fun s(label: String, vararg codes: Int) = K(label, codes, special = true)
        fun sw(label: String, weight: Float, vararg codes: Int) = K(label, codes, weight = weight, special = true)
        fun m(label: String, code: Int, weight: Float = 1f) =
            K(label, intArrayOf(code), mod = true, weight = weight, special = true)
        fun arrow(label: String, code: Int) =
            K(label, intArrayOf(code), special = true, arrow = true)
        /** Letter key with a swipe-up alternate: numbers on the top row, punctuation below. */
        fun ku(label: String, code: Int, swipeLabel: String, vararg swipeCodes: Int) =
            K(label, intArrayOf(code), swipeCodes = swipeCodes, swipeLabel = swipeLabel)

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val frame = FrameLayout(this)
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(5), dp(8), dp(5), dp(10))
        panel.setBackgroundResource(R.drawable.keyboard_bg)
        frame.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        // Gboard-style key preview: a magnified label floating above the finger.
        val preview = TextView(this)
        preview.visibility = View.GONE
        preview.gravity = Gravity.CENTER
        preview.setTextColor(0xFF141414.toInt())
        preview.textSize = 22f
        preview.setBackgroundResource(R.drawable.key_preview_bg)
        preview.isClickable = false
        preview.isFocusable = false
        preview.isEnabled = false
        frame.addView(preview)

        fun showPreview(key: View, label: String) {
            if (frame.width == 0 || key.width == 0) return
            preview.text = label
            val w = key.width.coerceIn(dp(44), dp(110))
            val h = dp(52)
            preview.layoutParams = FrameLayout.LayoutParams(w, h)
            val kl = IntArray(2)
            key.getLocationOnScreen(kl)
            val fl = IntArray(2)
            frame.getLocationOnScreen(fl)
            val cx = kl[0] - fl[0] + key.width / 2
            preview.x = (cx - w / 2).coerceIn(0, (frame.width - w).coerceAtLeast(0)).toFloat()
            preview.y = (kl[1] - fl[1] - h - dp(2)).coerceAtLeast(0).toFloat()
            preview.visibility = View.VISIBLE
        }

        fun sendKeyWithMods(codes: IntArray) {
            val mods = activeMods()
            for (m in mods) if (heldMods.contains(m)) heldUsedMods.add(m)
            stickyMods.clear()
            updateModHighlights()
            session?.sendKeyCombination(*(mods + codes.toList()).toIntArray())
        }

        fun addRow(keys: List<K>, heightDp: Int, textSize: Float, topGapDp: Int) {
            val r = LinearLayout(this)
            r.orientation = LinearLayout.HORIZONTAL
            for (key in keys) {
                if (key.spacer) {
                    r.addView(View(this), LinearLayout.LayoutParams(0, 1, key.weight))
                    continue
                }
                val b = TextView(this)
                b.text = key.label
                b.textSize = if (key.arrow) 17f else if (key.size > 0f) key.size else textSize
                b.gravity = Gravity.CENTER
                b.setTextColor(if (key.special) 0xFFEDEDED.toInt() else Color.WHITE)
                b.setBackgroundResource(
                    if (key.special) R.drawable.key_bg_special else R.drawable.key_bg
                )
                if (key.mod) {
                    // Hold to apply while the finger is down (multi-touch: hold Shift,
                    // tap arrows with another finger); tap = one-shot; double-tap = lock.
                    modButtons[key.codes[0]] = b
                    val code = key.codes[0]
                    var downAt = 0L
                    b.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downAt = ev.eventTime
                                heldUsedMods.remove(code)
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showPreview(v, key.label)
                                if (lockedMods.contains(code)) {
                                    lockedMods.remove(code)
                                    stickyMods.remove(code)
                                } else {
                                    heldMods.add(code)
                                }
                                updateModHighlights()
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                preview.visibility = View.GONE
                                if (heldMods.remove(code)) {
                                    // A click just presses the key once, like any other
                                    // key: nothing stays armed or highlighted. Combos
                                    // come from holding it (second finger) or from
                                    // double-tapping to lock it.
                                    if (ev.eventTime - downAt < 900) {
                                        val last = lastModTap[code] ?: 0L
                                        if (ev.eventTime - last < 400) {
                                            lockedMods.add(code)
                                            lastModTap[code] = 0L
                                        } else {
                                            lastModTap[code] = ev.eventTime
                                            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                                                session?.sendKeyCombination(code)
                                            }
                                        }
                                    }
                                    heldUsedMods.remove(code)
                                }
                                updateModHighlights()
                            }
                        }
                        true
                    }
                } else {
                    var downY = 0f
                    var swiped = false
                    val isDelete = key.codes.size == 1 && key.codes[0] == KeyEvent.KEYCODE_DEL
                    var repeating = false
                    val repeater = object : Runnable {
                        override fun run() {
                            if (!repeating || dialogRef?.isShowing != true) {
                                repeating = false
                                return
                            }
                            sendKeyWithMods(key.codes)
                            uiHandler.postDelayed(this, 70)
                        }
                    }
                    b.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downY = ev.y
                                swiped = false
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showPreview(v, key.label)
                                // Backspace deletes on press and keeps repeating
                                // while the finger stays down.
                                if (isDelete) {
                                    sendKeyWithMods(key.codes)
                                    repeating = true
                                    uiHandler.postDelayed(repeater, 420)
                                }
                            }
                            MotionEvent.ACTION_MOVE -> {
                                // Slide up past the threshold to arm the alternate
                                // (N-up = comma etc.); slide back down cancels it.
                                val alt = key.swipeLabel
                                if (alt != null) {
                                    val raised = downY - ev.y
                                    if (!swiped && raised > dp(16)) {
                                        swiped = true
                                        showPreview(v, alt)
                                    } else if (swiped && raised < dp(8)) {
                                        swiped = false
                                        showPreview(v, key.label)
                                    }
                                }
                            }
                            MotionEvent.ACTION_UP -> {
                                preview.visibility = View.GONE
                                if (isDelete) {
                                    repeating = false
                                    uiHandler.removeCallbacks(repeater)
                                } else {
                                    val alt = key.swipeCodes
                                    if (swiped && alt != null) {
                                        sendKeyWithMods(alt)
                                    } else if (key.onClick != null) {
                                        key.onClick.invoke()
                                    } else {
                                        sendKeyWithMods(key.codes)
                                    }
                                }
                            }
                            MotionEvent.ACTION_CANCEL -> {
                                preview.visibility = View.GONE
                                if (isDelete) {
                                    repeating = false
                                    uiHandler.removeCallbacks(repeater)
                                }
                            }
                        }
                        true
                    }
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, key.weight)
                lp.setMargins(dp(2), 0, dp(2), 0)
                if (key.swipeLabel != null) {
                    // Tiny gray glyph in the key's top-left corner, like WeChat's
                    // keyboard shows for its swipe-up characters.
                    val wrap = FrameLayout(this)
                    wrap.addView(
                        b,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    val hint = TextView(this)
                    hint.text = key.swipeLabel
                    hint.textSize = 10.5f
                    hint.setTextColor(0xFF8E8E93.toInt())
                    hint.isClickable = false
                    hint.isFocusable = false
                    val hlp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.START
                    )
                    hlp.setMargins(dp(7), dp(4), 0, 0)
                    wrap.addView(hint, hlp)
                    r.addView(wrap, lp)
                } else {
                    r.addView(b, lp)
                }
            }
            val rowLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
            rowLp.topMargin = dp(topGapDp)
            panel.addView(r, rowLp)
        }

        addRow(
            listOf(
                K("Esc", intArrayOf(KeyEvent.KEYCODE_ESCAPE), special = true, onClick = {
                    // Esc backs out of a fullscreen app first; otherwise it belongs
                    // to the app being controlled.
                    if (desktop?.exitFullscreenFromKeyboard() != true) {
                        session?.sendKeyCombination(KeyEvent.KEYCODE_ESCAPE)
                    }
                }),
                sw("粘贴", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V),
                sw("复制", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_C),
                sw("剪切", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_X),
                sw("撤销", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_Z),
                sw("全选", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A),
                K("▾", intArrayOf(), weight = 0.7f, special = true,
                    onClick = { dialogRef?.dismiss() }),
            ),
            44, 15f, 0
        )
        // Number row hidden in swipe-up on Q..P, like a phone IME.
        addRow(
            listOf(
                ku("Q", KeyEvent.KEYCODE_Q, "1", KeyEvent.KEYCODE_1),
                ku("W", KeyEvent.KEYCODE_W, "2", KeyEvent.KEYCODE_2),
                ku("E", KeyEvent.KEYCODE_E, "3", KeyEvent.KEYCODE_3),
                ku("R", KeyEvent.KEYCODE_R, "4", KeyEvent.KEYCODE_4),
                ku("T", KeyEvent.KEYCODE_T, "5", KeyEvent.KEYCODE_5),
                ku("Y", KeyEvent.KEYCODE_Y, "6", KeyEvent.KEYCODE_6),
                ku("U", KeyEvent.KEYCODE_U, "7", KeyEvent.KEYCODE_7),
                ku("I", KeyEvent.KEYCODE_I, "8", KeyEvent.KEYCODE_8),
                ku("O", KeyEvent.KEYCODE_O, "9", KeyEvent.KEYCODE_9),
                ku("P", KeyEvent.KEYCODE_P, "0", KeyEvent.KEYCODE_0),
            ),
            56, 21f, 6
        )
        addRow(
            listOf(
                K("", intArrayOf(), weight = 0.5f, spacer = true),
                ku("A", KeyEvent.KEYCODE_A, "!", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_1),
                ku("S", KeyEvent.KEYCODE_S, "?", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SLASH),
                ku("D", KeyEvent.KEYCODE_D, ":", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SEMICOLON),
                ku("F", KeyEvent.KEYCODE_F, ";", KeyEvent.KEYCODE_SEMICOLON),
                ku("G", KeyEvent.KEYCODE_G, "(", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_9),
                ku("H", KeyEvent.KEYCODE_H, ")", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_0),
                ku("J", KeyEvent.KEYCODE_J, "'", KeyEvent.KEYCODE_APOSTROPHE),
                ku("K", KeyEvent.KEYCODE_K, "\"", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_APOSTROPHE),
                ku("L", KeyEvent.KEYCODE_L, "@", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_2),
                K("", intArrayOf(), weight = 0.5f, spacer = true),
            ),
            56, 21f, 6
        )
        // Semicolon sits where the IME puts it: in double-pinyin ";" = ing.
        addRow(
            listOf(
                K("；", intArrayOf(KeyEvent.KEYCODE_SEMICOLON), weight = 1.5f, special = true),
                ku("Z", KeyEvent.KEYCODE_Z, "~", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_GRAVE),
                ku("X", KeyEvent.KEYCODE_X, "%", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_5),
                ku("C", KeyEvent.KEYCODE_C, "\$", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_4),
                ku("V", KeyEvent.KEYCODE_V, "#", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_3),
                ku("B", KeyEvent.KEYCODE_B, "&", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_7),
                ku("N", KeyEvent.KEYCODE_N, ",", KeyEvent.KEYCODE_COMMA),
                ku("M", KeyEvent.KEYCODE_M, ".", KeyEvent.KEYCODE_PERIOD),
                sw("⌫", 1.5f, KeyEvent.KEYCODE_DEL),
            ),
            56, 21f, 6
        )
        // Space row: modifiers on the left, space in the exact middle, Tab/↑/↵
        // filling the pad's upper cells so no cell sits empty.
        addRow(
            listOf(
                m("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, weight = 1.2f),
                m("Alt", KeyEvent.KEYCODE_ALT_LEFT),
                m("Win", KeyEvent.KEYCODE_META_LEFT),
                K("空格", intArrayOf(KeyEvent.KEYCODE_SPACE), weight = 3.8f),
                s("Tab", KeyEvent.KEYCODE_TAB),
                arrow("↑", KeyEvent.KEYCODE_DPAD_UP),
                s("↵", KeyEvent.KEYCODE_ENTER),
            ),
            54, 16f, 6
        )
        // Bottom row: Shift moved down here, Home/End/PgUp/PgDn beside the arrow pad.
        addRow(
            listOf(
                m("⇧", KeyEvent.KEYCODE_SHIFT_LEFT, weight = 1.4f),
                K("Home", intArrayOf(KeyEvent.KEYCODE_MOVE_HOME), weight = 1.4f, special = true),
                K("End", intArrayOf(KeyEvent.KEYCODE_MOVE_END), weight = 1.4f, special = true),
                K("PgUp", intArrayOf(KeyEvent.KEYCODE_PAGE_UP), weight = 1.4f, special = true),
                K("PgDn", intArrayOf(KeyEvent.KEYCODE_PAGE_DOWN), weight = 1.4f, special = true),
                arrow("←", KeyEvent.KEYCODE_DPAD_LEFT),
                arrow("↓", KeyEvent.KEYCODE_DPAD_DOWN),
                arrow("→", KeyEvent.KEYCODE_DPAD_RIGHT),
            ),
            54, 14f, 6
        )

        val dialog = Dialog(this)
        dialogRef = dialog
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(frame)
        // The touchpad stays usable while the keyboard is up: outside touches go
        // through and do NOT dismiss (use the ▾ key or Back to close).
        dialog.setCanceledOnTouchOutside(false)
        winKeyboardDialog = dialog
        dialog.setOnDismissListener {
            winKeyboardDialog = null
            if (!keyboardVisible) setDimmed(true)
        }
        dialog.show()
        val w = dialog.window ?: return
        w.setGravity(Gravity.BOTTOM)
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        // No dim layer: Android treats touches that pass through a dimmed window
        // as "untrusted" and drops them, which killed the touchpad above the keys.
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
    }

    override fun onResume() {
        super.onResume()
        // Living on the cover display is a normal state now: fold the phone and the
        // cover becomes the touchpad while the glasses keep showing the desktop.
        // (DexService moves this screen between the two displays as the phone folds
        // and unfolds.)
        hideSystemBars()
        if (session == null) {
            finish()
            return
        }
        // Moving between the inner and cover displays (fold / unfold) rebuilds every
        // surface on this side: drop the old presentation so the video is handed to a
        // fresh one instead of a window that no longer draws.
        val myDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        if (myDisplayId != ownDisplayId) {
            ownDisplayId = myDisplayId
            closePresentation()
        }
        refreshPresentation()
    }

    override fun onDestroy() {
        root.removeCallbacks(pointerTicker)
        root.removeCallbacks(twoFingerHold)
        root.removeCallbacks(padLongPress)
        root.removeCallbacks(desktopTicker)
        root.removeCallbacks(hudTicker)
        root.removeCallbacks(captureWatchdog)
        root.removeCallbacks(captureReclaim)
        root.removeCallbacks(captureRetry)
        root.removeCallbacks(captureReleaseIfHeld)
        root.removeCallbacks(dimRunnable)
        displayManager?.unregisterDisplayListener(displayListener)
        dexShell?.stop()
        closePresentation()
        super.onDestroy()
    }

    override fun onPause() {
        dismissSpeedOverlay()
        releaseAllKeys()
        if (CAPTURE_ENABLED) {
            // A click into the virtual display pauses this activity for a moment (the
            // focused display moves there). Do not drop a held button right away: the
            // deferred release covers a real pause, and a drag survives the bounce.
            root.removeCallbacks(captureReleaseIfHeld)
            root.postDelayed(captureReleaseIfHeld, 700)
        } else {
            root.removeCallbacks(captureReleaseIfHeld)
            releaseCapturedButton()
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Re-hide the navigation bar after returning from another window.
        if (hasFocus) {
            hideSystemBars()
            // Capture is dropped whenever another window takes focus; re-arm it.
            root.removeCallbacks(captureReclaim)
            captureAttempts = 0
            syncCapture()
        } else {
            // Keys whose UP never arrives (focus moved to a dialog or another window)
            // must be released or the remote keeps repeating them.
            releaseAllKeys()
            desktopGesture = false
            if (CAPTURE_ENABLED) {
                // Do not release a captured press right away: a click into the virtual
                // display moves the focused display there for a moment, and releasing
                // here would kill every drag-select at its first press. Give the
                // reclaim a moment; if the capture does not come back, the deferred
                // release fires so no button stays stuck.
                root.removeCallbacks(captureReleaseIfHeld)
                root.postDelayed(captureReleaseIfHeld, 500)
                root.removeCallbacks(captureReclaim)
                root.postDelayed(captureReclaim, 20)
            } else {
                releaseCapturedButton()
            }
        }
    }

    /**
     * Fold / unfold / rotation are handled in-place (configChanges), so the view
     * hierarchy survives while only its size changes. The surfaces are rebuilt,
     * which needs the video re-pointed, and the pointer delta reference must be
     * dropped — otherwise the first mouse sample after the change compares against a
     * position from the old geometry and flings the cursor.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        session?.controller?.resetMouseReference()
        closePresentation()
        refreshPresentation()
    }

    private fun hideSystemBars() {
        // Edge-to-edge only; the IME/inset listener pads the root manually.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // The touchpad is the whole screen: hide the navigation bar and give the
        // space to the pad (swipe up from the bottom edge to reveal it temporarily).
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
