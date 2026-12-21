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
import android.graphics.Rect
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

    /**
     * 外置鼠标（raw evdev）主键的优先仲裁：先交给桌面壳（标题栏按钮、拖窗、
     * 窗口外沿缩放、任务栏、应用抽屉），与触摸板 / 绝对坐标鼠标路径一致。
     * 返回 true 表示按下已被桌面壳消费，此时不再向虚拟屏里的 App 注入按键。
     */
    private val rawMouseDesktop = object : com.magicdex.scrcpy.Controller.RawMouseDesktop {
        override fun press(x: Float, y: Float): Boolean {
            val consumed = desktop?.press(x, y, padMode = false)?.let {
                it != DesktopController.PressResult.NONE
            } == true
            if (consumed) invalidateChrome()
            return consumed
        }

        override fun drag(x: Float, y: Float) {
            desktop?.drag(x, y)
            invalidateChrome()
        }

        override fun release(x: Float, y: Float, cancelled: Boolean) {
            desktop?.release(x, y, cancelled)
            invalidateChrome()
        }
    }

    /** 把 raw 鼠标主键 hook 绑到当前 controller（controller 可能晚于 Activity 就绪）。 */
    private fun bindRawMouseDesktop() {
        val ctrl = session?.controller ?: return
        ctrl.rawMouseDesktop = if (desktop != null) rawMouseDesktop else null
    }

    private val IDLE_DIM_MS = 5_000L

    /** 状态 / 媒体页的空闲调暗时长（媒体页播放中不自动调暗）。 */
    private val PAGE_IDLE_DIM_MS = 30_000L

    /** Flip 5 cover display id, same value DexService watches for fold state. */
    private val COVER_DISPLAY_ID = 1

    // -- 手机屏三页模式：触摸板 / 状态 / 媒体 -----------------------------------------

    private enum class PhoneMode { TOUCHPAD, STATUS, MEDIA }

    private class ModeItem(val root: View, val icon: ImageView, val label: TextView)

    private var phoneMode = PhoneMode.TOUCHPAD
    private val modeItems = LinkedHashMap<PhoneMode, ModeItem>()
    private var modeRailHost: FrameLayout? = null
    private var modeRail: LinearLayout? = null
    private var statusPanel: StatusPanel? = null
    private var mediaPanel: MediaPanel? = null

    /**
     * Idle blackout: the OLED is dimmed to 0 brightness after the last finger touch.
     * Mouse motion deliberately does not count — the screen should stay dark while
     * only the pointer moves. 触摸板 5 秒；状态/媒体页 30 秒（播放中也照常熄灭）。
     */
    private val dimRunnable = Runnable {
        if (keyboardVisible || winKeyboardOverlay != null) return@Runnable
        setDimmed(true)
    }

    /** 当前页的空闲调暗时长。 */
    private fun idleDimMs(): Long = when (phoneMode) {
        PhoneMode.TOUCHPAD -> IDLE_DIM_MS
        PhoneMode.STATUS, PhoneMode.MEDIA -> PAGE_IDLE_DIM_MS
    }

    private fun armDimTimer() {
        root.removeCallbacks(dimRunnable)
        val ms = idleDimMs()
        if (ms > 0) root.postDelayed(dimRunnable, ms)
    }

    /** After the finger/mouse rests, pull input focus back to the virtual display. */
    private val mouseFocusRestore = Runnable { session?.controller?.restoreInputFocus() }

    /** 系统输入法当前是否显示在手机屏（虚拟屏输入框拉起时，候选词显示在手机屏）。 */
    private var systemImeShown = false

    /** 当前这次亮屏是由输入法/键盘输入点亮的（打字续时用）；触摸点亮或调暗时清零。 */
    private var litByIme = false

    /**
     * 实体键盘按键活动：
     * - 手机屏正显示系统输入法（候选词在手机屏）时：暗则点亮、亮则续上 5 秒计时；
     * - 输入法被按键自动收起后，只要屏幕还是这次输入点亮的，也继续续时（避免
     *   连续打字途中被调暗）；屏幕已调暗后，无候选词的场景（如远程桌面里打字）
     *   不点亮手机屏。
     */
    private val keyActivityListener: () -> Unit = {
        if (keyboardVisible) {
            // 自己的屏幕键盘自己管亮屏/熄灭。
        } else if (systemImeShown) {
            litByIme = true
            if (screenDimmed) setDimmed(false) else armDimTimer()
        } else if (litByIme && !screenDimmed) {
            armDimTimer()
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

        override fun onDisplayChanged(displayId: Int) {
            // 折叠 / 展开换屏时外接屏可能只是状态或模式变化（没有 add/remove）。
            // 以前这里直接忽略：Presentation 被系统关掉或暂时选不到外接屏后，
            // 画面就永远退回手机屏（内屏或外屏）再也回不到外接屏。
            val myId = display?.displayId ?: Display.DEFAULT_DISPLAY
            if (displayId != Display.DEFAULT_DISPLAY &&
                displayId != COVER_DISPLAY_ID &&
                displayId != myId
            ) {
                refreshPresentation()
            }
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == presentationDisplayId) {
                refreshPresentation()
            }
        }
    }

    /** 外接屏 Presentation 失败 / 被系统收起后的重建重试（换屏瞬间外接屏可能暂时不可用）。 */
    private val presentationRetry = Runnable { refreshPresentation() }

    private fun schedulePresentationRetry() {
        if (isFinishing || isDestroyed || !::root.isInitialized) return
        root.removeCallbacks(presentationRetry)
        root.postDelayed(presentationRetry, 250L)
    }

    private fun cancelPresentationRetry() {
        if (::root.isInitialized) root.removeCallbacks(presentationRetry)
    }

    /** 外接屏候选（不含默认屏、当前屏、外屏、虚拟屏 scrcpy / magicdex）。 */
    private fun externalCandidates(): List<Display> {
        val dm = displayManager ?: return emptyList()
        val myDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val virtualId = session?.displayId ?: -1
        return dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filter { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
                d.displayId != myDisplayId &&
                d.displayId != COVER_DISPLAY_ID &&
                d.displayId != virtualId &&
                !d.name.equals("scrcpy", ignoreCase = true) &&
                !d.name.equals("magicdex", ignoreCase = true)
        }
    }

    private var mouseSens = 0.5f

    /** Pointer gain for a physical mouse (independent of [mouseSens]). */
    private var mouseSpeed = 1.0f

    private var screenDimmed = false
    /** 屏幕键盘面板：同一个窗口内的最上层 View（不再用 Dialog，见 showWinKeyboard）。 */
    private var winKeyboardOverlay: View? = null
    /** Releases modifiers still held down on the remote when the panel goes away. */
    private var winKeyboardReleaseMods: (() -> Unit)? = null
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

    private var desktopFocusWanted: Boolean? = null

    /**
     * 桌面前台时让 LauncherActivity 窗口可聚焦（虚拟屏上必须有 focused window，
     * 否则物理键盘/按键事件进不了虚拟屏）；有 App 窗口在前时切成不可聚焦，
     * 避免这台 ROM 上「触摸非焦点窗口 → 桌面任务跳到 App 上面」的问题。
     */
    private fun syncDesktopWindowFocus() {
        val launcher = LauncherActivity.instance ?: return
        val want = desktop?.frontPackage() == null
        if (desktopFocusWanted != want) {
            desktopFocusWanted = want
            launcher.setDesktopFocusable(want)
        }
    }

    /** Fixed-rate pointer flusher: mouse motion is emitted evenly, not per event. */
    private val pointerTicker = object : Runnable {
        override fun run() {
            val s = session
            val ctrl = s?.controller
            if (s != null && ctrl != null && s.videoWidth > 0) {
                ctrl.flushPointer(s.videoWidth, s.videoHeight)
                val cx = ctrl.cursorX()
                val cy = ctrl.cursorY()
                tickIdle++
                if (cx != tickCursorX || cy != tickCursorY || tickIdle >= 16) {
                    tickCursorX = cx
                    tickCursorY = cy
                    tickIdle = 0
                    syncDesktopWindowFocus()
                    if (desktop?.updateHover(cx.toFloat(), cy.toFloat()) == true) {
                        invalidateChrome()
                    }
                    showCursorAt(cx, cy)
                    showPhoneCursorAt(cx, cy)
                }
            }
            schedulePointerTick()
        }
    }

    private fun schedulePointerTick() {
        if (isFinishing || isDestroyed) return
        android.view.Choreographer.getInstance().postFrameCallback {
            if (!isFinishing && !isDestroyed) pointerTicker.run()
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
            // The raw evdev reader drives the pointer; swallow the system's own
            // copies so they cannot double up (with EVIOCGRAB they never arrive).
            if (session?.rawMouseActive == true) return true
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
                            root.removeCallbacks(mouseFocusRestore)
                            root.postDelayed(mouseFocusRestore, 120)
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

    private var captureAttempts = 0

    /**
     * Master switch for the pointer-capture (relative mouse) path.
     *
     * Off: Android pointer capture needs this window to hold window focus on the
     * phone display, which steals the focused display from the virtual display and
     * sends physical-keyboard events back through this activity (the old keyboard
     * bugs). The external mouse is instead grabbed at the evdev level by the shell
     * MouseReader helper, which never touches Android's input focus at all.
     */
    private val CAPTURE_ENABLED = false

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
                    Log.i("FocusDiag", "reclaim focus -> am start ViewerActivity")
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
        if (desktop?.updateHover(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat()) == true) {
            invalidateChrome()
        }
        showCursorAt(ctrl.cursorX(), ctrl.cursorY())
        showPhoneCursorAt(ctrl.cursorX(), ctrl.cursorY())
    }

    private var mouseCaptured = false

    /** Physical mouse buttons: full event forwarding (all buttons, drag, release). */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE) && session?.rawMouseActive == true) {
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            !ev.isFromSource(InputDevice.SOURCE_MOUSE)
        ) {
            // 按一下黑掉的屏幕必须马上亮：调黑只是把亮度置 0（省电），不是真息屏，
            // 触摸事件照常送达，所以能在这里第一时间恢复亮度。鼠标不参与点亮。
            litByIme = false
            setDimmed(false)
            armDimTimer()
        }
        if (!ev.isFromSource(InputDevice.SOURCE_MOUSE) &&
            (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL)
        ) {
            // Long gestures must not dim mid-way: restart the idle window on release.
            armDimTimer()
            // Put the focused display back on the virtual display so the physical
            // keyboard takes its native path again.
            session?.controller?.restoreInputFocus()
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val down = ev.actionMasked == MotionEvent.ACTION_DOWN
            val ending = ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            if (down || ending) {
                Log.i(
                    "MouseDiag",
                    "mouseTouch act=${ev.actionMasked} btnState=${ev.buttonState} " +
                        "actionBtn=${ev.actionButton} desktopGesture=$desktopGesture " +
                        "mouseCaptured=$mouseCaptured"
                )
            }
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
                            invalidateChrome()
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
                if (ending) {
                    mouseCaptured = false
                    session?.controller?.restoreInputFocus()
                }
                return true
            }
            if (ending) {
                mouseCaptured = false
                session?.controller?.restoreInputFocus()
            }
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
            // translationX/Y: moving the cursor every frame must not trigger
            // requestLayout on the whole presentation hierarchy (that layout pass
            // is what made a 2K/4K desktop feel sluggish).
            cv.translationX = px - 2f * resources.displayMetrics.density
            cv.translationY = py - 2f * resources.displayMetrics.density
        } else {
            // The resize glyph is centred on the pointer.
            cv.translationX = px - cursorSizePx / 2f
            cv.translationY = py - cursorSizePx / 2f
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
        cv.translationX = sv.left + videoX.toFloat() * sv.width / s.videoWidth - 3f * d
        cv.translationY = sv.top + videoY.toFloat() * sv.height / s.videoHeight - 2f * d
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
        // 外屏折叠后模式图标栏放在 root 底部 padding（突出条）里，默认 clipToPadding=true
        // 会把这块裁掉；关掉裁剪，突出条里的图标才能画出来、点到。
        root.clipToPadding = false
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
            // 任务栏「返回」键：把返回键注入虚拟屏（和手机返回键同一路径）。
            shellController.onNavBack = {
                session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
            }
            dexShell = shell
            desktop = shellController
            desktopOverlay?.controller = shellController
            shell.addListener {
                invalidateChrome()
                if (::root.isInitialized) root.post { syncDesktopWindowFocus() }
            }
        } else {
            desktopOverlay?.visibility = View.GONE
        }
        bindRawMouseDesktop()
        setupPhoneModes(activeSession)

        // Orientation follows the system / gravity sensor: the pointer path is
        // relative (and the absolute fallback scales by the touchpad's own size),
        // so nothing here needs a forced orientation any more.

        // Arm the relative-mouse capture (retries until the window has focus).
        syncCapture()

        // Idle blackout: 5 s after the last finger touch the OLED is dimmed to save
        // power; any touch (see dispatchTouchEvent) lights it again and re-arms this.
        armDimTimer()
        activeSession.keyActivityListener = keyActivityListener
        schedulePointerTick()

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
            // 外屏（Flip5 文件夹形异形屏）左下角突出区的高度：把底部按钮栏与触摸板
            // 留在主屏区域里，突出区整块让给模式切换图标栏（见 layoutModeRail）。
            val tab = coverTabFrom(
                insets.displayCutout?.boundingRects, root.width, root.height
            )
            val tabBottom = tab?.height() ?: 0
            // Landscape puts the nav buttons on the right edge; portrait at the
            // bottom. Keep the button bar clear of both.
            root.setPadding(0, 0, bars.right, maxOf(imeInsets.bottom, bars.bottom, tabBottom))
            // 内屏状态栏（时间 / 电池）在顶部，状态页与媒体页的标题别被它压住。
            statusPanel?.setTopInset(bars.top)
            mediaPanel?.setTopInset(bars.top)
            root.post { layoutModeRail() }
            val imeShown = insets.isVisible(WindowInsetsCompat.Type.ime())
            systemImeShown = imeShown
            // 输入法一露头就点亮（虚拟屏上搜索框拉起的系统输入法候选词显示在手机屏）；
            // setDimmed(false) 会重置 5 秒空闲计时，停手后自动再暗回去。
            if (imeShown) {
                litByIme = true
                setDimmed(false)
            }
            if (!imeShown && keyboardVisible) {
                root.postDelayed({
                    if (keyboardVisible && winKeyboardOverlay == null && !imeStillVisible()) {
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
                // 缓冲尺寸 = 视频尺寸：虚拟屏按自己的分辨率合成，SurfaceView 图层再
                // 由系统缩放到控件大小。不设的话缓冲取控件尺寸（4K 外接屏 = 3840×2160），
                // 选 2K/1080p 规格时画面只画在缓冲区左上角一小块里，不铺满。
                val s0 = session
                if (s0 != null && s0.videoWidth > 0) {
                    holder.setFixedSize(s0.videoWidth, s0.videoHeight)
                }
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
            // 状态 / 媒体页激活时触摸板不接收触摸（INVISIBLE 之外再加一道保险）。
            if (phoneMode != PhoneMode.TOUCHPAD) return@setOnTouchListener false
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
                            invalidateChrome()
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
                            invalidateChrome()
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
                            invalidateChrome()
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
                        // 缓冲尺寸钉成视频分辨率（选 2K/1080p 时画面才能铺满外接屏）
                        if (state.videoWidth > 0) {
                            if (surfaceReady) {
                                surfaceView.holder.setFixedSize(state.videoWidth, state.videoHeight)
                            }
                            if (presentationSurfaceReady) {
                                presentationSurfaceView?.holder
                                    ?.setFixedSize(state.videoWidth, state.videoHeight)
                            }
                        }
                        offerSurface()
                        updateStatusVisibility()
                        if (!shellStarted && state.displayId >= 0) {
                            shellStarted = true
                            dexShell?.start(state.displayId)
                        }
                        session?.controller?.pointerSensitivity = mouseSens
                        bindRawMouseDesktop()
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
        // Never present onto the display this activity already occupies (folded, that
        // is the cover display): the video belongs on the glasses.
        val myDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val virtualId = session?.displayId ?: -1
        val candidates = displays.filter { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
                d.displayId != myDisplayId &&
                d.displayId != COVER_DISPLAY_ID &&
                d.displayId != virtualId &&
                !d.name.equals("scrcpy", ignoreCase = true) &&
                !d.name.equals("magicdex", ignoreCase = true)
        }
        // 只选真正点亮且有效的屏：Presentation 在目标屏 STATE_OFF 时 show() 会立刻
        // 自己 dismiss，随后旧逻辑就把画面退回手机屏了。
        val target: Display? = candidates
            .filter { it.isValid && it.state == Display.STATE_ON }
            .maxByOrNull { it.width.toLong() * it.height }
        android.util.Log.i(
            "ViewerActivity",
            "presentation target: " +
                displays.joinToString {
                    "${it.displayId}:${it.width}x${it.height}:${it.state}:${it.name}"
                } +
                " -> " + (target?.displayId ?: "none") + " cand=${candidates.size}"
        )

        if (target == null) {
            if (candidates.isNotEmpty()) {
                // 外接屏还接着，只是换屏瞬间暂时没亮 / 不可用：不要把画面退回手机屏，
                // 保持现状并定时重试，等它恢复后重新挂上 Presentation。
                schedulePresentationRetry()
                updateModeRail()
                return
            }
            // 确实没有外接屏：退回手机屏显示视频（原有逻辑）。
            cancelPresentationRetry()
            closePresentation()
            showVideoOnPhone()
            updateModeRail()
            return
        }
        cancelPresentationRetry()
        if (presentation != null && presentationDisplayId == target.displayId) {
            updateModeRail()
            return
        }

        closePresentation()
        presentationDisplayId = target.displayId
        presentationSurfaceReady = false
        presentationSurfaceGiven = false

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
                // 只认当前这次 Presentation 的 surface：旧 Presentation 迟到的回调不能
                // 把共享的 ready 标志写给新的 SurfaceView。
                if (presentation !== pres) return
                // 缓冲 = 视频分辨率，图层铺满 SurfaceView：外接屏 4K 选 1440p/1080p 规格时
                // 由系统把画面放大铺满，而不是画在 4K 缓冲的左上角一小块里。
                val s0 = session
                if (s0 != null && s0.videoWidth > 0) {
                    holder.setFixedSize(s0.videoWidth, s0.videoHeight)
                }
                presentationSurfaceReady = true
                presentationSurfaceGiven = false
                offerSurface()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (presentation === pres) {
                    presentationSurfaceReady = false
                    presentationSurfaceGiven = false
                }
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
            if (presentation !== pres) return@setOnDismissListener
            // 系统把外接屏 Presentation 关掉了（换屏 / 外接屏瞬间不可用 / 窗口被系统收起）。
            presentationOverlay = null
            presentation = null
            presentationSurfaceView = null
            cursorView = null
            presentationSurfaceReady = false
            presentationSurfaceGiven = false
            presentationDisplayId = -1
            if (externalCandidates().isNotEmpty()) {
                // 外接屏还接着：重建 Presentation，别把画面退回手机屏（内屏或外屏）。
                android.util.Log.i(
                    "ViewerActivity",
                    "presentation dismissed while external display present, retrying"
                )
                schedulePresentationRetry()
            } else {
                showVideoOnPhone()
            }
            updateModeRail()
        }
        // 先登记再 show：show() 期间 / 之后马上触发的 surface 回调需要看到 presentation。
        presentation = pres
        presentationSurfaceView = sv
        cursorView = cursor
        cursorMaskShown = -1
        pres.setContentView(container)
        try {
            pres.show()
        } catch (e: Exception) {
            // 换屏瞬间可能暂时加不上窗口（display 正在切换）；外接屏还在就重试，
            // 真没外接屏了才退回手机屏。
            android.util.Log.w("ViewerPres", "Presentation show failed", e)
            presentation = null
            presentationOverlay = null
            presentationSurfaceView = null
            cursorView = null
            presentationSurfaceReady = false
            presentationSurfaceGiven = false
            presentationDisplayId = -1
            if (externalCandidates().isNotEmpty()) {
                schedulePresentationRetry()
            } else {
                showVideoOnPhone()
            }
            updateModeRail()
            return
        }
        updateModeRail()
    }

    /** 确实没有外接屏时，把虚拟屏画面退回手机屏显示。 */
    private fun showVideoOnPhone() {
        surfaceView.visibility = View.VISIBLE
        desktopOverlay?.visibility = if (desktop != null) View.VISIBLE else View.GONE
        updateStatusVisibility()
        surfaceView.post {
            // A replacement presentation may already own the video (this fires
            // when folding rebuilds the surfaces); do not steal it back.
            if (presentation != null) return@post
            val s = session
            if (s != null && s.videoWidth > 0 && surfaceReady &&
                surfaceView.holder.surface.isValid
            ) {
                applyAspectRatio(s.videoWidth, s.videoHeight)
                s.setOutputSurface(surfaceView.holder.surface)
                surfaceGivenToDecoder = true
                updateStatusVisibility()
            }
        }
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

    // -- 手机屏三页模式：触摸板 / 状态 / 媒体 -----------------------------------------

    private fun setupPhoneModes(activeSession: ScrcpySession) {
        modeRailHost = findViewById(R.id.modeRailHost)
        modeRail = findViewById(R.id.modeRail)
        fun item(mode: PhoneMode, rootId: Int, iconId: Int, labelId: Int) {
            val rootView = findViewById<View>(rootId)
            val icon = findViewById<ImageView>(iconId)
            val label = findViewById<TextView>(labelId)
            rootView.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                setPhoneMode(mode)
            }
            modeItems[mode] = ModeItem(rootView, icon, label)
        }
        item(PhoneMode.TOUCHPAD, R.id.modeTouchpad, R.id.modeTouchpadIcon, R.id.modeTouchpadLabel)
        item(PhoneMode.STATUS, R.id.modeStatus, R.id.modeStatusIcon, R.id.modeStatusLabel)
        item(PhoneMode.MEDIA, R.id.modeMedia, R.id.modeMediaIcon, R.id.modeMediaLabel)

        // 页面插在桌面壳之上、键盘面板 / 底部按钮栏 / 模式图标栏之下（index 2、3）。
        val status = StatusPanel(this) { session }
        status.visibility = View.GONE
        root.addView(
            status, 2,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        statusPanel = status

        val media = MediaPanel(this) { session }
        media.visibility = View.GONE
        root.addView(
            media, 3,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        mediaPanel = media

        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) layoutModeRail()
        }
        updateModeRailHighlight()
        updateModeRail()
    }

    /** 切页：离开触摸板时清掉进行中的手势 / 屏幕键盘并把输入焦点还给虚拟屏。 */
    private fun setPhoneMode(mode: PhoneMode) {
        val target = if (mode != PhoneMode.TOUCHPAD && presentation == null) {
            PhoneMode.TOUCHPAD
        } else {
            mode
        }
        if (phoneMode == target) {
            updateModeRailHighlight()
            return
        }
        if (phoneMode == PhoneMode.TOUCHPAD) {
            root.removeCallbacks(padLongPress)
            root.removeCallbacks(twoFingerHold)
            desktop?.cancelPress()
            desktopGesture = false
            padPressArmed = false
            contentPressArmed = false
            padHoldFired = false
            if (keyboardVisible) toggleKeyboard()
            dismissWinKeyboard()
            session?.controller?.restoreInputFocus()
        }
        phoneMode = target
        // 状态 / 媒体页激活时触摸板区域保留布局尺寸（指针坐标换算还要用），但不接收触摸。
        touchpadArea.visibility = if (target == PhoneMode.TOUCHPAD) View.VISIBLE else View.INVISIBLE
        statusPanel?.visibility = if (target == PhoneMode.STATUS) View.VISIBLE else View.GONE
        mediaPanel?.visibility = if (target == PhoneMode.MEDIA) View.VISIBLE else View.GONE
        statusPanel?.setActive(target == PhoneMode.STATUS)
        mediaPanel?.setActive(target == PhoneMode.MEDIA)
        if (target == PhoneMode.STATUS) statusPanel?.refreshNow()
        if (target == PhoneMode.TOUCHPAD) updateStatusVisibility()
        updateModeRailHighlight()
        setDimmed(false)
    }

    /** 有外接屏（presentation 在）才显示模式图标栏；没有就隐藏并强制回触摸板页。 */
    private fun updateModeRail() {
        val host = modeRailHost ?: return
        val show = presentation != null
        if (!show && phoneMode != PhoneMode.TOUCHPAD) setPhoneMode(PhoneMode.TOUCHPAD)
        host.visibility = if (show) View.VISIBLE else View.GONE
        if (show) layoutModeRail()
        updateModeRailHighlight()
    }

    /**
     * Flip5 外屏是文件夹形异形屏（官方分辨率 720×748 / 748×720 @320dpi，约 360×374dp）：
     * 主显示区约 360×339dp，剩下一条约 35dp 的边条，其中左下角是单独突出的小屏，
     * 摄像头挖孔占掉其余部分。优先用 DisplayCutout 挖孔矩形反推突出区；检测不到时按
     * Flip5 实测尺寸兜底：左下角 180dp × 35dp。返回 null 表示不在外屏（内屏 / 其他机型）。
     */
    private fun coverTabFrom(rects: List<Rect>?, w: Int, h: Int): Rect? {
        if (w <= 0 || h <= 0) return null
        if ((display?.displayId ?: Display.DEFAULT_DISPLAY) != COVER_DISPLAY_ID) return null
        val density = resources.displayMetrics.density
        val tol = (6 * density).toInt()
        var tab: Rect? = null
        val c = rects
            ?.filter { it.width() > 0 && it.height() > 0 }
            ?.maxByOrNull { it.width().toLong() * it.height() }
        if (c != null) {
            val touchesBottom = c.bottom >= h - tol
            val touchesTop = c.top <= tol
            val touchesLeft = c.left <= tol
            val touchesRight = c.right >= w - tol
            tab = when {
                // 挖孔在右下角 → 左下角横条突出区
                touchesBottom && touchesRight && c.left > w / 4 ->
                    Rect(0, c.top, c.left, h)
                // 挖孔在左下角 → 右下角横条突出区
                touchesBottom && touchesLeft && c.right < w * 3 / 4 ->
                    Rect(c.right, c.top, w, h)
                // 挖孔在左上角竖条 → 左下角竖条突出区
                touchesTop && touchesLeft && c.bottom < h * 3 / 4 ->
                    Rect(0, c.bottom, c.right, h)
                // 挖孔在右上角竖条 → 右下角竖条突出区
                touchesTop && touchesRight && c.bottom < h * 3 / 4 ->
                    Rect(c.left, c.bottom, w, h)
                else -> null
            }
        }
        if (tab == null) {
            // 折叠后三星可能把搬到外屏的任务放进兼容缩放沙箱：窗口逻辑尺寸
            // 1282×1234 @480dpi 再按 0.5833 缩到物理 748×720，且 inset 不报 cutout。
            // 按物理屏比例换算突出条：物理 748×720 里左下角是 Rect(0,654 - 379,720)。
            val mode = display?.mode
            val pw = mode?.physicalWidth ?: 748
            val ph = mode?.physicalHeight ?: 720
            val scale = w.toFloat() / pw
            val expectedH = ph * scale
            if (h >= expectedH - 2) {
                val tabW = (w * 379f / 748f).toInt()
                val tabH = (h * 66f / 720f).toInt()
                tab = Rect(0, h - tabH, minOf(w, tabW), h)
            } else {
                // 窗口没铺到底（底部突出条被系统切走）：按 180dp × 35dp 兜底
                val tabW = minOf(w, (180 * density).toInt())
                val tabH = minOf(h / 3, (35 * density).toInt())
                tab = Rect(0, h - tabH, tabW, h)
            }
        }
        return tab
    }

    private fun layoutModeRail() {
        val host = modeRailHost ?: return
        if (host.visibility != View.VISIBLE) return
        val w = root.width
        val h = root.height
        if (w == 0 || h == 0) return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val lp = host.layoutParams as FrameLayout.LayoutParams
        val rail = modeRail
        val cutout = root.rootWindowInsets?.displayCutout
        val tab = coverTabFrom(cutout?.boundingRects, w, h)
        if (tab != null) {
            // 外屏：图标栏塞进异形屏的突出条里，按突出条尺寸压缩按钮（突出条只有 35dp 高）
            val horizontal = tab.width() >= tab.height()
            val tabWdp = (tab.width() / density).toInt()
            val tabHdp = (tab.height() / density).toInt()
            val itemWdp: Int
            val itemHdp: Int
            if (horizontal) {
                itemWdp = minOf(38, tabWdp / 3 - 4).coerceAtLeast(26)
                itemHdp = minOf(34, tabHdp - 2).coerceAtLeast(24)
            } else {
                itemWdp = minOf(38, tabWdp - 4).coerceAtLeast(26)
                itemHdp = minOf(34, tabHdp / 3 - 2).coerceAtLeast(24)
            }
            val showLabel = itemHdp >= 28 && itemWdp >= 30
            val big = itemHdp >= 32 && itemWdp >= 34
            val iconDp = if (big) 19 else if (itemHdp >= 30) 18 else 15
            val labelSp = if (big) 8.5f else if (itemHdp >= 30) 8f else 7.5f
            rail?.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            rail?.setPadding(dp(1), dp(1), dp(1), dp(1))
            // 背景占满整块异形突出条，但每枚按钮留左右边距，三等分居中不顶到屏边。
            rail?.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            val gap = dp(8)
            for (item in modeItems.values) {
                item.root.layoutParams = if (horizontal) {
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        leftMargin = gap
                        rightMargin = gap
                    }
                } else {
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                        topMargin = gap
                        bottomMargin = gap
                    }
                }
                item.icon.layoutParams = LinearLayout.LayoutParams(dp(iconDp), dp(iconDp))
                item.label.visibility = if (showLabel) View.VISIBLE else View.GONE
                item.label.textSize = labelSp
            }
            lp.gravity = Gravity.TOP or Gravity.START
            lp.width = tab.width()
            lp.height = tab.height()
            lp.leftMargin = tab.left
            lp.topMargin = tab.top
            lp.bottomMargin = 0
        } else {
            // 内屏：左下角、底部按钮栏上方，分段胶囊样式
            rail?.orientation = LinearLayout.HORIZONTAL
            rail?.setPadding(dp(3), dp(3), dp(3), dp(3))
            rail?.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            for (item in modeItems.values) {
                item.root.layoutParams = LinearLayout.LayoutParams(dp(66), dp(44))
                item.icon.layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                item.label.visibility = View.VISIBLE
                item.label.textSize = 10f
            }
            lp.gravity = Gravity.BOTTOM or Gravity.START
            lp.width = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.leftMargin = dp(14) + (cutout?.safeInsetLeft ?: 0)
            lp.bottomMargin = dp(64)
            lp.topMargin = 0
        }
        host.layoutParams = lp
        Log.i(
            "ModeRail",
            "display=${display?.displayId} ${w}x$h density=$density cutout=${cutout?.boundingRects} " +
                "tab=$tab lp=gravity:${lp.gravity} l=${lp.leftMargin} t=${lp.topMargin} " +
                "b=${lp.bottomMargin} ${lp.width}x${lp.height}"
        )
    }

    private fun updateModeRailHighlight() {
        val selectedColor = 0xFF6FB3FF.toInt()
        val normalColor = 0xFFB9C2CE.toInt()
        for ((mode, item) in modeItems) {
            val selected = mode == phoneMode
            item.icon.setColorFilter(if (selected) selectedColor else normalColor)
            item.label.setTextColor(if (selected) selectedColor else normalColor)
            item.root.setBackgroundResource(if (selected) R.drawable.mode_item_active_bg else 0)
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

    /**
     * 0.0.4 原始键盘逻辑：keyCode + repeatCount + metaState 原样转发，不做字符改写、
     * 不维护修饰键状态、不排序。只在派发层先接住真实硬件键盘，避免隐藏输入框/输入法
     * 先把键吃掉（行为仍是 0.0.4 的 onKeyDown/onKeyUp）。
     */
    private fun isHardwareKeyEvent(event: KeyEvent): Boolean {
        if (event.deviceId < 0) return false
        if (!event.isFromSource(InputDevice.SOURCE_KEYBOARD)) return false
        return event.keyCode != KeyEvent.KEYCODE_UNKNOWN
    }

    /** 上一次物理按键按下的 keyCode / 时刻 / 是否已收到抬起，用于拦截重复 DOWN。 */
    private var lastHwDownCode = -1
    private var lastHwDownAt = 0L
    private var lastHwDownReleased = true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isHardwareKeyEvent(event)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val now = SystemClock.uptimeMillis()
                if (event.keyCode == lastHwDownCode && !lastHwDownReleased &&
                    now - lastHwDownAt in 0..25
                ) {
                    // 同一按键还没抬起又收到一次按下（输入链路抖动导致的重复事件）：
                    // 拦下并计入「按键丢包率」；正常连击（先抬起再按下）不受影响。
                    session?.controller?.recordDroppedKey()
                    Log.i("KbdPath", "drop duplicate down code=${event.keyCode} dt=${now - lastHwDownAt}")
                    return true
                }
                lastHwDownCode = event.keyCode
                lastHwDownAt = now
                lastHwDownReleased = false
            } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == lastHwDownCode) {
                lastHwDownReleased = true
            }
            Log.i(
                "KbdPath",
                "hw action=${event.action} code=${event.keyCode} meta=0x${Integer.toHexString(event.metaState)} " +
                    "rep=${event.repeatCount} dev=${event.deviceId} editFocus=${::keyboardInput.isInitialized && keyboardInput.hasFocus()}"
            )
            val handled = when (event.action) {
                KeyEvent.ACTION_DOWN -> handleHardwareKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> handleHardwareKeyUp(event.keyCode, event)
                else -> false
            }
            if (handled) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleHardwareKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
            return true
        }
        // Esc is the desktop-wide "leave fullscreen", like a browser's video player.
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0 &&
            desktop?.exitFullscreenFromKeyboard() == true
        ) {
            return true
        }
        val ctrl = session?.controller ?: return false
        // Alt+Tab: forward it to the remote-desktop apps (GT remote / GT remote TV /
        // UU remote ...); otherwise cycle our own desktop windows — the system Task
        // Switcher on the virtual display gets stuck there.
        if (keyCode == KeyEvent.KEYCODE_TAB && event.repeatCount == 0 &&
            (event.metaState and KeyEvent.META_ALT_ON) != 0 &&
            !isRemoteDesktopPkg(desktop?.frontPackage())
        ) {
            desktop?.cycleWindows()
            return true
        }
        ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, event.repeatCount, event.metaState)
        return true
    }

    private fun handleHardwareKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        val ctrl = session?.controller ?: return false
        ctrl.sendKeyEvent(KeyEvent.ACTION_UP, keyCode, 0, event.metaState)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (isHardwareKeyEvent(event)) handleHardwareKeyDown(keyCode, event)
        else super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isHardwareKeyEvent(event)) handleHardwareKeyUp(keyCode, event)
        else super.onKeyUp(keyCode, event)

    /** Apps that are remote-desktop clients: Alt+Tab belongs to them, not to us. */
    private fun isRemoteDesktopPkg(pkg: String?): Boolean {
        if (pkg == null) return false
        val p = pkg.lowercase()
        // GT远程 (com.greenteng.gtwall) / GT远程TV (same vendor) / UU远程
        // (com.netease.uuremote) and other remote-desktop clients.
        return p.contains("greenteng") || p.contains("gtwall") ||
            p.contains("uuremote") || p.contains("uu.remote") ||
            p.contains("remote") || p.contains("rdp") || p.contains("vnc") ||
            p.contains("parsec") || p.contains("teamviewer") || p.contains("sunlogin")
    }

    /**
     * Keys are forwarded as-is (0.0.4 的原生透传，不维护本地按键状态)；失焦时不补发
     * 伪造事件，避免与远程自己的按键状态打架。
     */
    private fun releaseAllKeys() {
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
        // 只有自己呼出的屏幕键盘才阻止调暗；虚拟屏其他输入框拉起、显示在手机屏上的
        // 系统输入法候选不能把屏幕永远钉亮。
        if (dim && keyboardVisible && imeStillVisible()) return
        // 任何点亮都重新开始 5 秒空闲计时：到点后 dimRunnable 会把屏幕调暗。
        if (!dim) armDimTimer()
        if (screenDimmed == dim) return
        screenDimmed = dim
        if (dim) litByIme = false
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
        // Remove any previous panel (releasing its remote modifiers) before a fresh
        // state: leftovers from a previous open must not leak into this one.
        dismissWinKeyboard()
        setDimmed(false)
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
        // The panel is a floating layer over the touchpad: consume every touch
        // inside its bounds (padding, row gaps, key margins). Without this a tap
        // that lands between keys fell through to the touchpad and became a mouse
        // click on the remote desktop while typing.
        panel.isClickable = true
        frame.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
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

        // Modifiers currently held DOWN on the remote, and the meta-state bits to
        // attach to key events for the active modifier set.
        val remoteMods = LinkedHashSet<Int>()
        fun modMeta(code: Int): Int = when (code) {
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
        fun activeModMeta(): Int {
            var m = 0
            for (c in activeMods()) m = m or modMeta(c)
            return m
        }

        /** Brings the remote's modifier state in line with the local UI state. */
        fun syncRemoteMods() {
            val ctrl = session?.controller ?: return
            val desired = activeMods()
            for (c in remoteMods.toList()) {
                if (!desired.contains(c)) {
                    remoteMods.remove(c)
                    ctrl.sendKeyEvent(KeyEvent.ACTION_UP, c, 0, activeModMeta())
                }
            }
            for (c in desired) {
                if (!remoteMods.contains(c)) {
                    remoteMods.add(c)
                    ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, c, 0, activeModMeta())
                }
            }
        }

        winKeyboardReleaseMods = {
            val ctrl = session?.controller
            for (c in remoteMods) ctrl?.sendKeyEvent(KeyEvent.ACTION_UP, c, 0, 0)
            remoteMods.clear()
        }

        fun sendKeyWithMods(codes: IntArray) {
            val ctrl = session?.controller ?: return
            // Held / armed modifiers must really be DOWN on the remote first.
            syncRemoteMods()
            if (codes.any { modMeta(it) != 0 }) {
                // A shortcut key carrying its own modifier (粘贴 = Ctrl+V).
                session?.sendKeyCombination(*codes)
            } else {
                val meta = activeModMeta()
                for (k in codes) {
                    ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, k, 0, meta)
                    ctrl.sendKeyEvent(KeyEvent.ACTION_UP, k, 0, meta)
                }
            }
            // One-shot (sticky) modifiers are consumed by this key.
            if (stickyMods.isNotEmpty()) {
                stickyMods.clear()
                updateModHighlights()
                syncRemoteMods()
            }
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
                    // Hold while the finger is down (multi-touch: hold Ctrl, tap C
                    // with another finger): the modifier goes DOWN on the remote at
                    // once and UP on release — a real held modifier, never a one-frame
                    // "Ctrl click". Quick tap = one-shot (stays down until the next
                    // key); double-tap = lock until tapped again.
                    modButtons[key.codes[0]] = b
                    val code = key.codes[0]
                    var downAt = 0L
                    b.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downAt = ev.eventTime
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showPreview(v, key.label)
                                if (lockedMods.contains(code)) {
                                    // Tapping a locked modifier unlocks it.
                                    lockedMods.remove(code)
                                    stickyMods.remove(code)
                                } else {
                                    heldMods.add(code)
                                }
                                syncRemoteMods()
                                updateModHighlights()
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                preview.visibility = View.GONE
                                if (heldMods.remove(code)) {
                                    if (ev.actionMasked == MotionEvent.ACTION_UP &&
                                        ev.eventTime - downAt < 900
                                    ) {
                                        val last = lastModTap[code] ?: 0L
                                        if (ev.eventTime - last < 400) {
                                            stickyMods.remove(code)
                                            lockedMods.add(code)
                                            lastModTap[code] = 0L
                                        } else {
                                            lastModTap[code] = ev.eventTime
                                            // One-shot: keep it held until the next key.
                                            stickyMods.add(code)
                                        }
                                    }
                                    syncRemoteMods()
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
                            if (!repeating || winKeyboardOverlay == null) {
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
                    onClick = { dismissWinKeyboard() }),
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

        // 面板做成同一个窗口里的最上层 View，不再用 Dialog。
        // Dialog 是另一个窗口：哪怕加 NOT_FOCUSABLE，指针在它上面时点击/悬停仍先落进
        // 那个窗口（鼠标划过面板时事件被面板吞掉、HUD 只剩个位数/s），还牵扯焦点和
        // 指针捕获。放进 root 后焦点/指针捕获都留在触摸板窗口，面板只吃自己那块区域的
        // 触摸，其余区域照样落到触摸板上。
        frame.isClickable = false
        root.addView(
            frame,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        winKeyboardOverlay = frame
    }

    /** 关闭屏幕键盘面板，并松开面板上还按着的修饰键。 */
    private fun dismissWinKeyboard() {
        // Release anything still held down on the remote first.
        winKeyboardReleaseMods?.invoke()
        winKeyboardReleaseMods = null
        val v = winKeyboardOverlay ?: return
        winKeyboardOverlay = null
        root.removeView(v)
        heldMods.clear()
        stickyMods.clear()
        lockedMods.clear()
        updateModHighlights()
        if (!keyboardVisible) setDimmed(true)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
    }

    override fun onResume() {
        super.onResume()
        Log.i("FocusDiag", "resume focus=${hasWindowFocus()}")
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
            // 合盖/展开换屏：清掉上一块屏的调暗状态并按新屏重新计时；内屏与外屏
            // 使用完全相同的明暗逻辑（触摸点亮、5 秒空闲调暗）。
            if (screenDimmed) {
                screenDimmed = false
                litByIme = false
                val attrs = window.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attrs
            }
            armDimTimer()
        }
        refreshPresentation()
        // 折叠 / 展开可能重建过 Surface 或换过 Activity 实例：确认当前 Presentation
        // 的 surface 还挂在虚拟屏上（另一个实例可能中途接管过输出 surface）。
        if (presentation != null && presentationSurfaceReady) {
            presentationSurfaceGiven = false
            offerSurface()
        }
        statusPanel?.onDisplayChanged()
        mediaPanel?.onDisplayChanged()
        root.post { layoutModeRail() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::root.isInitialized) root.post { refreshPresentation() }
    }

    override fun onDestroy() {
        cancelPresentationRetry()
        statusPanel?.setActive(false)
        mediaPanel?.setActive(false)
        root.removeCallbacks(pointerTicker)
        root.removeCallbacks(twoFingerHold)
        root.removeCallbacks(padLongPress)
        root.removeCallbacks(captureWatchdog)
        root.removeCallbacks(captureReclaim)
        root.removeCallbacks(captureRetry)
        root.removeCallbacks(captureReleaseIfHeld)
        root.removeCallbacks(dimRunnable)
        displayManager?.unregisterDisplayListener(displayListener)
        session?.let { if (it.keyActivityListener === keyActivityListener) it.keyActivityListener = null }
        desktop?.cancelPress()
        session?.controller?.let {
            if (it.rawMouseDesktop === rawMouseDesktop) it.rawMouseDesktop = null
        }
        dexShell?.stop()
        closePresentation()
        super.onDestroy()
    }

    override fun onPause() {
        Log.i("FocusDiag", "pause focus=${hasWindowFocus()} keyboard=${keyboardVisible}")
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
        Log.i("FocusDiag", "focus=$hasFocus editFocus=${::keyboardInput.isInitialized && keyboardInput.hasFocus()} capture=${::touchpadArea.isInitialized && touchpadArea.hasPointerCapture()}")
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
        statusPanel?.onDisplayChanged()
        mediaPanel?.onDisplayChanged()
        root.post { layoutModeRail() }
    }

    private fun hideSystemBars() {
        // Edge-to-edge only; the IME/inset listener pads the root manually.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 折叠后三星会把搬到外屏的旧任务放进「兼容缩放沙箱」（逻辑 1282×1234 @480dpi
        // 再缩到 748×720 物理屏），默认窗口会被切掉底部 66px 的异形突出条。
        // ALWAYS 让窗口铺进挖孔/底部条区域，突出条才画得到模式图标。
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // The touchpad is the whole screen: hide the navigation bar and give the
        // space to the pad (swipe up from the bottom edge to reveal it temporarily).
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
