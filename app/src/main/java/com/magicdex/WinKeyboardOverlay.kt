package com.magicdex

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.magicdex.scrcpy.ScrcpySession

/**
 * In-window on-screen Windows keyboard overlay (extracted from [ViewerActivity]).
 *
 * Mounted directly inside `viewerRoot` rather than as a `Dialog` so window focus and
 * mouse events are never stolen from the touchpad/virtual display. Supports multi-touch
 * held modifiers, single-tap one-shot sticky modifiers, double-tap locked modifiers,
 * swipe-up numbers/punctuation, Gboard-style key preview, and Backspace key repeat.
 */
class WinKeyboardOverlay(
    private val context: Context,
    private val root: FrameLayout,
    private val sessionProvider: () -> ScrcpySession?,
    private val onEscFullscreen: () -> Boolean,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    private var overlayView: View? = null
    private var releaseRemoteMods: (() -> Unit)? = null

    private val stickyMods = mutableSetOf<Int>()
    private val heldMods = mutableSetOf<Int>()
    private val lockedMods = mutableSetOf<Int>()
    private val lastModTap = mutableMapOf<Int, Long>()
    private val modButtons = mutableMapOf<Int, TextView>()
    private val uiHandler = Handler(Looper.getMainLooper())

    val isShowing: Boolean
        get() = overlayView != null

    /** Clears tapped one-shot modifiers when the user touches the touchpad. */
    fun clearStickyMods() {
        if (stickyMods.isNotEmpty()) {
            stickyMods.clear()
            updateModHighlights()
        }
    }

    private fun activeMods(): List<Int> = (heldMods + stickyMods + lockedMods).toList()

    private fun updateModHighlights() {
        for ((code, b) in modButtons) {
            val active = stickyMods.contains(code) ||
                heldMods.contains(code) || lockedMods.contains(code)
            b.setBackgroundResource(if (active) R.drawable.key_bg_active else R.drawable.key_bg_special)
            b.setTextColor(if (active) 0xFF141414.toInt() else 0xFFEDEDED.toInt())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        dismiss(notify = false)
        onVisibilityChanged(true)

        stickyMods.clear()
        heldMods.clear()
        lockedMods.clear()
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
            val swipeCodes: IntArray? = null,
            val swipeLabel: String? = null,
            val onClick: (() -> Unit)? = null,
        )

        fun s(label: String, vararg codes: Int) = K(label, codes, special = true)
        fun sw(label: String, weight: Float, vararg codes: Int) =
            K(label, codes, weight = weight, special = true)
        fun m(label: String, code: Int, weight: Float = 1f) =
            K(label, intArrayOf(code), mod = true, weight = weight, special = true)
        fun arrow(label: String, code: Int) =
            K(label, intArrayOf(code), special = true, arrow = true)
        fun ku(label: String, code: Int, swipeLabel: String, vararg swipeCodes: Int) =
            K(label, intArrayOf(code), swipeCodes = swipeCodes, swipeLabel = swipeLabel)

        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val frame = FrameLayout(context)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(8), dp(5), dp(10))
            setBackgroundResource(R.drawable.keyboard_bg)
            isClickable = true
        }
        frame.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        val preview = TextView(context).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setTextColor(0xFF141414.toInt())
            textSize = 22f
            setBackgroundResource(R.drawable.key_preview_bg)
            isClickable = false
            isFocusable = false
            isEnabled = false
        }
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
            var meta = 0
            for (c in activeMods()) meta = meta or modMeta(c)
            return meta
        }

        fun syncRemoteMods() {
            val ctrl = sessionProvider()?.controller ?: return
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

        releaseRemoteMods = {
            val ctrl = sessionProvider()?.controller
            for (c in remoteMods) ctrl?.sendKeyEvent(KeyEvent.ACTION_UP, c, 0, 0)
            remoteMods.clear()
        }

        fun sendKeyWithMods(codes: IntArray) {
            val s = sessionProvider() ?: return
            val ctrl = s.controller ?: return
            syncRemoteMods()
            if (codes.any { modMeta(it) != 0 }) {
                s.sendKeyCombination(*codes)
            } else {
                val meta = activeModMeta()
                for (k in codes) {
                    ctrl.sendKeyEvent(KeyEvent.ACTION_DOWN, k, 0, meta)
                    ctrl.sendKeyEvent(KeyEvent.ACTION_UP, k, 0, meta)
                }
            }
            if (stickyMods.isNotEmpty()) {
                stickyMods.clear()
                updateModHighlights()
                syncRemoteMods()
            }
        }

        fun addRow(keys: List<K>, heightDp: Int, textSize: Float, topGapDp: Int) {
            val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (key in keys) {
                if (key.spacer) {
                    r.addView(View(context), LinearLayout.LayoutParams(0, 1, key.weight))
                    continue
                }
                val b = TextView(context).apply {
                    text = key.label
                    this.textSize = if (key.arrow) 17f else if (key.size > 0f) key.size else textSize
                    gravity = Gravity.CENTER
                    setTextColor(if (key.special) 0xFFEDEDED.toInt() else Color.WHITE)
                    setBackgroundResource(
                        if (key.special) R.drawable.key_bg_special else R.drawable.key_bg
                    )
                }
                if (key.mod) {
                    val code = key.codes[0]
                    modButtons[code] = b
                    var downAt = 0L
                    b.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downAt = ev.eventTime
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showPreview(v, key.label)
                                if (lockedMods.contains(code)) {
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
                            if (!repeating || overlayView == null) {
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
                                if (isDelete) {
                                    sendKeyWithMods(key.codes)
                                    repeating = true
                                    uiHandler.postDelayed(repeater, 420)
                                }
                            }
                            MotionEvent.ACTION_MOVE -> {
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
                    val wrap = FrameLayout(context)
                    wrap.addView(
                        b,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    val hint = TextView(context).apply {
                        text = key.swipeLabel
                        this.textSize = 10.5f
                        setTextColor(0xFF8E8E93.toInt())
                        isClickable = false
                        isFocusable = false
                    }
                    val hlp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.START
                    ).apply { setMargins(dp(7), dp(4), 0, 0) }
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
                    if (!onEscFullscreen()) {
                        sessionProvider()?.sendKeyCombination(KeyEvent.KEYCODE_ESCAPE)
                    }
                }),
                sw("粘贴", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V),
                sw("复制", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_C),
                sw("剪切", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_X),
                sw("撤销", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_Z),
                sw("全选", 1f, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A),
                K("▾", intArrayOf(), weight = 0.7f, special = true, onClick = { dismiss() }),
            ),
            44, 15f, 0
        )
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
        addRow(
            listOf(
                K("；", intArrayOf(KeyEvent.KEYCODE_SEMICOLON), weight = 1.5f, special = true),
                ku("Z", KeyEvent.KEYCODE_Z, "~", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_GRAVE),
                ku("X", KeyEvent.KEYCODE_X, "%", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_5),
                ku("C", KeyEvent.KEYCODE_C, "$", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_4),
                ku("V", KeyEvent.KEYCODE_V, "#", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_3),
                ku("B", KeyEvent.KEYCODE_B, "&", KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_7),
                ku("N", KeyEvent.KEYCODE_N, ",", KeyEvent.KEYCODE_COMMA),
                ku("M", KeyEvent.KEYCODE_M, ".", KeyEvent.KEYCODE_PERIOD),
                sw("⌫", 1.5f, KeyEvent.KEYCODE_DEL),
            ),
            56, 21f, 6
        )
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

        frame.isClickable = false
        root.addView(
            frame,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        overlayView = frame
    }

    fun dismiss(notify: Boolean = true) {
        releaseRemoteMods?.invoke()
        releaseRemoteMods = null
        val v = overlayView ?: return
        overlayView = null
        root.removeView(v)
        heldMods.clear()
        stickyMods.clear()
        lockedMods.clear()
        updateModHighlights()
        if (notify) onVisibilityChanged(false)
    }
}
