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
                "屏幕默认黑屏省电；呼键盘时会自动亮。"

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
    private lateinit var speedButton: android.widget.TextView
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

    /** Keeps the shell's clock, hover state and drag preview fresh. */
    private val desktopTicker = object : Runnable {
        override fun run() {
            invalidateChrome()
            root.postDelayed(this, 120)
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
            toggleKeyboardAndDim()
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

    /** Fixed-rate pointer flusher: mouse motion is emitted evenly, not per event. */
    private val pointerTicker = object : Runnable {
        override fun run() {
            val s = session
            val ctrl = s?.controller
            if (s != null && ctrl != null && s.videoWidth > 0) {
                ctrl.flushPointer(s.videoWidth, s.videoHeight)
                showCursorAt(ctrl.cursorX(), ctrl.cursorY())
                showPhoneCursorAt(ctrl.cursorX(), ctrl.cursorY())
                desktop?.updateHover(ctrl.cursorX().toFloat(), ctrl.cursorY().toFloat())
            }
            root.postDelayed(this, 8)
        }
    }

    // A physical mouse works naturally in landscape (the screen then matches the
    // video's orientation, so the system pointer never runs out of travel). The
    // portrait layout is designed for touchpad + phone IME. Mouse plugged in ->
    // landscape; mouse removed -> portrait.
    private fun hasPhysicalMouse(): Boolean {
        val im = getSystemService(android.hardware.input.InputManager::class.java) ?: return false
        return im.inputDeviceIds.any { id ->
            val d = im.getInputDevice(id) ?: return@any false
            // Only external (USB / Bluetooth) mice. The built-in sec_touchpad
            // I2C device also advertises a MOUSE source but is not a user mouse.
            !d.isVirtual && d.isExternal &&
                (d.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
        }
    }

    private fun applyMouseOrientation() {
        val target = if (hasPhysicalMouse()) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != target) requestedOrientation = target
    }

    private val inputDeviceListener = object : android.hardware.input.InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = applyMouseOrientation()
        override fun onInputDeviceRemoved(deviceId: Int) = applyMouseOrientation()
        override fun onInputDeviceChanged(deviceId: Int) = applyMouseOrientation()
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

    private var mouseCaptured = false

    /** Physical mouse buttons: full event forwarding (all buttons, drag, release). */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val down = ev.actionMasked == MotionEvent.ACTION_DOWN
            val ending = ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            // Only presses inside the touchpad area start a captured drag, but once
            // captured every move/up is forwarded regardless of where the pointer
            // goes — otherwise the remote button could stay pressed forever.
            if (down && !mouseCaptured) {
                mouseCaptured = isInTouchpadArea(ev) && !isInUiButton(ev)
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

    private fun isInTouchpadArea(ev: MotionEvent): Boolean {
        val rect = android.graphics.Rect()
        touchpadArea.getGlobalVisibleRect(rect)
        return rect.contains(ev.rawX.toInt(), ev.rawY.toInt())
    }

    private fun isInUiButton(ev: MotionEvent): Boolean {
        val rect = android.graphics.Rect()
        for (b in arrayOf<View>(closeButton, launchButton, speedButton, keyboardButton, hotkeyButton)) {
            b.getGlobalVisibleRect(rect)
            if (rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) return true
        }
        return false
    }

    /**
     * Draws our own cursor on the external display: virtual displays don't get a
     * system pointer icon, so without this the user can't see where input lands.
     */
    private fun showCursorAt(videoX: Int, videoY: Int) {
        val cv = cursorView ?: return
        val sv = presentationSurfaceView ?: return
        val s = session ?: return
        if (s.videoWidth == 0 || sv.width == 0 || sv.height == 0) return
        val px = videoX.toFloat() * sv.width / s.videoWidth
        val py = videoY.toFloat() * sv.height / s.videoHeight
        // Hotspot at the arrow tip (top-left of the drawable).
        cv.x = px - 2f * resources.displayMetrics.density
        cv.y = py - 2f * resources.displayMetrics.density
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
        surfaceView = findViewById(R.id.surfaceView)
        statusText = findViewById(R.id.viewerStatus)
        closeButton = findViewById(R.id.closeButton)
        launchButton = findViewById(R.id.launchButton)
        launchButton.setOnClickListener {
            // Bring the external-screen launcher to the front.
            session?.launchActivity("com.magicdex/.LauncherActivity")
        }
        speedButton = findViewById(R.id.speedButton)
        speedButton.setOnClickListener { showSpeedPicker() }
        keyboardButton = findViewById(R.id.keyboardButton)
        keyboardButton.setOnClickListener { toggleKeyboardAndDim() }
        hotkeyButton = findViewById(R.id.hotkeyButton)
        hotkeyButton.setOnClickListener { showWinKeyboard() }
        keyboardPanel = findViewById(R.id.keyboardPanel)
        mouseSens = Prefs.getMouseSensitivity(this)
        // The touchpad speed setting lives on the controller; apply it before any
        // pointer event so the first gesture already moves at the chosen speed.
        activeSession.controller?.pointerSensitivity = mouseSens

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

        // Mouse plugged in -> landscape; touchpad-only usage -> portrait.
        getSystemService(android.hardware.input.InputManager::class.java)
            ?.registerInputDeviceListener(
                inputDeviceListener, android.os.Handler(android.os.Looper.getMainLooper())
            )
        applyMouseOrientation()

        // The phone screen dims to black while in use (OLED pixels off); tapping
        // the keyboard button or the two-finger hold brings it back.
        root.postDelayed({ if (!keyboardVisible && winKeyboardDialog == null) setDimmed(true) }, 5_000)
        root.postDelayed(pointerTicker, 8)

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
        // above it. Also hide the panel and dim the screen once the IME is gone.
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
                session?.videoDecoder?.clearSurface(holder.surface)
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
                        if (!gestureMoved) toggleKeyboardAndDim()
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
                                // 桌面（应用列表）始终整屏铺满，App 以窗口浮在它上面。
                                activeSession.launchActivity(
                                    "com.magicdex/.LauncherActivity",
                                    fullscreen = true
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
        val cursorSize = (28 * pres.context.resources.displayMetrics.density).toInt()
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
                session?.videoDecoder?.clearSurface(holder.surface)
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
                        session?.videoDecoder?.setSurface(surfaceView.holder.surface)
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

    /** Hands the surface to the decoder once both exist. Idempotent. */
    private fun offerSurface() {
        val decoder = session?.videoDecoder ?: return
        val pres = presentation
        if (pres != null) {
            if (presentationSurfaceReady && !presentationSurfaceGiven) {
                presentationSurfaceView?.let { decoder.setSurface(it.holder.surface) }
                presentationSurfaceGiven = true
            }
        } else {
            if (surfaceReady && !surfaceGivenToDecoder) {
                decoder.setSurface(surfaceView.holder.surface)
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
        val ctrl = session?.controller ?: return super.onKeyDown(keyCode, event)
        ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, event.repeatCount, event.metaState)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        val ctrl = session?.controller ?: return super.onKeyUp(keyCode, event)
        ctrl.sendKeyEvent(KeyEvent.ACTION_UP, keyCode, 0, event.metaState)
        return true
    }

    private fun showSpeedPicker() {
        val values = arrayOf(0.2f, 0.35f, 0.5f, 0.75f, 1.0f)
        val labels = arrayOf("0.2（很慢）", "0.35（慢）", "0.5（默认）", "0.75（快）", "1.0（最快）")
        val dialog = AlertDialog.Builder(this)
            .setTitle("触摸板速度")
            .setItems(labels) { _, which ->
                mouseSens = values[which]
                Prefs.setMouseSensitivity(this, mouseSens)
                session?.controller?.pointerSensitivity = mouseSens
            }
            .create()
        pinToBottom(dialog)
        dialog.show()
    }

    private fun imeStillVisible(): Boolean {
        val insets = root.rootWindowInsets ?: return false
        return insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    private fun toggleKeyboardAndDim() {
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
        // the IME ourselves. Otherwise its "IME closed" listener dims the screen
        // ~300 ms later and blacks out the open dialog.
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
        getSystemService(android.hardware.input.InputManager::class.java)
            ?.unregisterInputDeviceListener(inputDeviceListener)
        root.removeCallbacks(pointerTicker)
        root.removeCallbacks(twoFingerHold)
        root.removeCallbacks(padLongPress)
        root.removeCallbacks(desktopTicker)
        displayManager?.unregisterDisplayListener(displayListener)
        dexShell?.stop()
        closePresentation()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Re-hide the navigation bar after returning from another window.
        if (hasFocus) hideSystemBars()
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
