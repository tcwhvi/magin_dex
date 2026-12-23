package com.magicdex

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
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
import com.magicdex.scrcpy.Controller
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Fullscreen view & laptop-grade touchpad controller for the MagicDex session.
 *
 * Refactored & optimized:
 * - Extracted [ExternalPresentationController] and [WinKeyboardOverlay]; removed ~280 lines
 *   of obsolete `CAPTURE_ENABLED = false` pointer-capture dead code.
 * - On-demand VSYNC [Choreographer] scheduling (`0 Hz` when pointer, kinetic fling, and
 *   chrome reveal/pulse animations are idle, replacing continuous 120 Hz polling).
 * - Touchpad **Tap-and-a-half** (`双击按住即拖`): tapping once and pressing + sliding
 *   within 360 ms immediately drags windows, window edges, or in-app sliders without
 *   waiting for the 800 ms stationary hold timer.
 * - Dimmed-screen wake tap guard + external cursor cyan pulse locator: touching the
 *   blacked-out OLED wakes the display and pulses the remote cursor location while
 *   allowing immediate gliding, without firing an accidental blind click on lift.
 * - Non-ASCII IME clipboard backup & restore with low-latency paste for local Android apps
 *   (120 ms) vs remote-desktop clients (650 ms).
 */
class ViewerActivity : AppCompatActivity() {

    companion object {
        private const val TOUCHPAD_HINT =
            "整屏都是触摸板：单指点按=单击，双指滑=惯性滚轮，双指长按=键盘。\n" +
                "移动窗口：在标题栏上双击按住即拖（或长按到震动再拖）。\n" +
                "应用内拖动（进度条/选区）：双击按住即拖（或长按到震动再拖）。\n" +
                "屏幕空闲自动黑屏省电；黑屏首触仅亮屏并闪烁定位光标，防盲点误触。"

        /** Touchpad stationary long-press before an armed press turns into a drag. */
        private const val PAD_LONG_PRESS_MS = 800L

        /** Finger travel (pad px, Euclidean) that disqualifies a stationary hold. */
        private const val PAD_HOLD_SLOP = 18f

        /** Max interval between tap-1 release and press-2 down for Tap-and-a-half drag. */
        private const val TAP_AND_HALF_WINDOW_MS = 360L

        /** Max pad distance between tap-1 and press-2 to qualify as Tap-and-a-half. */
        private const val TAP_AND_HALF_RADIUS_PX = 54f

        /** Slide threshold on press-2 that immediately engages Tap-and-a-half drag. */
        private const val TAP_AND_HALF_SLIDE_PX = 12f

        private const val CLIP_LABEL_MAGICDEX = "magicdex_ime"
    }

    private lateinit var root: FrameLayout
    private lateinit var touchpadArea: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var closeButton: ImageButton
    private lateinit var launchButton: TextView
    private lateinit var padSpeedButton: TextView
    private lateinit var mouseSpeedButton: TextView
    private lateinit var keyboardButton: TextView
    private lateinit var hotkeyButton: TextView
    private lateinit var keyboardPanel: LinearLayout
    private lateinit var keyboardInput: RawInputEditText

    private var dexShell: DexShell? = null
    private var desktop: DesktopController? = null
    private var desktopOverlay: DesktopOverlayView? = null
    private var phoneCursor: ImageView? = null
    private lateinit var extPresentation: ExternalPresentationController
    private lateinit var winKeyboard: WinKeyboardOverlay

    private var desktopGesture = false
    private var shellStarted = false
    private var ownDisplayId = -1

    private val uiHandler = Handler(Looper.getMainLooper())

    private fun invalidateChrome() {
        desktopOverlay?.postInvalidate()
        if (::extPresentation.isInitialized) {
            extPresentation.invalidateOverlay()
        }
    }

    private val rawMouseDesktop = object : Controller.RawMouseDesktop {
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

    private val desktopScrollInterceptor: (Float, Float, Float) -> Boolean = { vx, vy, vScroll ->
        val handled = desktop?.handleDesktopScroll(vx, vy, vScroll) == true
        if (handled) invalidateChrome()
        handled
    }

    private fun bindControllerCallbacks() {
        val ctrl = session?.controller ?: return
        ctrl.rawMouseDesktop = if (desktop != null) rawMouseDesktop else null
        ctrl.onDesktopScroll = if (desktop != null) desktopScrollInterceptor else null
        ctrl.desktopInterceptsScroll = desktop?.isDrawerOpen() == true
        ctrl.onPointerDirty = { requestPointerTick() }
    }

    private val IDLE_DIM_MS = 5_000L
    private val PAGE_IDLE_DIM_MS = 30_000L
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

    private val dimRunnable = Runnable {
        if (keyboardVisible || (::winKeyboard.isInitialized && winKeyboard.isShowing)) return@Runnable
        setDimmed(true)
    }

    private fun idleDimMs(): Long = when (phoneMode) {
        PhoneMode.TOUCHPAD -> IDLE_DIM_MS
        PhoneMode.STATUS, PhoneMode.MEDIA -> PAGE_IDLE_DIM_MS
    }

    private fun armDimTimer() {
        if (!::root.isInitialized) return
        root.removeCallbacks(dimRunnable)
        val ms = idleDimMs()
        if (ms > 0) root.postDelayed(dimRunnable, ms)
    }

    private val mouseFocusRestore = Runnable { session?.controller?.restoreInputFocus() }

    private var systemImeShown = false
    private var litByIme = false

    private val keyActivityListener: () -> Unit = {
        if (keyboardVisible) {
            // Own IME panel manages screen brightness directly.
        } else if (systemImeShown) {
            litByIme = true
            if (screenDimmed) setDimmed(false) else armDimTimer()
        } else if (litByIme && !screenDimmed) {
            armDimTimer()
        }
    }

    private var surfaceReady = false
    private var surfaceGivenToDecoder = false

    private val session: ScrcpySession?
        get() = ScrcpySession.current

    private var mouseSens = 0.5f
    private var mouseSpeed = 1.0f
    private var screenDimmed = false
    private var keyboardVisible = false

    /** Set when the current finger touch woke a dimmed OLED; suppresses blind tap-to-click. */
    private var wokeFromDimTouch = false
    private var padWakeSuppressClick = false

    // Tap-and-a-half (double-tap-hold-to-drag) state.
    private var lastSingleTapUpAt = 0L
    private var lastSingleTapX = 0f
    private var lastSingleTapY = 0f
    private var pressDownTime = 0L
    private var tapAndHalfArmed = false
    private var tapAndHalfEngaged = false

    private var maxPointers = 0
    private var gestureMoved = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var launcherAutoShown = false
    private var padHoldFired = false
    private var padPressArmed = false
    private var contentPressArmed = false
    private var pressTraveled = false

    private val twoFingerHold = Runnable {
        if (maxPointers == 2 && !gestureMoved) {
            padHoldFired = true
            toggleKeyboard()
        }
    }

    private val padLongPress = Runnable {
        if (pressTraveled || padWakeSuppressClick) {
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
    private var desktopFocusWanted: Boolean? = null

    private fun syncDesktopWindowFocus() {
        val launcher = LauncherActivity.instance ?: return
        val want = desktop?.frontPackage() == null
        if (desktopFocusWanted != want) {
            desktopFocusWanted = want
            launcher.setDesktopFocusable(want)
        }
    }

    // -- On-demand VSYNC Choreographer (0 Hz when idle) -----------------------------

    private var vsyncScheduled = false
    private var pointerActiveUntilMs = 0L

    private val vsyncFrameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        vsyncScheduled = false
        if (isFinishing || isDestroyed) return@FrameCallback

        val nowMs = frameTimeNanos / 1_000_000L
        val s = session
        val ctrl = s?.controller
        ctrl?.acknowledgeFrameTick()

        var flinging = false
        if (s != null && ctrl != null && s.videoWidth > 0) {
            ctrl.flushPointer(s.videoWidth, s.videoHeight)
            flinging = ctrl.tickFling(nowMs, s.videoWidth, s.videoHeight)
            val cx = ctrl.cursorX()
            val cy = ctrl.cursorY()
            if (cx != tickCursorX || cy != tickCursorY) {
                tickCursorX = cx
                tickCursorY = cy
                pointerActiveUntilMs = nowMs + 180L
                syncDesktopWindowFocus()
                if (desktop?.updateHover(cx.toFloat(), cy.toFloat()) == true) {
                    invalidateChrome()
                }
                showCursorAt(cx, cy)
                showPhoneCursorAt(cx, cy)
            }
        }

        val desk = desktop
        if (desk != null && desk.tickTimers(nowMs)) {
            invalidateChrome()
        }

        val keepRunning = flinging ||
            (nowMs < pointerActiveUntilMs) ||
            (ctrl?.hasPendingWork() == true) ||
            (desk?.hasActiveTimers(nowMs) == true)
        if (keepRunning) {
            scheduleNextVsync()
        }
    }

    private fun scheduleNextVsync() {
        if (vsyncScheduled || isFinishing || isDestroyed) return
        vsyncScheduled = true
        Choreographer.getInstance().postFrameCallback(vsyncFrameCallback)
    }

    /** Thread-safe on-demand VSYNC trigger called whenever pointer/fling/timer state becomes dirty. */
    private fun requestPointerTick() {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            scheduleNextVsync()
        } else {
            uiHandler.post { scheduleNextVsync() }
        }
    }

    /** Forces cursor views to re-sync visibility/position after Presentation or layout rebuilds. */
    private fun forceCursorRefresh() {
        tickCursorX = Int.MIN_VALUE
        tickCursorY = Int.MIN_VALUE
        val s = session
        val ctrl = s?.controller
        if (s != null && ctrl != null && s.videoWidth > 0) {
            val cx = ctrl.cursorX()
            val cy = ctrl.cursorY()
            showCursorAt(cx, cy)
            showPhoneCursorAt(cx, cy)
            tickCursorX = cx
            tickCursorY = cy
        }
        requestPointerTick()
    }

    private fun toTouchpadSpace(event: MotionEvent) {
        val loc = IntArray(2)
        touchpadArea.getLocationOnScreen(loc)
        event.offsetLocation(
            event.rawX - event.x - loc[0],
            event.rawY - event.y - loc[1]
        )
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            if (session?.rawMouseActive == true) return true
            val s = session
            if (s != null && s.videoWidth > 0) {
                val ctrl = s.controller
                if (ctrl != null) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER -> {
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
                            requestPointerTick()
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

    private var mouseCaptured = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE) && session?.rawMouseActive == true) {
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            !ev.isFromSource(InputDevice.SOURCE_MOUSE)
        ) {
            val wasDimmed = screenDimmed
            litByIme = false
            setDimmed(false)
            armDimTimer()
            if (wasDimmed && phoneMode == PhoneMode.TOUCHPAD) {
                wokeFromDimTouch = true
                val s = session
                val ctrl = s?.controller
                if (s != null && ctrl != null && s.videoWidth > 0) {
                    ctrl.ensureCursor(s.videoWidth, s.videoHeight)
                    showCursorAt(ctrl.cursorX(), ctrl.cursorY())
                    showPhoneCursorAt(ctrl.cursorX(), ctrl.cursorY())
                }
                desktop?.triggerCursorPulse()
                if (::extPresentation.isInitialized) extPresentation.pulseCursor()
                invalidateChrome()
                requestPointerTick()
            } else {
                wokeFromDimTouch = false
            }
        }
        if (!ev.isFromSource(InputDevice.SOURCE_MOUSE) &&
            (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL)
        ) {
            wokeFromDimTouch = false
            armDimTimer()
            session?.controller?.restoreInputFocus()
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val down = ev.actionMasked == MotionEvent.ACTION_DOWN
            val ending = ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            if (down && !mouseCaptured) {
                mouseCaptured = true
            }
            if (mouseCaptured) {
                val s = session
                val ctrl = s?.controller
                if (s != null && ctrl != null && s.videoWidth > 0 && touchpadArea.width > 0) {
                    ctrl.pointerSensitivity = mouseSens
                    toTouchpadSpace(ev)
                    if (down) {
                        ctrl.ensureCursor(s.videoWidth, s.videoHeight)
                        ctrl.mouseEnterReset(ev)
                        desktopGesture = desktop?.press(
                            ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat(), padMode = false
                        ) != DesktopController.PressResult.NONE
                    }
                    if (desktopGesture) {
                        ctrl.mouseMoveOnly(
                            ev, touchpadArea.width, touchpadArea.height,
                            s.videoWidth, s.videoHeight
                        )
                        if (desktop?.drag(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat()) == false) {
                            desktopGesture = false
                        }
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
                    requestPointerTick()
                }
                if (ending) {
                    mouseCaptured = false
                    session?.controller?.restoreInputFocus()
                }
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showCursorAt(videoX: Int, videoY: Int) {
        if (!::extPresentation.isInitialized) return
        extPresentation.showCursorAt(videoX, videoY, desktop?.resizeCursorMask() ?: 0)
    }

    private fun showPhoneCursorAt(videoX: Int, videoY: Int) {
        val cv = phoneCursor ?: return
        val s = session ?: return
        if ((::extPresentation.isInitialized && extPresentation.isPresenting) || s.videoWidth == 0) {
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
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
        root.clipToPadding = false
        touchpadArea = findViewById(R.id.touchpadArea)
        touchpadArea.isFocusable = true
        touchpadArea.isFocusableInTouchMode = true

        surfaceView = findViewById(R.id.surfaceView)
        statusText = findViewById(R.id.viewerStatus)
        closeButton = findViewById(R.id.closeButton)
        launchButton = findViewById(R.id.launchButton)
        launchButton.setOnClickListener {
            session?.launchActivity("com.magicdex/.LauncherActivity")
        }
        padSpeedButton = findViewById(R.id.padSpeedButton)
        padSpeedButton.setOnClickListener { showPadSpeedPicker() }
        mouseSpeedButton = findViewById(R.id.mouseSpeedButton)
        mouseSpeedButton.setOnClickListener { showMouseSpeedPicker() }
        keyboardButton = findViewById(R.id.keyboardButton)
        keyboardButton.setOnClickListener { toggleKeyboard() }
        hotkeyButton = findViewById(R.id.hotkeyButton)
        hotkeyButton.setOnClickListener { openWinKeyboard() }
        keyboardPanel = findViewById(R.id.keyboardPanel)

        winKeyboard = WinKeyboardOverlay(
            context = this,
            root = root,
            sessionProvider = { session },
            onEscFullscreen = {
                val exited = desktop?.exitFullscreenFromKeyboard() == true
                if (exited) invalidateChrome()
                exited
            },
            onVisibilityChanged = { showing ->
                if (showing) {
                    setDimmed(false)
                } else if (!keyboardVisible) {
                    setDimmed(true)
                }
            }
        )

        extPresentation = ExternalPresentationController(
            activity = this,
            rootProvider = { if (::root.isInitialized) root else null },
            sessionProvider = { session },
            desktopProvider = { desktop },
            coverDisplayId = COVER_DISPLAY_ID,
            onTargetActivated = {
                surfaceView.visibility = View.GONE
                desktopOverlay?.visibility = View.GONE
                statusText.visibility = View.VISIBLE
                statusText.text = TOUCHPAD_HINT
            },
            onFallbackToPhone = { showVideoOnPhone() },
            onModeRailSync = { updateModeRail() },
            onOfferSurface = { offerSurface() },
        ).apply {
            onPresentationChanged = { forceCursorRefresh() }
        }

        mouseSens = Prefs.getMouseSensitivity(this)
        activeSession.controller?.pointerSensitivity = mouseSens
        mouseSpeed = Prefs.getMouseSpeed(this).coerceIn(0.25f, 1.2f)
        activeSession.controller?.mouseSpeed = mouseSpeed

        desktopOverlay = findViewById(R.id.desktopOverlay)
        phoneCursor = findViewById(R.id.phoneCursor)
        if (activeSession.isWindowed) {
            val shell = DexShell(this, activeSession)
            val shellController = DesktopController(this, shell)
            shellController.onNavBack = {
                session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
            }
            shellController.onDrawerOpenChanged = { open ->
                session?.controller?.desktopInterceptsScroll = open
                invalidateChrome()
            }
            shellController.onChromeDirty = {
                invalidateChrome()
                requestPointerTick()
            }
            dexShell = shell
            desktop = shellController
            desktopOverlay?.apply {
                controller = shellController
                cursorProvider = { session?.controller?.cursorPair() }
                drawSoftwareCursor = false
            }
            shell.addListener {
                invalidateChrome()
                if (::root.isInitialized) root.post { syncDesktopWindowFocus() }
            }
        } else {
            desktopOverlay?.visibility = View.GONE
        }
        bindControllerCallbacks()
        setupPhoneModes()

        armDimTimer()
        activeSession.keyActivityListener = keyActivityListener
        requestPointerTick()

        keyboardInput = findViewById(R.id.keyboardInput)
        findViewById<TextView>(R.id.enterButton).setOnClickListener {
            session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
        }
        keyboardInput.onCommitText = { text ->
            keyboardInput.text?.clear()
            pendingImeText.append(text)
            val delayMs = if (isRemoteDesktopPkg(desktop?.frontPackage())) 550L else 220L
            schedulePaste(delayMs)
        }
        keyboardInput.onImeKey = { keyCode ->
            val ctrl = session?.controller
            when (keyCode) {
                KeyEvent.KEYCODE_DEL -> ctrl?.sendKeyPress(KeyEvent.KEYCODE_DEL)
                KeyEvent.KEYCODE_ENTER -> ctrl?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            }
        }
        keyboardInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val ed = s ?: return
                if (ed.isEmpty()) return
                schedulePaste(1_000L)
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        keyboardInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                root.removeCallbacks(pasteDebounce)
                sendPasteThenEnter()
                true
            } else {
                false
            }
        }

        root.setOnApplyWindowInsetsListener { _, insets ->
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val tab = coverTabFrom(
                insets.displayCutout?.boundingRects, root.width, root.height
            )
            val tabBottom = tab?.height() ?: 0
            root.setPadding(0, 0, bars.right, maxOf(imeInsets.bottom, bars.bottom, tabBottom))
            statusPanel?.setTopInset(bars.top)
            mediaPanel?.setTopInset(bars.top)
            root.post { layoutModeRail() }
            val imeShown = insets.isVisible(WindowInsetsCompat.Type.ime())
            systemImeShown = imeShown
            if (imeShown) {
                litByIme = true
                setDimmed(false)
            }
            if (!imeShown && keyboardVisible) {
                root.postDelayed({
                    if (keyboardVisible && !winKeyboard.isShowing && !imeStillVisible()) {
                        keyboardPanel.visibility = View.GONE
                        keyboardVisible = false
                        keyboardInput.clearFocus()
                        setDimmed(true)
                    }
                }, 300)
            }
            insets
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                surfaceGivenToDecoder = false
                val s0 = session
                if (s0 != null && s0.videoWidth > 0) {
                    holder.setFixedSize(s0.videoWidth, s0.videoHeight)
                }
                offerSurface()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                surfaceGivenToDecoder = false
                session?.clearOutputSurface(holder.surface)
            }
        })

        touchpadArea.setOnTouchListener { _, event ->
            handleTouchpadTouch(event)
        }

        makeCloseButtonDraggable()
        extPresentation.start()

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
                        if (!extPresentation.isPresenting) {
                            statusText.visibility = View.VISIBLE
                            statusText.text = state.message
                        }
                    }
                    is ScrcpySession.State.Running -> {
                        applyAspectRatio(state.videoWidth, state.videoHeight)
                        if (state.videoWidth > 0) {
                            if (surfaceReady) {
                                surfaceView.holder.setFixedSize(state.videoWidth, state.videoHeight)
                            }
                            extPresentation.setFixedVideoSize(state.videoWidth, state.videoHeight)
                        }
                        offerSurface()
                        updateStatusVisibility()
                        if (!shellStarted && state.displayId >= 0) {
                            shellStarted = true
                            dexShell?.start(state.displayId)
                        }
                        session?.controller?.pointerSensitivity = mouseSens
                        session?.controller?.mouseSpeed = mouseSpeed
                        bindControllerCallbacks()
                        requestPointerTick()

                        if (!launcherAutoShown && state.displayId >= 0) {
                            launcherAutoShown = true
                            val onDefault = (display?.displayId ?: Display.DEFAULT_DISPLAY) ==
                                Display.DEFAULT_DISPLAY
                            if (onDefault) {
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

    private fun handleTouchpadTouch(event: MotionEvent): Boolean {
        if (phoneMode != PhoneMode.TOUCHPAD) return false
        val s = session ?: return false
        if (s.videoWidth == 0 || touchpadArea.width == 0) return false
        val ctrl = s.controller ?: return false

        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            maxPointers = 1
            gestureMoved = false
            gestureStartX = event.x
            gestureStartY = event.y
            pressDownTime = event.eventTime
            padHoldFired = false
            pressTraveled = false
            tapAndHalfEngaged = false
            padWakeSuppressClick = wokeFromDimTouch
            wokeFromDimTouch = false

            winKeyboard.clearStickyMods()

            val dtPrev = event.eventTime - lastSingleTapUpAt
            val distPrev = hypot(event.x - lastSingleTapX, event.y - lastSingleTapY)
            tapAndHalfArmed = !padWakeSuppressClick &&
                dtPrev in 1L..TAP_AND_HALF_WINDOW_MS &&
                distPrev <= TAP_AND_HALF_RADIUS_PX
        } else {
            maxPointers = maxOf(maxPointers, event.pointerCount)
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                root.removeCallbacks(padLongPress)
                contentPressArmed = false
                tapAndHalfArmed = false
                if (event.pointerCount == 2) {
                    root.postDelayed(twoFingerHold, 600)
                }
            }
        }

        // Dimmed-screen wake guard: glide pointer or scroll immediately, but never blind-click.
        if (padWakeSuppressClick) {
            ctrl.forwardTouchpadEvent(
                event, touchpadArea.width, touchpadArea.height,
                s.videoWidth, s.videoHeight, suppressClick = true
            )
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                root.removeCallbacks(twoFingerHold)
                root.removeCallbacks(padLongPress)
                padWakeSuppressClick = false
            }
            showCursorAt(ctrl.cursorX(), ctrl.cursorY())
            requestPointerTick()
            return true
        }

        var swallowed = false
        if (action == MotionEvent.ACTION_DOWN && !desktopGesture) {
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
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    ctrl.forwardTouchpadEvent(
                        event, touchpadArea.width, touchpadArea.height,
                        s.videoWidth, s.videoHeight, suppressClick = true
                    )
                    if (padPressArmed) {
                        root.postDelayed(padLongPress, PAD_LONG_PRESS_MS)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    root.removeCallbacks(padLongPress)
                    padPressArmed = false
                    tapAndHalfArmed = false
                    desktop?.cancelPress()
                    desktopGesture = false
                    invalidateChrome()
                    swallowed = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val travel = hypot(event.x - gestureStartX, event.y - gestureStartY)
                    // Tap-and-a-half instant window move / edge resize without 800 ms delay!
                    if (tapAndHalfArmed && padPressArmed && maxPointers == 1 &&
                        travel >= TAP_AND_HALF_SLIDE_PX
                    ) {
                        tapAndHalfArmed = false
                        tapAndHalfEngaged = true
                        lastSingleTapUpAt = 0L
                        root.removeCallbacks(padLongPress)
                        if (desktop?.beginPadDrag(
                                ctrl.cursorX().toFloat(),
                                ctrl.cursorY().toFloat()
                            ) == true
                        ) {
                            padPressArmed = false
                            touchpadArea.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            invalidateChrome()
                        }
                    }
                    if (travel > PAD_HOLD_SLOP) pressTraveled = true
                    if (!pressTraveled || !padPressArmed) {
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
                        cancelled = action == MotionEvent.ACTION_CANCEL
                    ) == true
                    if (clickThrough && action == MotionEvent.ACTION_UP) {
                        ctrl.forwardTouchpadEvent(
                            event, touchpadArea.width, touchpadArea.height,
                            s.videoWidth, s.videoHeight
                        )
                    }
                    recordSingleTapCandidate(event, action)
                    desktopGesture = false
                    invalidateChrome()
                }
            }
        }
        if (swallowed) {
            requestPointerTick()
            return true
        }

        if (action == MotionEvent.ACTION_DOWN) {
            contentPressArmed = !desktopGesture
            root.removeCallbacks(padLongPress)
            if (contentPressArmed) root.postDelayed(padLongPress, PAD_LONG_PRESS_MS)
        } else if (action == MotionEvent.ACTION_MOVE && !desktopGesture) {
            val travel = hypot(event.x - gestureStartX, event.y - gestureStartY)
            // Tap-and-a-half instant in-app drag (sliders, text selection, seekbars)!
            if (tapAndHalfArmed && contentPressArmed && maxPointers == 1 &&
                travel >= TAP_AND_HALF_SLIDE_PX
            ) {
                tapAndHalfArmed = false
                tapAndHalfEngaged = true
                contentPressArmed = false
                lastSingleTapUpAt = 0L
                root.removeCallbacks(padLongPress)
                if (ctrl.beginAppDrag(s.videoWidth, s.videoHeight)) {
                    touchpadArea.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            if (travel > PAD_HOLD_SLOP) pressTraveled = true
            if (contentPressArmed && pressTraveled) {
                root.removeCallbacks(padLongPress)
                contentPressArmed = false
            }
        }

        if (maxPointers >= 3) {
            root.removeCallbacks(twoFingerHold)
            root.removeCallbacks(padLongPress)
            contentPressArmed = false
            tapAndHalfArmed = false
            when (action) {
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
            return true
        }

        if (padHoldFired) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                padHoldFired = false
            }
            return true
        }

        when (action) {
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

        val wasAppDragging = ctrl.isAppDragging()
        ctrl.forwardTouchpadEvent(
            event, touchpadArea.width, touchpadArea.height,
            s.videoWidth, s.videoHeight
        )

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            contentPressArmed = false
            if (!wasAppDragging) {
                recordSingleTapCandidate(event, action)
            } else {
                lastSingleTapUpAt = 0L
            }
        }
        showCursorAt(ctrl.cursorX(), ctrl.cursorY())
        requestPointerTick()
        return true
    }

    private fun recordSingleTapCandidate(event: MotionEvent, action: Int) {
        if (action == MotionEvent.ACTION_UP &&
            maxPointers == 1 &&
            !pressTraveled &&
            !tapAndHalfEngaged &&
            event.eventTime - pressDownTime <= 280L
        ) {
            if (tapAndHalfArmed) {
                // Second tap completed as a clean double-tap; don't chain a 3rd tap into drag.
                lastSingleTapUpAt = 0L
                tapAndHalfArmed = false
            } else {
                lastSingleTapUpAt = event.eventTime
                lastSingleTapX = event.x
                lastSingleTapY = event.y
            }
        } else {
            lastSingleTapUpAt = 0L
            tapAndHalfArmed = false
        }
    }

    private fun showVideoOnPhone() {
        surfaceView.visibility = View.VISIBLE
        desktopOverlay?.visibility = if (desktop != null) View.VISIBLE else View.GONE
        updateStatusVisibility()
        surfaceView.post {
            if (::extPresentation.isInitialized && extPresentation.isPresenting) return@post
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

    private fun updateStatusVisibility() {
        if (::extPresentation.isInitialized && extPresentation.isPresenting) {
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

    private fun setupPhoneModes() {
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

    private fun setPhoneMode(mode: PhoneMode) {
        val target = if (mode != PhoneMode.TOUCHPAD && !extPresentation.isPresenting) {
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
            tapAndHalfArmed = false
            if (keyboardVisible) toggleKeyboard()
            winKeyboard.dismiss()
            session?.controller?.restoreInputFocus()
        }
        phoneMode = target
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

    private fun updateModeRail() {
        val host = modeRailHost ?: return
        val show = ::extPresentation.isInitialized && extPresentation.isPresenting
        if (!show && phoneMode != PhoneMode.TOUCHPAD) setPhoneMode(PhoneMode.TOUCHPAD)
        host.visibility = if (show) View.VISIBLE else View.GONE
        if (show) layoutModeRail()
        updateModeRailHighlight()
    }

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
                touchesBottom && touchesRight && c.left > w / 4 ->
                    Rect(0, c.top, c.left, h)
                touchesBottom && touchesLeft && c.right < w * 3 / 4 ->
                    Rect(c.right, c.top, w, h)
                touchesTop && touchesLeft && c.bottom < h * 3 / 4 ->
                    Rect(0, c.bottom, c.right, h)
                touchesTop && touchesRight && c.bottom < h * 3 / 4 ->
                    Rect(c.left, c.bottom, w, h)
                else -> null
            }
        }
        if (tab == null) {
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

    private fun offerSurface() {
        val s = session ?: return
        if (::extPresentation.isInitialized && extPresentation.isPresenting) {
            if (extPresentation.surfaceReady && !extPresentation.surfaceGiven) {
                extPresentation.surface?.let {
                    s.setOutputSurface(it)
                    extPresentation.surfaceGiven = true
                }
            }
        } else if (surfaceReady && !surfaceGivenToDecoder) {
            s.setOutputSurface(surfaceView.holder.surface)
            surfaceGivenToDecoder = true
        }
    }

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
            params.gravity = Gravity.CENTER
            surfaceView.layoutParams = params
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeCloseButtonDraggable() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        val startDrag = Runnable {
            dragging = true
            closeButton.alpha = 0.9f
            closeButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

        closeButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = view.translationX
                    startTy = view.translationY
                    dragging = false
                    view.postDelayed(startDrag, 350)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        view.translationX = startTx + dx
                        view.translationY = startTy + dy
                    } else if (dx * dx + dy * dy > slop * slop) {
                        view.removeCallbacks(startDrag)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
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
                MotionEvent.ACTION_CANCEL -> {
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

    private fun pinToBottom(dialog: Dialog, heightFraction: Float? = null) {
        dialog.setOnShowListener {
            val w = dialog.window ?: return@setOnShowListener
            w.setGravity(Gravity.BOTTOM)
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

    // -- Hardware keyboard routing & desktop window shortcuts -----------------------

    private fun isHardwareKeyEvent(event: KeyEvent): Boolean {
        if (event.deviceId < 0) return false
        if (!event.isFromSource(InputDevice.SOURCE_KEYBOARD)) return false
        return event.keyCode != KeyEvent.KEYCODE_UNKNOWN
    }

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
                    session?.controller?.recordDroppedKey()
                    return true
                }
                lastHwDownCode = event.keyCode
                lastHwDownAt = now
                lastHwDownReleased = false
            } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == lastHwDownCode) {
                lastHwDownReleased = true
            }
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
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0 &&
            desktop?.exitFullscreenFromKeyboard() == true
        ) {
            invalidateChrome()
            return true
        }
        val ctrl = session?.controller ?: return false
        if (!isRemoteDesktopPkg(desktop?.frontPackage()) &&
            desktop?.handleDesktopKeyDown(keyCode, event) == true
        ) {
            invalidateChrome()
            requestPointerTick()
            return true
        }
        ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, event.repeatCount, event.metaState)
        return true
    }

    private fun handleHardwareKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        if (!isRemoteDesktopPkg(desktop?.frontPackage()) &&
            desktop?.handleDesktopKeyUp(keyCode, event) == true
        ) {
            invalidateChrome()
            return true
        }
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

    private fun isRemoteDesktopPkg(pkg: String?): Boolean {
        if (pkg == null) return false
        val p = pkg.lowercase()
        return p.contains("greenteng") || p.contains("gtwall") ||
            p.contains("uuremote") || p.contains("uu.remote") ||
            p.contains("remote") || p.contains("rdp") || p.contains("vnc") ||
            p.contains("parsec") || p.contains("teamviewer") || p.contains("sunlogin") ||
            p.contains("moonlight")
    }

    // -- Speed overlays -------------------------------------------------------------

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

        val scrim = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener { dismissSpeedOverlay() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEE1B2430.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }

        val titleView = TextView(this).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(6))
        }
        card.addView(titleView)

        values.forEachIndexed { i, value ->
            val selected = abs(value - current) < 0.001f
            val row = TextView(this).apply {
                text = if (selected) "${labels[i]}  ✓" else labels[i]
                setTextColor(if (selected) 0xFF6FB3FF.toInt() else 0xFFE9ECF1.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener {
                    onPick(value)
                    dismissSpeedOverlay()
                }
            }
            card.addView(row)
        }

        val cardLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(72)
        }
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

    // -- IME, Clipboard Backup/Restore & Win Keyboard -------------------------------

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
            winKeyboard.dismiss(notify = false)
            setDimmed(false)
            keyboardPanel.visibility = View.VISIBLE
            keyboardInput.requestFocus()
            keyboardInput.postDelayed({
                imm.showSoftInput(keyboardInput, InputMethodManager.SHOW_IMPLICIT)
            }, 120)
            keyboardVisible = true
        }
    }

    private fun openWinKeyboard() {
        root.removeCallbacks(pasteDebounce)
        runPaste()
        if (keyboardVisible) {
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(keyboardInput.windowToken, 0)
            keyboardPanel.visibility = View.GONE
            keyboardInput.clearFocus()
            keyboardVisible = false
        }
        winKeyboard.show()
    }

    private fun setDimmed(dim: Boolean) {
        if (dim && keyboardVisible && imeStillVisible()) return
        if (!dim) armDimTimer()
        if (screenDimmed == dim) return
        screenDimmed = dim
        if (dim) litByIme = false
        val attrs = window.attributes
        attrs.screenBrightness =
            if (dim) 0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
    }

    private val pendingImeText = StringBuilder()
    private val pasteDebounce = Runnable { runPaste() }
    private var composeRetries = 0

    private fun schedulePaste(delayMs: Long) {
        root.removeCallbacks(pasteDebounce)
        root.postDelayed(pasteDebounce, delayMs)
    }

    private fun runPaste() {
        val ed = keyboardInput.text
        val composing = ed != null && BaseInputConnection.getComposingSpanStart(ed) >= 0
        val raw = pendingImeText.toString() + (ed?.toString() ?: "")
        if (raw.isEmpty()) {
            composeRetries = 0
            return
        }
        if (composing && composeRetries < 8) {
            composeRetries++
            root.postDelayed(pasteDebounce, 350)
            return
        }
        composeRetries = 0
        pendingImeText.setLength(0)
        keyboardInput.setText("")
        if (raw.all { it.code < 128 }) {
            session?.controller?.injectText(raw)
            return
        }
        pasteNonAsciiWithClipboardRestore(raw, sendEnterAfter = false)
    }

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
            session?.controller?.injectText(raw)
            lifecycleScope.launch {
                delay(100)
                session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            }
            return
        }
        pasteNonAsciiWithClipboardRestore(raw, sendEnterAfter = true)
    }

    private val clipPasteGen = AtomicLong(0L)
    private var clipSavedBeforePaste: ClipData? = null

    /**
     * Puts non-ASCII IME text onto the clipboard, injects `Ctrl+V` (fast 120 ms delay
     * for local Android apps, 650 ms sync delay for remote-desktop clients), optionally
     * chains `Enter`, and restores or clears the user's original clipboard afterwards.
     * Uses a monotonic generation token so overlapping pastes never clobber newer text.
     */
    private fun pasteNonAsciiWithClipboardRestore(raw: String, sendEnterAfter: Boolean) {
        val isRemote = isRemoteDesktopPkg(desktop?.frontPackage())
        val gen = clipPasteGen.incrementAndGet()
        lifecycleScope.launch {
            val cm = try {
                getSystemService(ClipboardManager::class.java)
            } catch (_: Exception) {
                null
            }
            val prev = try {
                cm?.primaryClip
            } catch (_: Exception) {
                null
            }
            if (prev?.description?.label != CLIP_LABEL_MAGICDEX) {
                clipSavedBeforePaste = prev
            }
            try {
                cm?.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL_MAGICDEX, raw))
            } catch (_: Exception) {
            }

            delay(if (isRemote) 650L else 120L)
            session?.sendKeyCombination(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V)

            if (sendEnterAfter) {
                delay(130L)
                session?.controller?.sendKeyPress(KeyEvent.KEYCODE_ENTER)
            }

            delay(if (isRemote) 450L else 260L)
            if (clipPasteGen.get() == gen && cm != null) {
                val saved = clipSavedBeforePaste
                clipSavedBeforePaste = null
                try {
                    if (cm.primaryClip?.description?.label == CLIP_LABEL_MAGICDEX) {
                        if (saved != null) {
                            cm.setPrimaryClip(saved)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cm.clearPrimaryClip()
                        } else {
                            cm.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (session == null) {
            finish()
            return
        }
        val myDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        if (myDisplayId != ownDisplayId) {
            ownDisplayId = myDisplayId
            extPresentation.close()
            if (screenDimmed) {
                screenDimmed = false
                litByIme = false
                val attrs = window.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attrs
            }
            armDimTimer()
        }
        extPresentation.refresh()
        if (extPresentation.isPresenting && extPresentation.surfaceReady) {
            extPresentation.surfaceGiven = false
            offerSurface()
        }
        statusPanel?.onDisplayChanged()
        mediaPanel?.onDisplayChanged()
        root.post { layoutModeRail() }
        forceCursorRefresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::root.isInitialized) root.post { extPresentation.refresh() }
    }

    override fun onDestroy() {
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(vsyncFrameCallback)
            vsyncScheduled = false
        }
        statusPanel?.setActive(false)
        mediaPanel?.setActive(false)
        if (::root.isInitialized) {
            root.removeCallbacks(twoFingerHold)
            root.removeCallbacks(padLongPress)
            root.removeCallbacks(dimRunnable)
            root.removeCallbacks(pasteDebounce)
            root.removeCallbacks(mouseFocusRestore)
        }
        if (::winKeyboard.isInitialized) {
            winKeyboard.dismiss(notify = false)
        }
        if (::extPresentation.isInitialized) {
            extPresentation.stop()
        }
        session?.let {
            if (it.keyActivityListener === keyActivityListener) it.keyActivityListener = null
        }
        session?.controller?.let { ctrl ->
            if (ctrl.rawMouseDesktop === rawMouseDesktop) ctrl.rawMouseDesktop = null
            if (ctrl.onDesktopScroll === desktopScrollInterceptor) ctrl.onDesktopScroll = null
            ctrl.desktopInterceptsScroll = false
            ctrl.onPointerDirty = null
        }
        desktop?.cancelPress()
        desktop?.dispose()
        dexShell?.stop()
        super.onDestroy()
    }

    override fun onPause() {
        dismissSpeedOverlay()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        } else {
            desktopGesture = false
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        session?.controller?.resetMouseReference()
        extPresentation.close()
        extPresentation.refresh()
        statusPanel?.onDisplayChanged()
        mediaPanel?.onDisplayChanged()
        root.post {
            layoutModeRail()
            forceCursorRefresh()
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
