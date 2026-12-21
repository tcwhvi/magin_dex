package com.magicdex.desktop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The desktop shell: window chrome plus taskbar, drawn *over* the DeX video.
 *
 * The system gives a virtual display nothing but a tiny freeform drag handle, so the
 * DeX look and feel is drawn here instead: every app window gets a title bar (icon,
 * title, minimise / maximise / close), the bottom of the screen gets a taskbar with
 * running apps and an app drawer, and the gestures that belong to the desktop —
 * dragging a title bar, dragging a window edge, dragging to a screen edge to snap —
 * are translated into `am task resize` calls by [DexShell].
 *
 * Input model: the phone is a trackpad, so everything is resolved at the *pointer*
 * position, exactly like a mouse. The viewer moves the pointer with the finger and
 * feeds the resulting position to [press] / [drag] / [release]. Absolute pointers
 * (a touchscreen on an external display) use the same entry points.
 */
class DesktopController(
    private val context: Context,
    private val shell: DexShell,
) {
    companion object {
        private const val TAG = "DesktopChrome"

        private const val MODE_NONE = 0
        private const val MODE_MOVE = 1
        private const val MODE_RESIZE = 2

        private const val BTN_NONE = 0
        private const val BTN_MIN = 1
        private const val BTN_MAX = 2
        private const val BTN_CLOSE = 3
        private const val BTN_FULL = 4

        private const val KIND_ALL_APPS = 0
        private const val KIND_TASK = 1
        private const val KIND_CLOCK = 2
        private const val KIND_BACK = 3
        private const val KIND_HOME = 4
        private const val KIND_RECENTS = 5

        /** Pointer travel before a press turns into a drag, in video px. */
        private const val SLOP = 14f

        /**
         * Moving this far while a button / taskbar icon is pressed cancels the click:
         * the finger was moving the pointer, not tapping. Matches the pad engine's
         * own tap threshold (~24 pad px at default sensitivity).
         */
        private const val CLICK_CANCEL_SLOP = 40f

        private const val TITLE_BAR_H = 42f

        /** Width of the revealed fullscreen bar, as a fraction of the display. */
        private const val FS_BAR_WIDTH = 0.38f
        private const val BTN_SIZE = 40f
        private const val BTN_GAP = 6f
        private const val BTN_MARGIN = 12f
        private const val BTN_HIT_PAD = 6f

        /** Pointer within this many video px of a screen edge reveals the chrome. */
        private const val REVEAL_ZONE = 10f

        /** Hidden chrome stays out until the pointer has been elsewhere this long. */
        private const val REVEAL_LINGER_MS = 1_400L

        private const val DRAWER_COLS = 8
        private const val DRAWER_ROWS = 4
        private const val APPLY_INTERVAL_MS = 60L

        /** 点 ✕ 后乐观隐藏的兜底时长：am stop-app 生效前先藏起来，失败时自动恢复显示。 */
        private const val CLOSE_HIDE_MS = 4_000L
    }

    /** What a press did, so the viewer knows whether to run the long-press timer. */
    enum class PressResult {
        /** Not on desktop chrome: the app (or the pad) keeps the gesture. */
        NONE,

        /** Button / taskbar / drawer: a tap will act on it, nothing is draggable. */
        CONSUMED,

        /** Title bar: a long-press turns the gesture into a window drag. */
        ARM_MOVE,

        /** Window edge: a long-press turns the gesture into a resize. */
        ARM_RESIZE,
    }

    private data class BarItem(val kind: Int, val rect: RectF, val task: DexTask?)
    private data class AppEntry(val label: String, val pkg: String, val icon: Bitmap?)

    private var vw = 1920f
    private var vh = 1080f
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

    // Gesture state.
    private var mode = MODE_NONE
    private var activeTaskId = -1
    private var startRect = Rect()
    private var pressVX = 0f
    private var pressVY = 0f
    private var draftRect: Rect? = null
    private var edgeMask = 0
    private var pressBtn = BTN_NONE
    private var pressBtnZone: RectF? = null
    private var pressedItem = -1
    private var moved = false

    // Armed pad press: the gesture may still turn out to be a plain pointer move.
    private var padPending = false
    private var pendingEngageOnMove = false
    private var pressWasDoubled = false
    private var pressOnFullscreen = false

    /** Set when the pointer travelled far enough that this was a swipe, not a click. */
    private var clickCancelled = false

    /** While the drawer is open: the press landed on empty space (candidate close-tap). */
    private var drawerPressOutside = false

    // Fullscreen chrome: hidden until the pointer visits the top edge.
    private var fsBarVisible = false
    private var fsBarSeenAt = 0L
    /** Taskbar revealed by hovering the bottom edge while an app is fullscreen. */
    private var fsTaskbarVisible = false
    private var fsTaskbarSeenAt = 0L

    private var drawerOpen = false
    private var pressedApp = -1

    /** 任务栏「多任务」键呼出的最近任务面板。 */
    private var recentsOpen = false
    private var pressedRecent = -1
    private var recentsPressOutside = false

    /** 注入虚拟屏的返回键（由 ViewerActivity 接到会话 Controller）。 */
    var onNavBack: (() -> Unit)? = null

    private var lastTitleTapAt = 0L
    private var lastTitleTapTask = -1

    /** Bounds we asked for but the 550 ms poll has not confirmed yet. */
    private val optimistic = HashMap<Int, Pair<Rect, Long>>()
    private val restoreBounds = HashMap<Int, Rect>()

    private val iconCache = HashMap<String, Bitmap?>()
    private val labelCache = HashMap<String, String>()
    private var appList: List<AppEntry>? = null

    // Paints (reused; the canvas sees them per frame).
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        color = 0xFFE8EAED.toInt()
    }
    private val boldText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = 0xFFFFFFFF.toInt()
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFFD6DAE3.toInt()
    }

    /** Opaque paint for bitmaps: drawBitmap only honours paint alpha, and the shared
     *  fill paint carries translucent colours (hover veils) that used to dim icons. */
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrow = Path()

    // -- Geometry -------------------------------------------------------------------

    private fun unit() = vh / 1080f
    private fun barHeight() = TITLE_BAR_H * unit()
    private fun taskbarHeight() = 56f * unit()
    private fun taskbarMargin() = 12f * unit()
    /** Bottom edge of the usable window area: above the dock strip. */
    private fun usableBottom() = vh - taskbarHeight() - taskbarMargin()
    private fun edgeSlop() = (16f * unit()).coerceAtLeast(10f)

    private fun taskbarRect(): RectF {
        val h = taskbarHeight()
        val m = taskbarMargin()
        return RectF(m, vh - h - m, vw - m, vh - m)
    }

    private fun titleBarRect(b: Rect): RectF {
        val h = barHeight()
        val top = b.top - h
        return RectF(b.left.toFloat(), top, b.right.toFloat(), top + h)
    }

    /**
     * True when [vx],[vy] grabs the title bar. When the window is dragged partly above
     * the screen the bar may be off-screen; the top strip of the window itself then
     * doubles as the grab handle so the window can always be pulled back down.
     */
    private fun inTitleBar(b: Rect, bar: RectF, vx: Float, vy: Float): Boolean {
        if (bar.contains(vx, vy)) return true
        if (b.top >= barHeight()) return false
        if (vx < b.left || vx > b.right) return false
        return vy >= maxOf(b.top.toFloat(), 0f) && vy < b.top + barHeight()
    }

    /** Close / fullscreen / maximise / minimise button rects, right to left. */
    private fun buttonRects(bar: RectF): Array<RectF> {
        val u = unit()
        val size = BTN_SIZE * u
        val gap = BTN_GAP * u
        var right = bar.right - BTN_MARGIN * u
        val cy = bar.centerY()
        return Array(4) { _ ->
            val r = RectF(right - size, cy - size / 2, right, cy + size / 2)
            right -= size + gap
            r
        }
    }

    private fun hitZone(r: RectF): RectF {
        val pad = BTN_HIT_PAD * unit()
        return RectF(r).apply { inset(-pad, -pad) }
    }

    private fun boundsOf(task: DexTask, now: Long): Rect {
        val o = optimistic[task.taskId]
        if (o != null && now < o.second) return o.first
        return task.bounds
    }

    /** The front-most task the chrome manages (apps only, never our own home). */
    private fun appWindows(snap: DexSnapshot): List<DexTask> = snap.tasks.filter {
        it.visible && !it.minimized && !it.home && it.packageName != context.packageName &&
            it.bounds.width() > 0 && it.bounds.height() > 0 &&
            it.taskId !in hiddenTasks && !isClosing(it.taskId)
    }

    /**
     * Fullscreen is read from the bounds (the task covers the whole display), so the
     * state survives a lost snapshot or a restart. Entering it also flips the task's
     * windowing mode (see [toggleFullscreen]) — a task in true fullscreen reports no
     * `mBounds` at all in the task dump, which [DexShell] reports as the display rect,
     * so both representations land here.
     */
    private fun isFullscreenBounds(b: Rect, w: Int, h: Int): Boolean =
        abs(b.left) <= 3 && abs(b.top) <= 3 &&
            abs(b.right - w) <= 3 && abs(b.bottom - h) <= 3

    private fun isFullscreenOf(t: DexTask, snap: DexSnapshot, now: Long): Boolean =
        isFullscreenBounds(boundsOf(t, now), snap.width, snap.height)

    /** The focused task when it is running fullscreen (bounds cover the display). */
    private fun fullscreenTop(snap: DexSnapshot): DexTask? {
        val top = appWindows(snap).firstOrNull() ?: return null
        return top.takeIf { isFullscreenOf(it, snap, SystemClock.uptimeMillis()) }
    }

    /**
     * The revealed fullscreen title bar: a short strip centred at the top.
     *
     * It used to span the full width, which meant that whenever the pointer came
     * near the top edge the bar sat on top of the app's own top-left controls — a
     * video player's back button, a page's close icon — exactly where the pointer
     * has to go to reach them. Keeping the reveal zone full-width but drawing (and
     * hit-testing) only the centre strip leaves the corners to the app.
     */
    private fun fsBarRect(): RectF {
        val w = vw * FS_BAR_WIDTH
        val x = (vw - w) / 2f
        return RectF(x, 0f, x + w, barHeight())
    }

    /**
     * True when a task higher in the z-order fully covers [rect]. Freeform tasks
     * behind a fullscreen window (our desktop after minimize, another maximised
     * window) still report `visible=true`, so without this check their title bars
     * would be painted — and remain clickable — on top of whatever covers them.
     */
    private fun coveredByAbove(snap: DexSnapshot, task: DexTask, rect: RectF): Boolean {
        val idx = snap.tasks.indexOfFirst { it.taskId == task.taskId }
        if (idx <= 0) return false
        val r = Rect(
            rect.left.toInt(), rect.top.toInt(),
            rect.right.toInt(), rect.bottom.toInt()
        )
        val now = SystemClock.uptimeMillis()
        for (i in 0 until idx) {
            val above = snap.tasks[i]
            if (!above.visible || above.minimized) continue
            // Optimistic rects cover the poll lag right after a fullscreen/minimize.
            if (boundsOf(above, now).contains(r)) return true
        }
        return false
    }

    /**
     * Window rects of the tasks stacked above [task] that intersect [rect]. Used to
     * clip a lower window's title bar so it never paints over an upper app.
     */
    private fun coverRectsAbove(snap: DexSnapshot, task: DexTask, rect: RectF): List<Rect> {
        val idx = snap.tasks.indexOfFirst { it.taskId == task.taskId }
        if (idx <= 0) return emptyList()
        val r = Rect(
            rect.left.toInt(), rect.top.toInt(),
            rect.right.toInt(), rect.bottom.toInt()
        )
        val now = SystemClock.uptimeMillis()
        val out = ArrayList<Rect>(2)
        for (i in 0 until idx) {
            val above = snap.tasks[i]
            if (!above.visible || above.minimized) continue
            val b = boundsOf(above, now)
            if (Rect.intersects(b, r)) out.add(Rect(b))
        }
        return out
    }

    private fun updateTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        scale = min(viewW / vw, viewH / vh)
        offX = (viewW - vw * scale) / 2f
        offY = (viewH - vh * scale) / 2f
    }

    /** Maps a point in a view that shows the video onto video coordinates. */
    // -- Drawing --------------------------------------------------------------------

    fun draw(canvas: Canvas, viewW: Int, viewH: Int, cursor: Pair<Float, Float>?) {
        val snap = shell.snapshot
        vw = snap.width.toFloat().coerceAtLeast(1f)
        vh = snap.height.toFloat().coerceAtLeast(1f)
        updateTransform(viewW, viewH)
        val now = SystemClock.uptimeMillis()
        val fs = fullscreenTop(snap)

        canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)

        drawWindows(canvas, snap, now, fs)
        if (fs != null && fsBarVisible) drawFullscreenBar(canvas, fs)
        drawResizeDraft(canvas)
        drawSnapPreview(canvas)
        // A fullscreen app owns the screen; the taskbar only slides in when the
        // pointer visits the bottom edge (and is drawn above everything else).
        if (fs == null || fsTaskbarVisible) {
            drawTaskbar(canvas, snap, cursor)
            if (drawerOpen) drawDrawer(canvas, snap, cursor)
            if (recentsOpen) drawRecents(canvas, snap, cursor)
        }

        cursor?.let { drawCursor(canvas, it.first, it.second) }
        canvas.restore()
    }

    private fun drawWindows(canvas: Canvas, snap: DexSnapshot, now: Long, fs: DexTask?) {
        pruneClosing(snap)
        val list = appWindows(snap)
        if (list.isEmpty()) return

        val focusedId = list.firstOrNull()?.taskId ?: -1
        val u = unit()
        // Windows *below* a fullscreen task are hidden behind it: drawing their
        // title bars would paint fake chrome over the fullscreen app's content.
        val fsIndex = if (fs != null) list.indexOfFirst { it.taskId == fs.taskId } else -1
        val top = if (fsIndex >= 0) fsIndex else list.size - 1

        // dumpsys lists tasks top-most first; paint the bottom ones first.
        for (i in top downTo 0) {
            val task = list[i]
            // A fullscreen window draws no regular bar; it gets the revealed one.
            if (isFullscreenOf(task, snap, now)) continue
            val b = boundsOf(task, now)
            val bar = titleBarRect(b)
            // The video is a single layer, so every bar we draw lands on top of every
            // window. A bar belonging to a window that sits *below* another one must
            // therefore be clipped to the visible part, otherwise it paints chrome
            // over the upper app's content.
            val covers = coverRectsAbove(snap, task, bar)
            val barInt = Rect(
                bar.left.toInt(), bar.top.toInt(), bar.right.toInt(), bar.bottom.toInt()
            )
            if (covers.any { it.contains(barInt) }) continue
            val focused = task.taskId == focusedId
            val active = task.taskId == activeTaskId && mode != MODE_NONE

            val clipSave = canvas.save()
            if (covers.isNotEmpty()) {
                canvas.clipRect(bar)
                for (c in covers) canvas.clipOutRect(c)
            }

            // Soft drop shadow under the title bar, so the window reads as a card.
            fill.color = 0x33000000
            canvas.drawRoundRect(
                RectF(bar.left - 2 * u, bar.top + 2 * u, bar.right + 2 * u, bar.bottom + 4 * u),
                10 * u, 10 * u, fill
            )

            fill.color = if (focused) 0xF22C313C.toInt() else 0xF2262A33.toInt()
            canvas.drawRoundRect(bar, 10 * u, 10 * u, fill)

            // 1px hairline along the top edge of the bar.
            stroke.color = if (focused) 0x40FFFFFF else 0x1AFFFFFF
            stroke.strokeWidth = 1f * u
            canvas.drawLine(bar.left + 10 * u, bar.top + 0.5f, bar.right - 10 * u, bar.top + 0.5f, stroke)

            drawTaskIconAndTitle(canvas, task, bar, u, focused)
            drawWindowButtons(canvas, bar, u, focused, fullscreenBar = false, task.taskId)

            if (active) {
                stroke.color = 0xCC4C8DFF.toInt()
                stroke.strokeWidth = 2f * u
                canvas.drawRoundRect(
                    RectF(b.left + 1 * u, bar.top, b.right - 1 * u, b.bottom - 1 * u),
                    8 * u, 8 * u, stroke
                )
            }
            canvas.restoreToCount(clipSave)
        }

        // Resize affordance: a small grip on the bottom-right corner of the focused
        // window, so the user can find the edge hits. A window hidden behind the
        // desktop (minimised) must not leave its grip floating on the desktop.
        if (fs == null) list.firstOrNull()?.let { task ->
            val b = boundsOf(task, now)
            if (coveredByAbove(snap, task, RectF(b))) return@let
            stroke.color = 0x55FFFFFF
            stroke.strokeWidth = 1.5f * u
            for (k in 0..2) {
                val inset = (4 + k * 5) * u
                canvas.drawLine(
                    b.right - inset, b.bottom - 2 * u,
                    b.right - 2 * u, b.bottom - inset, stroke
                )
            }
        }
    }

    /** The hover-revealed title bar of a fullscreen window: full width, slides over the app. */
    private fun drawFullscreenBar(canvas: Canvas, task: DexTask) {
        val u = unit()
        val bar = fsBarRect()
        fill.color = 0x55000000
        canvas.drawRoundRect(
            RectF(bar.left, bar.top, bar.right, bar.bottom + 5 * u),
            0f, 0f, fill
        )
        fill.color = 0xF22C313C.toInt()
        canvas.drawRoundRect(bar, 0f, 0f, fill)
        stroke.color = 0x40FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawLine(bar.left, bar.bottom - 0.5f, bar.right, bar.bottom - 0.5f, stroke)
        drawTaskIconAndTitle(canvas, task, bar, u, focused = true)
        drawWindowButtons(canvas, bar, u, focused = true, fullscreenBar = true, task.taskId)
    }

    private fun drawTaskIconAndTitle(
        canvas: Canvas,
        task: DexTask,
        bar: RectF,
        u: Float,
        focused: Boolean,
    ) {
        val iconSize = 20 * u
        val iconX = bar.left + 10 * u
        val icon = iconFor(task.packageName)
        if (icon != null) {
            canvas.drawBitmap(
                icon, null,
                RectF(iconX, bar.centerY() - iconSize / 2, iconX + iconSize, bar.centerY() + iconSize / 2),
                iconPaint
            )
        } else {
            fill.color = 0xFF4C8DFF.toInt()
            canvas.drawRoundRect(
                RectF(iconX, bar.centerY() - iconSize / 2, iconX + iconSize, bar.centerY() + iconSize / 2),
                4 * u, 4 * u, fill
            )
        }

        val buttonsLeft = buttonRects(bar).last().left - 8 * u
        val titleX = iconX + iconSize + 8 * u
        val maxWidth = (buttonsLeft - titleX - 8 * u).coerceAtLeast(10f)
        text.textSize = 16 * u
        text.color = if (focused) 0xFFF1F3F7.toInt() else 0xFFB9BFCB.toInt()
        val label = TextUtils.ellipsize(
            labelFor(task.packageName), text, maxWidth, TextUtils.TruncateAt.END
        )
        val baseline = bar.centerY() - (text.descent() + text.ascent()) / 2f
        canvas.drawText(label.toString(), 0, label.length, titleX, baseline, text)
    }

    private fun drawWindowButtons(
        canvas: Canvas,
        bar: RectF,
        u: Float,
        focused: Boolean,
        fullscreenBar: Boolean,
        ownerTaskId: Int,
    ) {
        val rects = buttonRects(bar)
        // idx 0 = close, 1 = fullscreen, 2 = maximise, 3 = minimise

        // The hover highlight belongs to the window under the pointer only.
        val hover = if (ownerTaskId == hoverTaskId) hoverButton ?: -1 else -1
        for (idx in 0 until 4) {
            val r = rects[idx]
            if (idx == hover) {
                fill.color = if (idx == 0) 0xFFE04C4C.toInt() else 0x33FFFFFF
                canvas.drawRoundRect(r, 8 * u, 8 * u, fill)
            }
            glyph.color = if (idx == hover && idx == 0) Color.WHITE
            else if (focused) 0xFFD6DAE3.toInt() else 0xFF9AA1AD.toInt()
            glyph.strokeWidth = 2f * u
            val c = r.centerX() to r.centerY()
            when (idx) {
                0 -> {
                    val d = 7 * u
                    canvas.drawLine(c.first - d, c.second - d, c.first + d, c.second + d, glyph)
                    canvas.drawLine(c.first - d, c.second + d, c.first + d, c.second - d, glyph)
                }
                1 -> {
                    // Enter fullscreen: four brackets opening outward. Exit (the bar
                    // of a fullscreen window): the same brackets pointing inward.
                    val outer = 7 * u
                    val inner = 3.5f * u
                    val from = if (fullscreenBar) inner else outer
                    val to = if (fullscreenBar) outer else inner
                    for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) {
                        canvas.drawLine(
                            c.first + sx * to, c.second + sy * from,
                            c.first + sx * from, c.second + sy * from, glyph
                        )
                        canvas.drawLine(
                            c.first + sx * from, c.second + sy * to,
                            c.first + sx * from, c.second + sy * from, glyph
                        )
                    }
                }
                2 -> canvas.drawRoundRect(
                    RectF(c.first - 7 * u, c.second - 7 * u, c.first + 7 * u, c.second + 7 * u),
                    2.5f * u, 2.5f * u, glyph
                )
                else -> canvas.drawLine(c.first - 8 * u, c.second, c.first + 8 * u, c.second, glyph)
            }
        }
    }

    /** Which title-bar button (0 close, 1 full, 2 max, 3 min) is under the pointer. */
    private var hoverButton: Int? = null
    private var hoverTaskId = -1

    /** Window-edge mask under the pointer (1 left, 2 top, 4 right, 8 bottom): 0 = arrow. */
    private var hoverResizeMask = 0

    /** Target frame while a window edge is being dragged: the real window resizes once,
     *  when the finger lifts (see [drag]). */
    private fun drawResizeDraft(canvas: Canvas) {
        if (mode != MODE_RESIZE) return
        val r = draftRect ?: return
        val u = unit()
        fill.color = 0x224C8DFF
        canvas.drawRoundRect(
            RectF(r.left + 2 * u, r.top + 2 * u, r.right - 2 * u, r.bottom - 2 * u),
            8 * u, 8 * u, fill
        )
        stroke.color = 0xCC4C8DFF.toInt()
        stroke.strokeWidth = 2f * u
        canvas.drawRoundRect(
            RectF(r.left + 1 * u, r.top + 1 * u, r.right - 1 * u, r.bottom - 1 * u),
            8 * u, 8 * u, stroke
        )
    }

    private fun drawSnapPreview(canvas: Canvas) {
        val preview = snapPreview ?: return
        val u = unit()
        fill.color = 0x334C8DFF
        canvas.drawRoundRect(
            RectF(preview.left + 4 * u, preview.top + 4 * u, preview.right - 4 * u, preview.bottom - 4 * u),
            10 * u, 10 * u, fill
        )
        stroke.color = 0xAA4C8DFF.toInt()
        stroke.strokeWidth = 1.5f * u
        canvas.drawRoundRect(
            RectF(preview.left + 4 * u, preview.top + 4 * u, preview.right - 4 * u, preview.bottom - 4 * u),
            10 * u, 10 * u, stroke
        )
    }

    private var snapPreview: Rect? = null

    /** First-seen order of taskbar apps (by package), so icons never jump around. */
    private val taskbarOrder = HashMap<String, Int>()
    private var taskbarOrderNext = 0

    private fun taskbarTasks(snap: DexSnapshot): List<DexTask> {
        // One icon per app (Win11-style): keep the front-most task of each package
        // (tasks are top-first). A second window/task of the same app shares the icon.
        val apps = snap.tasks
            .filter { !it.home && it.packageName != context.packageName && !isClosing(it.taskId) }
            .distinctBy { it.packageName }
        val present = apps.map { it.packageName }.toHashSet()
        taskbarOrder.keys.retainAll(present)
        for (task in apps) {
            if (!taskbarOrder.containsKey(task.packageName)) {
                taskbarOrder[task.packageName] = taskbarOrderNext++
            }
        }
        return apps.sortedBy { taskbarOrder[it.packageName] ?: Int.MAX_VALUE }
    }

    /**
     * Centred dock (Win11 style): ☰, running apps, clock, then the Android three nav
     * keys (返回 / 主页 / 多任务); the pill hugs its content and is centred on screen.
     */
    private fun taskbarItems(snap: DexSnapshot): List<BarItem> {
        val bar = taskbarRect()
        val u = unit()
        val inset = 12 * u
        val btn = bar.height() * 0.74f
        val icon = bar.height() * 0.62f
        val afterBtn = 16 * u
        val appGap = 12 * u
        val clockW = 130 * u
        val nav = bar.height() * 0.70f
        val navGap = 6 * u
        val beforeNav = 12 * u
        val navTotal = beforeNav + nav * 3 + navGap * 2
        val apps = taskbarTasks(snap)

        // Width first, so the dock can be centred; drop trailing apps when full.
        var width = inset + btn + afterBtn + clockW + navTotal + inset
        val shown = ArrayList<DexTask>()
        val maxWidth = (vw - 2 * bar.left).coerceAtLeast(200f)
        for (task in apps) {
            if (width + icon + appGap > maxWidth) break
            shown.add(task)
            width += icon + appGap
        }
        var x = ((vw - width) / 2f).coerceAtLeast(bar.left) + inset

        val items = ArrayList<BarItem>()
        items.add(
            BarItem(
                KIND_ALL_APPS,
                RectF(x, bar.centerY() - btn / 2, x + btn, bar.centerY() + btn / 2),
                null
            )
        )
        x += btn + afterBtn
        // Every app task on the display, visible or hidden behind the desktop: a
        // minimised window has to stay reachable from the taskbar. Icons keep the
        // order apps were first seen in — z-order changes must not reshuffle them.
        for (task in shown) {
            items.add(
                BarItem(KIND_TASK, RectF(x, bar.centerY() - icon / 2, x + icon, bar.centerY() + icon / 2), task)
            )
            x += icon + appGap
        }
        items.add(
            BarItem(KIND_CLOCK, RectF(x, bar.top, x + clockW, bar.bottom), null)
        )
        x += clockW + beforeNav
        val cy = bar.centerY()
        for (kind in intArrayOf(KIND_BACK, KIND_HOME, KIND_RECENTS)) {
            items.add(
                BarItem(kind, RectF(x, cy - nav / 2, x + nav, cy + nav / 2), null)
            )
            x += nav + navGap
        }
        return items
    }

    /** The visible dock background: the pill hugs the items (plus the inner inset). */
    private fun taskbarPill(snap: DexSnapshot, items: List<BarItem>): RectF {
        val bar = taskbarRect()
        val inset = 12 * unit()
        val first = items.firstOrNull()?.rect?.left ?: bar.left
        val last = items.lastOrNull()?.rect?.right ?: bar.right
        return RectF(first - inset, bar.top, last + inset, bar.bottom)
    }

    private fun drawTaskbar(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val bar = taskbarRect()
        val u = unit()
        val items = taskbarItems(snap)
        val pill = taskbarPill(snap, items)

        fill.color = 0x1A000000
        canvas.drawRoundRect(
            RectF(pill.left, pill.top + 3 * u, pill.right, pill.bottom + 3 * u),
            pill.height() / 2.6f, pill.height() / 2.6f, fill
        )
        fill.color = 0xF0141720.toInt()
        canvas.drawRoundRect(pill, pill.height() / 2.6f, pill.height() / 2.6f, fill)
        stroke.color = 0x22FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(pill, pill.height() / 2.6f, pill.height() / 2.6f, stroke)

        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId ?: -1
        for ((index, item) in items.withIndex()) {
            val hovered = cursor != null && item.rect.contains(cursor.first, cursor.second)
            when (item.kind) {
                KIND_ALL_APPS -> {
                    if (hovered || pressedItem == index) {
                        fill.color = 0x26FFFFFF
                        canvas.drawRoundRect(item.rect, 8 * u, 8 * u, fill)
                    }
                    glyph.color = if (hovered) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
                    glyph.strokeWidth = 1.8f * u
                    val step = item.rect.height() / 5f
                    for (k in -1..1) {
                        val y = item.rect.centerY() + k * step
                        canvas.drawLine(
                            item.rect.left + item.rect.width() * 0.28f, y,
                            item.rect.right - item.rect.width() * 0.28f, y, glyph
                        )
                    }
                }
                KIND_TASK -> {
                    val task = item.task ?: continue
                    if (hovered || pressedItem == index) {
                        fill.color = 0x26FFFFFF
                        canvas.drawRoundRect(item.rect, 9 * u, 9 * u, fill)
                    }
                    val icon = iconFor(task.packageName)
                    if (icon != null) {
                        canvas.drawBitmap(icon, null, item.rect, iconPaint)
                    } else {
                        fill.color = 0xFF4C8DFF.toInt()
                        canvas.drawRoundRect(item.rect, 8 * u, 8 * u, fill)
                    }
                    if (task.taskId == focusedId) {
                        fill.color = 0xFF7FB0FF.toInt()
                        val w = item.rect.width() * 0.42f
                        canvas.drawRoundRect(
                            RectF(
                                item.rect.centerX() - w / 2, bar.bottom - 5 * u,
                                item.rect.centerX() + w / 2, bar.bottom - 2 * u
                            ),
                            2 * u, 2 * u, fill
                        )
                    }
                }
                KIND_CLOCK -> {
                    val cal = Calendar.getInstance()
                    val hh = String.format("%02d", cal.get(Calendar.HOUR_OF_DAY))
                    val mm = String.format("%02d", cal.get(Calendar.MINUTE))
                    val time = "$hh:$mm"
                    val wk = "周" + "日一二三四五六"[cal.get(Calendar.DAY_OF_WEEK) - 1]
                    val date = "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日 $wk"
                    val cx = item.rect.centerX()
                    boldText.textSize = 15 * u
                    boldText.color = 0xFFE4E8EF.toInt()
                    canvas.drawText(
                        time, 0, time.length,
                        cx - boldText.measureText(time) / 2f,
                        item.rect.centerY() - 2 * u, boldText
                    )
                    text.textSize = 10 * u
                    text.color = 0xFFB9BFCB.toInt()
                    canvas.drawText(
                        date, 0, date.length,
                        cx - text.measureText(date) / 2f,
                        item.rect.centerY() + 13 * u, text
                    )
                }
                KIND_BACK, KIND_HOME, KIND_RECENTS -> {
                    if (hovered || pressedItem == index) {
                        fill.color = 0x26FFFFFF
                        canvas.drawRoundRect(item.rect, 8 * u, 8 * u, fill)
                    }
                    glyph.color = if (hovered) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
                    glyph.strokeWidth = 1.8f * u
                    glyph.strokeJoin = Paint.Join.ROUND
                    val r = item.rect
                    val cx = r.centerX()
                    val cy = r.centerY()
                    val h = r.height()
                    when (item.kind) {
                        KIND_BACK -> {
                            val half = h * 0.21f
                            val wdt = h * 0.34f
                            arrow.reset()
                            arrow.moveTo(cx + wdt / 2, cy - half)
                            arrow.lineTo(cx - wdt / 2, cy)
                            arrow.lineTo(cx + wdt / 2, cy + half)
                            arrow.close()
                            canvas.drawPath(arrow, glyph)
                        }
                        KIND_HOME -> canvas.drawCircle(cx, cy, h * 0.20f, glyph)
                        KIND_RECENTS -> {
                            val s = h * 0.34f
                            canvas.drawRoundRect(
                                RectF(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2),
                                h * 0.07f, h * 0.07f, glyph
                            )
                        }
                    }
                }
            }
        }
    }

    // -- Recents (多任务) ------------------------------------------------------------

    /** 最近任务：所有 App 任务（含被最小化藏起来的），保持快照的 z 序。 */
    private fun recentTasks(snap: DexSnapshot): List<DexTask> =
        snap.tasks.filter {
            !it.home && it.packageName != context.packageName && !isClosing(it.taskId)
        }.take(8)

    private fun recentsPanel(snap: DexSnapshot): RectF? {
        val tasks = recentTasks(snap)
        if (tasks.isEmpty()) return null
        val bar = taskbarRect()
        val u = unit()
        val rowH = 54 * u
        val w = 340 * u
        val panelH = tasks.size * rowH + 16 * u
        val bottom = bar.top - 10 * u
        val left = (bar.right - w).coerceAtLeast(bar.left)
        return RectF(left, bottom - panelH, left + w, bottom)
    }

    private fun recentRowRect(snap: DexSnapshot, index: Int): RectF? {
        val panel = recentsPanel(snap) ?: return null
        val u = unit()
        val rowH = 54 * u
        val top = panel.top + 8 * u + index * rowH
        return RectF(panel.left + 8 * u, top, panel.right - 8 * u, top + rowH)
    }

    private fun drawRecents(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val tasks = recentTasks(snap)
        val panel = recentsPanel(snap) ?: return
        val u = unit()
        fill.color = 0xFF141821.toInt()
        canvas.drawRoundRect(panel, 16 * u, 16 * u, fill)
        stroke.color = 0x33FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(panel, 16 * u, 16 * u, stroke)

        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId ?: -1
        for ((i, task) in tasks.withIndex()) {
            val row = recentRowRect(snap, i) ?: continue
            val hovered = cursor != null && row.contains(cursor.first, cursor.second)
            if (hovered || pressedRecent == i) {
                fill.color = 0x26FFFFFF
                canvas.drawRoundRect(row, 10 * u, 10 * u, fill)
            }
            val iconSize = 34 * u
            val iconRect = RectF(
                row.left + 10 * u, row.centerY() - iconSize / 2,
                row.left + 10 * u + iconSize, row.centerY() + iconSize / 2
            )
            val icon = iconFor(task.packageName)
            if (icon != null) {
                canvas.drawBitmap(icon, null, iconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(iconRect, 8 * u, 8 * u, fill)
            }
            text.textSize = 14 * u
            text.color = 0xFFE8EAED.toInt()
            val label = TextUtils.ellipsize(
                labelFor(task.packageName), text, (row.width() - 86 * u).coerceAtLeast(10f),
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(label, 0, label.length, row.left + 54 * u, row.centerY() + 5 * u, text)
            if (task.taskId == focusedId) {
                fill.color = 0xFF7FB0FF.toInt()
                canvas.drawCircle(row.right - 16 * u, row.centerY(), 4 * u, fill)
            }
        }
    }

    private fun hitRecents(vx: Float, vy: Float, snap: DexSnapshot): Int {
        val tasks = recentTasks(snap)
        for (i in tasks.indices) {
            val r = recentRowRect(snap, i) ?: continue
            if (r.contains(vx, vy)) return i
        }
        return -1
    }

    // -- App drawer ----------------------------------------------------------------

    private fun drawDrawer(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val apps = apps()
        if (apps.isEmpty()) return
        val bar = taskbarRect()
        val u = unit()
        val cols = DRAWER_COLS
        val cell = 132 * u
        val rows = ((apps.size + cols - 1) / cols).coerceAtMost(DRAWER_ROWS)
        val panelBottom = bar.top - 10 * u
        val panelTop = panelBottom - (rows * cell + 18 * u)
        val usedCols = min(apps.size, cols).coerceAtLeast(1)
        val panel = RectF(bar.left, panelTop, bar.left + usedCols * cell + 20 * u, panelBottom)

        fill.color = 0xFF141821.toInt()
        canvas.drawRoundRect(panel, 16 * u, 16 * u, fill)
        stroke.color = 0x33FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(panel, 16 * u, 16 * u, stroke)

        val startX = panel.left + 10 * u
        val startY = panelTop + 9 * u
        for ((index, app) in apps.withIndex()) {
            val r = index / cols
            val c = index % cols
            if (r >= rows) break
            val cellRect = RectF(
                startX + c * cell, startY + r * cell,
                startX + (c + 1) * cell, startY + (r + 1) * cell
            )
            val hovered = cursor != null && cellRect.contains(cursor.first, cursor.second)
            if (hovered || pressedApp == index) {
                fill.color = if (hovered) 0x33FFFFFF else 0x22FFFFFF
                canvas.drawRoundRect(
                    RectF(cellRect.left + 5 * u, cellRect.top + 5 * u, cellRect.right - 5 * u, cellRect.bottom - 5 * u),
                    12 * u, 12 * u, fill
                )
            }
            val iconSize = 56 * u
            val iconRect = RectF(
                cellRect.centerX() - iconSize / 2, cellRect.top + 16 * u,
                cellRect.centerX() + iconSize / 2, cellRect.top + 16 * u + iconSize
            )
            val icon = app.icon
            if (icon != null) {
                canvas.drawBitmap(icon, null, iconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(iconRect, 9 * u, 9 * u, fill)
            }
            text.textSize = 15f * u
            text.color = if (hovered) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
            val label = TextUtils.ellipsize(
                app.label, text, cellRect.width() - 10 * u, TextUtils.TruncateAt.END
            )
            canvas.drawText(
                label.toString(), 0, label.length,
                cellRect.centerX() - text.measureText(label.toString()) / 2f,
                cellRect.top + 16 * u + iconSize + 19 * u, text
            )
        }
    }

    private fun drawCursor(canvas: Canvas, vx: Float, vy: Float) {
        val u = unit()
        if (hoverResizeMask != 0) {
            drawResizeCursor(canvas, vx, vy, hoverResizeMask)
            return
        }
        arrow.reset()
        arrow.moveTo(vx, vy)
        arrow.lineTo(vx, vy + 17 * u)
        arrow.lineTo(vx + 4.4f * u, vy + 12.6f * u)
        arrow.lineTo(vx + 7.2f * u, vy + 18.4f * u)
        arrow.lineTo(vx + 9.6f * u, vy + 17.2f * u)
        arrow.lineTo(vx + 6.8f * u, vy + 11.4f * u)
        arrow.lineTo(vx + 11.6f * u, vy + 11.4f * u)
        arrow.close()
        fill.color = Color.WHITE
        canvas.drawPath(arrow, fill)
        stroke.color = 0x99000000.toInt()
        stroke.strokeWidth = 1.2f * u
        canvas.drawPath(arrow, stroke)
    }

    /** Double-headed resize cursor, oriented by the window edge under the pointer. */
    private fun drawResizeCursor(canvas: Canvas, vx: Float, vy: Float, mask: Int) {
        val u = unit()
        val left = mask and 1 != 0
        val top = mask and 2 != 0
        val right = mask and 4 != 0
        val bottom = mask and 8 != 0
        val horizontal = left || right
        val vertical = top || bottom
        val angle = when {
            horizontal && vertical ->
                // NW-SE edges (left+top / right+bottom) -> "\", the other diagonal -> "/"
                if ((left && top) || (right && bottom)) 45f else -45f
            horizontal -> 0f
            else -> 90f
        }
        val len = 9f * u
        val head = 4.5f * u
        canvas.save()
        canvas.translate(vx, vy)
        canvas.rotate(angle)
        for (pass in 0..1) {
            stroke.color = if (pass == 0) 0xCC000000.toInt() else Color.WHITE
            stroke.strokeWidth = if (pass == 0) 4.2f * u else 2.2f * u
            canvas.drawLine(-len, 0f, len, 0f, stroke)
            canvas.drawLine(-len, 0f, -len + head, -head, stroke)
            canvas.drawLine(-len, 0f, -len + head, head, stroke)
            canvas.drawLine(len, 0f, len - head, -head, stroke)
            canvas.drawLine(len, 0f, len - head, head, stroke)
        }
        canvas.restore()
    }

    // -- Input ---------------------------------------------------------------------

    /**
     * A press at video coordinates.
     *
     * [padMode] is true when the press comes from the phone-as-touchpad. There the
     * finger is not a mouse button: a press on a title bar only *arms* a move
     * ([PressResult.ARM_MOVE]) and the drag starts on the long-press tick (or as a
     * double-tap-and-drag) — a plain one-finger swipe stays a pointer move instead
     * of grabbing whatever window happens to be under the cursor. With a real
     * mouse the button is real, so [padMode] = false grabs the window immediately.
     */
    fun press(vx: Float, vy: Float, padMode: Boolean): PressResult {
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        moved = false
        pressVX = vx
        pressVY = vy
        draftRect = null
        snapPreview = null
        padPending = false
        pendingEngageOnMove = false
        pressWasDoubled = false
        pressOnFullscreen = false
        clickCancelled = false
        drawerPressOutside = false
        recentsPressOutside = false
        edgeMask = 0
        // A new press owns the gesture: drop any stale selection from a lost release.
        pressedItem = -1
        pressedApp = -1
        pressedRecent = -1
        pressBtn = BTN_NONE
        pressBtnZone = null

        if (drawerOpen) {
            // A press never closes the drawer — the finger may be starting a swipe to
            // reach it. Only a clean tap outside closes (see release()).
            pressedApp = hitDrawer(vx, vy)
            drawerPressOutside = pressedApp < 0
            return PressResult.CONSUMED
        }
        if (recentsOpen) {
            pressedRecent = hitRecents(vx, vy, snap)
            recentsPressOutside = pressedRecent < 0
            return PressResult.CONSUMED
        }

        val fs = fullscreenTop(snap)

        // Taskbar first: it floats above every window. With a fullscreen app it is
        // hidden until revealed at the bottom edge.
        if ((fs == null || fsTaskbarVisible) && taskbarRect().contains(vx, vy)) {
            val idx = hitTaskbar(vx, vy, snap)
            if (idx >= 0) {
                pressedItem = idx
                return PressResult.CONSUMED
            }
            // Empty space on the bar strip: let the app under it have the click.
            return PressResult.NONE
        }

        // A fullscreen window has no draggable edges, and its title bar only exists
        // while revealed: everything else goes straight to the app.
        if (fs != null) {
            if (fsBarVisible && fsBarRect().contains(vx, vy)) {
                return pressTitleBar(fs, fsBarRect(), snap, vx, vy, now, padMode, fullscreen = true)
            }
            return PressResult.NONE
        }

        // Then window chrome, top-most task first.
        for (task in appWindows(snap)) {
            if (isFullscreenOf(task, snap, now)) continue
            val b = boundsOf(task, now)
            val bar = titleBarRect(b)
            // 缩放热区在窗口外框的外侧（不占窗口内内容）；窗口内部边缘归 App。
            val mask = edgeHit(b, vx, vy)
            if (mask != 0 && !coveredByAbove(snap, task, outerFrame(b))) {
                activeTaskId = task.taskId
                startRect = Rect(b)
                edgeMask = mask
                if (padMode) {
                    padPending = true
                } else {
                    mode = MODE_RESIZE
                }
                return PressResult.ARM_RESIZE
            }
            if (inTitleBar(b, bar, vx, vy) && !coveredByAbove(snap, task, bar)) {
                return pressTitleBar(task, bar, snap, vx, vy, now, padMode, fullscreen = false)
            }
        }
        return PressResult.NONE
    }

    private fun pressTitleBar(
        task: DexTask,
        bar: RectF,
        snap: DexSnapshot,
        vx: Float,
        vy: Float,
        now: Long,
        padMode: Boolean,
        fullscreen: Boolean,
    ): PressResult {
        activeTaskId = task.taskId
        pressOnFullscreen = fullscreen
        if (!fullscreen) startRect = Rect(boundsOf(task, now))
        pressBtn = hitButton(bar, vx, vy)
        if (pressBtn != BTN_NONE) {
            pressBtnZone = hitZoneFor(bar, pressBtn)
            return PressResult.CONSUMED
        }
        pressBtnZone = null
        pressWasDoubled = lastTitleTapTask == task.taskId && now - lastTitleTapAt < 380
        if (padMode) {
            padPending = true
            // The touchpad never grabs a window by itself: only the long-press tick
            // turns the press into a drag; a plain swipe stays a pointer move.
            pendingEngageOnMove = false
            return PressResult.ARM_MOVE
        }
        if (fullscreen) {
            // The window-mode switch is async: wait for the first mouse movement,
            // then restore the window under the pointer and drag it.
            padPending = true
            pendingEngageOnMove = true
            return PressResult.ARM_MOVE
        }
        mode = MODE_MOVE
        return PressResult.CONSUMED
    }

    /**
     * Pointer moved while pressed. Returns false when the press turned out to be a
     * plain pointer move and the viewer should stop treating the gesture as desktop.
     */
    fun drag(vx: Float, vy: Float): Boolean {
        val videoW = shell.snapshot.width
        val videoH = shell.snapshot.height

        if (padPending && mode == MODE_NONE) {
            val dist = abs(vx - pressVX) + abs(vy - pressVY)
            if (dist > SLOP) moved = true
            if (!moved) return true
            if (pendingEngageOnMove) {
                if (!engagePadDrag(vx, vy)) return false
            }
            // Otherwise: stay armed and let the viewer decide.
            //
            // The "is this still a hold?" test lives there, in *pad* px (15 px of
            // resting drift tolerance). Cancelling here on *video* px used to kill
            // an armed press at ~12 pad px — under the viewer's tolerance — so the
            // long-press tick was already disarmed when it fired. Video px and pad
            // px differ by the pointer gain (×2.5 at default speed), which is exactly
            // why the two thresholds must not both judge the same gesture.
            return true
        }

        val dx = vx - pressVX
        val dy = vy - pressVY
        if (!moved && abs(dx) + abs(dy) > SLOP) moved = true
        if (!clickCancelled && mode == MODE_NONE &&
            abs(dx) + abs(dy) > CLICK_CANCEL_SLOP
        ) {
            // The finger is moving the pointer, not tapping: drop the pending click.
            clickCancelled = true
        }

        when (mode) {
            MODE_MOVE -> {
                if (!moved) return true
                val maxW = videoW.toFloat()
                val maxH = videoH.toFloat()
                // Dragging a maximised (snapped / □) window away restores its previous
                // size, like Windows: the window shrinks back under the pointer, the
                // pointer keeping its relative spot on the title bar.
                if (isMaximized(startRect, videoW, videoH)) {
                    val restore = restoreBounds.remove(activeTaskId)
                    if (restore != null && restore.width() < startRect.width()) {
                        val barH = barHeight()
                        val relX = ((pressVX - startRect.left) / startRect.width()).coerceIn(0f, 1f)
                        val relY = ((pressVY - (startRect.top - barH)) / barH).coerceIn(0f, 1f)
                        val newW = restore.width()
                        val newH = restore.height()
                        val newLeft = (vx - relX * newW).roundToInt()
                        val newTop = (vy + (1f - relY) * barH).roundToInt()
                        startRect = Rect(newLeft, newTop, newLeft + newW, newTop + newH)
                        pressVX = vx
                        pressVY = vy
                    }
                }
                val mx = vx - pressVX
                val my = vy - pressVY
                var left = startRect.left + mx
                var top = startRect.top + my
                val w = startRect.width()
                val h = startRect.height()
                // Partial off-screen is allowed (like Windows) as long as a strip of
                // the window stays reachable: >= 80px on every side. The top may go a
                // little above the screen, with the window's own top strip left as the
                // grab handle (inTitleBar).
                left = left.coerceIn(-(w - 80f), maxW - 80f)
                val minTop = -(barHeight() - 12f)
                top = top.coerceIn(minTop, maxOf(minTop, maxH - 80f))
                val r = Rect(
                    left.roundToInt(), top.roundToInt(),
                    (left + w).roundToInt(), (top + h).roundToInt()
                )
                draftRect = r
                snapPreview = snapTarget(vy, vx, videoW, videoH)
                applyIfDue(r)
            }
            MODE_RESIZE -> {
                if (!moved) return true
                val r = resizeRect(startRect, edgeMask, dx, dy, videoW, videoH)
                draftRect = r
                // Only the preview moves while the finger is down: each `am task resize`
                // costs an ADB round trip and re-laying out the app, so resizing the
                // real window on a 60 ms cadence stuttered. The frame is applied once,
                // in release().
            }
        }
        return true
    }

    /**
     * Touchpad long-press tick: the finger is still down and parked on a title bar
     * (or window edge), so the armed press becomes a real drag/resize.
     */
    fun beginPadDrag(vx: Float, vy: Float): Boolean {
        if (!padPending || mode != MODE_NONE) return false
        return engagePadDrag(vx, vy)
    }

    /** Turns an armed press into MODE_MOVE / MODE_RESIZE, re-based at the pointer. */
    private fun engagePadDrag(vx: Float, vy: Float): Boolean {
        val snap = shell.snapshot
        val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
        if (task == null) {
            Log.w(
                TAG,
                "engage failed: task $activeTaskId not in snapshot " +
                    "(${snap.tasks.size} tasks: ${snap.tasks.map { it.taskId }})"
            )
            clearPress()
            return false
        }
        padPending = false
        moved = false
        pressVX = vx
        pressVY = vy
        draftRect = null
        snapPreview = null
        if (pressOnFullscreen) {
            // Dragging the revealed bar pulls the window back out of fullscreen.
            val target = restoreBounds.remove(task.taskId) ?: defaultRect(snap.width, snap.height)
            exitFullscreen(task, target)
            startRect = Rect(target)
            edgeMask = 0
            mode = MODE_MOVE
            return true
        }
        startRect = Rect(boundsOf(task, SystemClock.uptimeMillis()))
        mode = if (edgeMask != 0) MODE_RESIZE else MODE_MOVE
        return true
    }

    /** Drops an armed press without acting on it (second finger, cancelled gesture). */
    fun cancelPress() {
        clearPress()
    }

    private fun clearPress() {
        mode = MODE_NONE
        activeTaskId = -1
        pressBtn = BTN_NONE
        pressBtnZone = null
        pressedItem = -1
        pressedApp = -1
        pressedRecent = -1
        edgeMask = 0
        draftRect = null
        snapPreview = null
        padPending = false
        pendingEngageOnMove = false
        pressWasDoubled = false
        pressOnFullscreen = false
        clickCancelled = false
        drawerPressOutside = false
        recentsPressOutside = false
        moved = false
    }

    /**
     * Pointer released. Returns true when the gesture turned out to be a plain tap
     * on a window edge: that belongs to the app (a button underneath must still
     * get its click), so the viewer forwards it instead of the shell eating it.
     */
    fun release(vx: Float, vy: Float, cancelled: Boolean = false): Boolean {
        val videoW = shell.snapshot.width
        val videoH = shell.snapshot.height
        val snap = shell.snapshot
        var clickThrough = false

        if (cancelled) {
            clearPress()
            return false
        }

        if (padPending && mode == MODE_NONE) {
            // A tap (a press that never turned into a drag).
            if (!moved && pressBtn == BTN_NONE) {
                if (edgeMask != 0) {
                    // Edge taps go to the app: the video player's fullscreen button
                    // and friends live right at a window corner.
                    clickThrough = true
                } else {
                    val now = SystemClock.uptimeMillis()
                    if (pressWasDoubled) {
                        lastTitleTapAt = 0
                        lastTitleTapTask = -1
                        val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
                        if (task != null) {
                            if (pressOnFullscreen) {
                                exitFullscreen(
                                    task,
                                    restoreBounds.remove(task.taskId) ?: defaultRect(videoW, videoH)
                                )
                            } else {
                                toggleMaximize(task.taskId)
                            }
                        }
                    } else {
                        lastTitleTapAt = now
                        lastTitleTapTask = activeTaskId
                        if (activeTaskId >= 0) shell.toFront(activeTaskId)
                    }
                }
            }
        } else when (mode) {
            MODE_MOVE -> {
                val target = snapPreview
                val rect = draftRect
                if (!moved) {
                    // A click on the title bar: double click toggles maximise, a
                    // single click brings the window to the front.
                    val now = SystemClock.uptimeMillis()
                    if (lastTitleTapTask == activeTaskId && now - lastTitleTapAt < 380) {
                        if (pressOnFullscreen) {
                            val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
                            if (task != null) {
                                exitFullscreen(
                                    task,
                                    restoreBounds.remove(task.taskId) ?: defaultRect(videoW, videoH)
                                )
                            }
                        } else {
                            toggleMaximize(activeTaskId)
                        }
                        lastTitleTapAt = 0
                    } else {
                        lastTitleTapAt = now
                        lastTitleTapTask = activeTaskId
                        shell.toFront(activeTaskId)
                    }
                } else if (target != null) {
                    val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
                    if (task != null) {
                        // Dragged to the top edge (snap-maximise): remember where it
                        // came from so the title-bar button can bring it back.
                        if (isMaximized(target, videoW, videoH)) {
                            restoreBounds[task.taskId] = task.bounds
                        }
                        shell.resize(task.taskId, target)
                        optimistic[task.taskId] = target to SystemClock.uptimeMillis() + 1500
                    }
                } else if (rect != null) {
                    optimistic[activeTaskId] = rect to SystemClock.uptimeMillis() + 1500
                }
            }
            MODE_RESIZE -> {
                val rect = draftRect
                if (moved && rect != null) {
                    shell.resize(activeTaskId, rect)
                    optimistic[activeTaskId] = rect to SystemClock.uptimeMillis() + 1500
                }
            }
            MODE_NONE -> {
                // A button click only needs the release to land inside the button's
                // hot zone: a slightly wobbly tap must not be lost, and a pointer
                // that slid off the button cancels the action. Any real swipe
                // (clickCancelled) cancels it as well — a finger that moved was
                // steering the pointer, not tapping.
                if (!clickCancelled && pressBtn != BTN_NONE && activeTaskId >= 0 &&
                    pressBtnZone?.contains(vx, vy) == true
                ) {
                    val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
                    when (pressBtn) {
                        BTN_CLOSE -> task?.let { closing ->
                            // 乐观隐藏：不等下一次 dumpsys 轮询 / am stop-app 生效，
                            // 被关闭包的所有窗口标题栏与任务栏图标立即消失。
                            val now = SystemClock.uptimeMillis()
                            for (t in snap.tasks) {
                                if (t.packageName == closing.packageName) {
                                    closingTasks[t.taskId] = now + CLOSE_HIDE_MS
                                    optimistic.remove(t.taskId)
                                    restoreBounds.remove(t.taskId)
                                }
                            }
                            shell.close(closing.packageName)
                        }
                        BTN_FULL -> toggleFullscreen(activeTaskId)
                        BTN_MAX -> {
                            // In a fullscreen bar "maximise" leaves fullscreen at
                            // full-window size; in a window it toggles maximise.
                            if (task != null && isFullscreenOf(task, snap, SystemClock.uptimeMillis())) {
                                exitFullscreen(task, fullRect(videoW, videoH))
                            } else {
                                toggleMaximize(activeTaskId)
                            }
                        }
                        BTN_MIN -> minimizeTask(activeTaskId)
                    }
                }
                if (!clickCancelled && pressedItem >= 0) {
                    handleTaskbarItem(pressedItem, snap)
                }
                if (!clickCancelled && pressedApp >= 0) {
                    val apps = apps()
                    if (pressedApp < apps.size) {
                        shell.launch(apps[pressedApp].pkg)
                    }
                    drawerOpen = false
                } else if (drawerOpen && drawerPressOutside && !clickCancelled && !moved) {
                    // A clean tap outside the drawer closes it; a swipe does not.
                    drawerOpen = false
                }
                if (!clickCancelled && pressedRecent >= 0) {
                    val t = recentTasks(snap).getOrNull(pressedRecent)
                    if (t != null) {
                        // 点当前正在前台的任务只关面板，不要把它最小化。
                        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId
                        if (t.taskId != focusedId) activateTask(t, snap)
                    }
                    recentsOpen = false
                } else if (recentsOpen && recentsPressOutside && !clickCancelled && !moved) {
                    recentsOpen = false
                }
            }
        }

        clearPress()
        return clickThrough
    }

    /** Edge mask under the pointer (1 left, 2 top, 4 right, 8 bottom), 0 = plain arrow. */
    fun resizeCursorMask(): Int = hoverResizeMask

    /** Highlights the button under the pointer; called from the viewer's pointer tick. */
    /** Returns true when the overlay needs a repaint (hover / reveal state changed). */
    fun updateHover(vx: Float, vy: Float): Boolean {
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        var found: Int? = null
        var taskId = -1
        var resizeMask = 0
        val wasBar = fsBarVisible
        val wasTaskbar = fsTaskbarVisible

        val fs = fullscreenTop(snap)
        if (fs != null) {
            updateFullscreenReveal(fs, vx, vy, now)
            if (fsBarVisible) {
                val btn = hitButton(fsBarRect(), vx, vy)
                if (btn != BTN_NONE) {
                    found = buttonIndex(btn)
                    taskId = fs.taskId
                }
            }
        } else {
            fsBarVisible = false
            fsTaskbarVisible = false
            for (task in appWindows(snap)) {
                if (isFullscreenOf(task, snap, now)) continue
                val b = boundsOf(task, now)
                val bar = titleBarRect(b)
                // 缩放热区在窗口外框外侧：指针在窗口外面紧贴边缘时显示缩放光标。
                val outerMask = edgeHit(b, vx, vy)
                if (outerMask != 0 && !coveredByAbove(snap, task, outerFrame(b))) {
                    resizeMask = outerMask
                    break
                }
                if (inTitleBar(b, bar, vx, vy)) {
                    if (!coveredByAbove(snap, task, bar)) {
                        val btn = hitButton(bar, vx, vy)
                        if (btn != BTN_NONE) {
                            found = buttonIndex(btn)
                            taskId = task.taskId
                        }
                    }
                    break
                }
            }
        }
        var changed = fsBarVisible != wasBar || fsTaskbarVisible != wasTaskbar
        if (found != hoverButton || taskId != hoverTaskId) {
            hoverButton = found
            hoverTaskId = taskId
            changed = true
        }
        if (resizeMask != hoverResizeMask) {
            hoverResizeMask = resizeMask
            changed = true
        }
        return changed
    }

    /**
     * Fullscreen keeps the screen clean: chrome only appears when the pointer
     * visits the top edge (title bar) or the bottom edge (taskbar), and goes away
     * shortly after it leaves.
     */
    private fun updateFullscreenReveal(fs: DexTask, vx: Float, vy: Float, now: Long) {
        val zone = REVEAL_ZONE * unit()

        if (vy <= zone) {
            fsBarVisible = true
            fsBarSeenAt = now
        }
        if (vy >= vh - zone) {
            fsTaskbarVisible = true
            fsTaskbarSeenAt = now
        }
        if (fsBarVisible) {
            if (fsBarRect().contains(vx, vy)) fsBarSeenAt = now
            // Keep the bar while its window is being dragged out of fullscreen.
            val dragging = mode != MODE_NONE && activeTaskId == fs.taskId
            if (!dragging && now - fsBarSeenAt > REVEAL_LINGER_MS) fsBarVisible = false
        }
        if (fsTaskbarVisible) {
            if (taskbarRect().contains(vx, vy)) fsTaskbarSeenAt = now
            if (now - fsTaskbarSeenAt > REVEAL_LINGER_MS) fsTaskbarVisible = false
        }
    }

    private fun buttonIndex(btn: Int): Int = when (btn) {
        BTN_CLOSE -> 0
        BTN_FULL -> 1
        BTN_MAX -> 2
        else -> 3
    }

    private var lastApplyAt = 0L

    private fun applyIfDue(rect: Rect) {
        val now = SystemClock.uptimeMillis()
        if (now - lastApplyAt < APPLY_INTERVAL_MS) return
        lastApplyAt = now
        if (activeTaskId < 0) return
        shell.resize(activeTaskId, rect)
        optimistic[activeTaskId] = rect to now + 1500
    }

    private fun snapTarget(vy: Float, vx: Float, videoW: Int, videoH: Int): Rect? {
        val zone = 26f * unit()
        val top = barHeight().toInt()
        val usableH = (videoH - taskbarHeight() - taskbarMargin()).roundToInt()
        if (vy < zone) return Rect(0, top, videoW, usableH)
        if (vx < zone) return Rect(0, top, videoW / 2, usableH)
        if (vx > videoW - zone) return Rect(videoW / 2, top, videoW, usableH)
        return null
    }

    private fun resizeRect(
        base: Rect, mask: Int, dx: Float, dy: Float, videoW: Int, videoH: Int,
    ): Rect {
        val u = unit()
        val minW = 320 * u
        val minH = 220 * u
        val topMin = barHeight()
        var l = base.left.toFloat()
        var t = base.top.toFloat()
        var r = base.right.toFloat()
        var b = base.bottom.toFloat()
        if (mask and 1 != 0) l = (l + dx).coerceIn(0f, r - minW)
        if (mask and 2 != 0) t = (t + dy).coerceIn(topMin, b - minH)
        if (mask and 4 != 0) r = (r + dx).coerceIn(l + minW, videoW.toFloat())
        if (mask and 8 != 0) b = (b + dy).coerceIn(t + minH, usableBottom())
        return Rect(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt())
    }

    /** 整个窗口（标题栏顶边到窗口底边）的外框，供缩放命中/遮挡判断。 */
    private fun outerFrame(b: Rect): RectF =
        RectF(b.left.toFloat(), b.top - barHeight(), b.right.toFloat(), b.bottom.toFloat())

    /**
     * 缩放的边缘热区：贴在窗口**外框外侧**，宽度与以前一样是 edgeSlop()。
     * 以前热区画在窗口内部 16u，窗口里靠边的按钮/内容会被缩放光标和点击占掉；
     * 现在只有指针在窗口外紧贴边（上/左/右/下，含四角）时才是缩放。
     */
    private fun edgeHit(b: Rect, vx: Float, vy: Float): Int {
        val e = edgeSlop()
        val left = b.left.toFloat()
        val right = b.right.toFloat()
        val top = b.top - barHeight()
        val bottom = b.bottom.toFloat()
        var mask = 0
        val inX = vx >= left - e && vx <= right + e
        val inY = vy >= top - e && vy <= bottom + e
        if (inX && vy >= top - e && vy < top) mask = mask or 2
        if (inY && vy > bottom && vy <= bottom + e) mask = mask or 8
        if (vx >= left - e && vx < left && vy >= top - e && vy <= bottom + e) mask = mask or 1
        if (vx > right && vx <= right + e && vy >= top - e && vy <= bottom + e) mask = mask or 4
        return mask
    }

    private fun hitButton(bar: RectF, vx: Float, vy: Float): Int {
        val rects = buttonRects(bar)
        for (idx in 0 until 4) {
            if (hitZone(rects[idx]).contains(vx, vy)) {
                return when (idx) {
                    0 -> BTN_CLOSE
                    1 -> BTN_FULL
                    2 -> BTN_MAX
                    else -> BTN_MIN
                }
            }
        }
        return BTN_NONE
    }

    private fun hitZoneFor(bar: RectF, btn: Int): RectF =
        hitZone(buttonRects(bar)[buttonIndex(btn)])

    private fun hitTaskbar(vx: Float, vy: Float, snap: DexSnapshot): Int {
        val items = taskbarItems(snap)
        for ((index, item) in items.withIndex()) {
            if (item.rect.contains(vx, vy)) return index
        }
        return -1
    }

    private fun hitDrawer(vx: Float, vy: Float): Int {
        val apps = apps()
        val bar = taskbarRect()
        val u = unit()
        val cols = DRAWER_COLS
        val cell = 132 * u
        val rows = ((apps.size + cols - 1) / cols).coerceAtMost(DRAWER_ROWS)
        val panelBottom = bar.top - 10 * u
        val panelTop = panelBottom - (rows * cell + 18 * u)
        val startX = bar.left + 10 * u
        val startY = panelTop + 9 * u
        for ((index, _) in apps.withIndex()) {
            val r = index / cols
            val c = index % cols
            if (r >= rows) break
            val cellRect = RectF(
                startX + c * cell, startY + r * cell,
                startX + (c + 1) * cell, startY + (r + 1) * cell
            )
            if (cellRect.contains(vx, vy)) return index
        }
        return -1
    }

    /**
     * A taskbar click only raises an app or shows the desktop. Closing stays on the
     * window's ✕ — a hold gesture on a touchpad is too easy to trigger by accident
     * and silently killed apps.
     */
    private fun handleTaskbarItem(index: Int, snap: DexSnapshot) {
        val items = taskbarItems(snap)
        val item = items.getOrNull(index) ?: return
        when (item.kind) {
            KIND_ALL_APPS -> {
                drawerOpen = !drawerOpen
                if (drawerOpen) recentsOpen = false
            }
            KIND_TASK -> {
                val task = item.task ?: return
                activateTask(task, snap)
            }
            KIND_CLOCK -> if (fullscreenTop(snap) == null) shell.showHome()
            KIND_BACK -> onNavBack?.invoke()
            KIND_HOME -> {
                if (fullscreenTop(snap) != null) exitAllFullscreen(snap)
                shell.showHome()
            }
            KIND_RECENTS -> {
                recentsOpen = !recentsOpen
                if (recentsOpen) drawerOpen = false
            }
        }
    }

    /** 把任务提到前台；全屏任务按现有规则尽量还原成窗口（任务栏与最近任务共用）。 */
    private fun activateTask(task: DexTask, snap: DexSnapshot) {
        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId
        Log.i(TAG, "taskbar tap: task=${task.taskId} focused=$focusedId")
        if (task.taskId == focusedId) {
            // Clicking the focused app's icon hides it — only that window.
            minimizeTask(task.taskId)
        } else if (!task.freeform || isFullscreenOf(task, snap, SystemClock.uptimeMillis())) {
            // A true-fullscreen task lives below the always-on-top freeform
            // layer and can never rise again. If the app already has a window,
            // raise that one; otherwise bring the fullscreen app back as a
            // window — exactly once (a fresh window task then becomes the
            // app's taskbar icon).
            val now = SystemClock.uptimeMillis()
            val window = appWindows(snap).firstOrNull {
                it.packageName == task.packageName && it.taskId != task.taskId &&
                    it.freeform && !isFullscreenOf(it, snap, now)
            }
            val blocked = snap.tasks.any { it.visible && it.freeform && it.taskId != task.taskId }
            if (window != null) {
                showTask(window.taskId)
            } else if (!blocked) {
                // Nothing freeform (always-on-top) is in the way — e.g. the app
                // was minimised from fullscreen and the desktop is a fullscreen
                // task too: a plain toFront restores it in place, fullscreen and
                // without reloading.
                showTask(task.taskId)
            } else {
                Log.i(TAG, "taskbar tap: fullscreen task ${task.taskId} -> window")
                hiddenTasks.remove(task.taskId)
                val target = restoreBounds.remove(task.taskId) ?: defaultRect(snap.width, snap.height)
                exitFullscreen(task, target)
            }
        } else {
            showTask(task.taskId)
        }
    }

    /**
     * What "maximised" means here: the display above the taskbar, below the title-bar
     * strip. The top starts at [barHeight] so the bar sits above the window content
     * instead of painting over the app's own top row.
     */
    private fun fullRect(videoW: Int, videoH: Int): Rect =
        Rect(0, barHeight().toInt(), videoW, (videoH - taskbarHeight() - taskbarMargin()).roundToInt())

    /** A window to fall back on when there is no remembered size. */
    private fun defaultRect(videoW: Int, videoH: Int): Rect {
        val w = (videoW * 0.66f).roundToInt()
        val h = (videoH * 0.72f).roundToInt()
        val x = (videoW - w) / 2
        val topMin = barHeight().toInt()
        val y = ((videoH - h) / 2 - taskbarMargin()).roundToInt().coerceAtLeast(topMin)
        return Rect(x, y, x + w, y + h)
    }

    private fun isMaximized(b: Rect, videoW: Int, videoH: Int): Boolean {
        val full = fullRect(videoW, videoH)
        return abs(b.left - full.left) <= 3 && abs(b.top - full.top) <= 3 &&
            abs(b.right - full.right) <= 3 && abs(b.bottom - full.bottom) <= 3
    }

    /**
     * Maximise / restore. The state is derived from the live bounds (not from a flag),
     * so it does not matter whether the window got there by the button, by a double
     * click or by dragging it to the top edge.
     */
    private fun toggleMaximize(taskId: Int) {
        val snap = shell.snapshot
        val task = snap.tasks.firstOrNull { it.taskId == taskId } ?: return
        val videoW = snap.width
        val videoH = snap.height
        val current = boundsOf(task, SystemClock.uptimeMillis())
        val target = if (isMaximized(current, videoW, videoH)) {
            restoreBounds.remove(taskId) ?: defaultRect(videoW, videoH)
        } else {
            restoreBounds[taskId] = Rect(current)
            fullRect(videoW, videoH)
        }
        shell.resize(taskId, target)
        optimistic[taskId] = target to SystemClock.uptimeMillis() + 1500
    }

    /**
     * ⛶: real fullscreen — a windowing-mode change, not a resize.
     *
     * This is what the user actually wants: only outside multi-window mode do apps
     * enable their own fullscreen affordances (Bilibili's player ignores its
     * bottom-right button entirely while the window is freeform), and only then do
     * their layouts render as a true full screen.
     *
     * It is one-way on this ROM (see [DexShell.enterTrueFullscreen]); leaving it is
     * handled by [exitFullscreen], which explains that instead of pretending. The
     * reversible "fill the screen but stay a window" job belongs to □ (maximise).
     */
    private fun toggleFullscreen(taskId: Int) {
        val snap = shell.snapshot
        val task = snap.tasks.firstOrNull { it.taskId == taskId } ?: return
        val videoW = snap.width
        val videoH = snap.height
        val now = SystemClock.uptimeMillis()
        val current = boundsOf(task, now)
        if (isFullscreenBounds(current, videoW, videoH)) {
            exitAllFullscreen(snap)
            return
        }
        restoreBounds[taskId] = Rect(current)
        shell.enterTrueFullscreen(taskId)
        optimistic[taskId] = Rect(0, 0, videoW, videoH) to now + 2500
    }

    private fun exitFullscreen(task: DexTask, target: Rect) {
        shell.exitFullscreen(task.taskId, task.packageName, target)
        optimistic[task.taskId] = target to SystemClock.uptimeMillis() + 3000
    }

    /**
     * Turns ⛶ into a true windowing-mode fullscreen: in-app fullscreen buttons work
     * there (Bilibili's player ignores its own while the window is freeform).
     * One-way on this ROM — see [DexShell.enterTrueFullscreen].
     */
    fun enterTrueFullscreen(): Boolean {
        val task = shell.snapshot.tasks.firstOrNull { it.taskId == activeTaskId }
            ?: return false
        restoreBounds[task.taskId] = Rect(boundsOf(task, SystemClock.uptimeMillis()))
        shell.enterTrueFullscreen(task.taskId)
        optimistic[task.taskId] =
            Rect(0, 0, shell.snapshot.width, shell.snapshot.height) to
            SystemClock.uptimeMillis() + 2500
        return true
    }

    /** Tasks hidden behind the desktop by [minimizeTask] until they are restored. */
    private val hiddenTasks = HashSet<Int>()

    /** 点了 ✕、正在等 `am stop-app` 生效的任务 → 乐观隐藏截止时间（uptimeMillis）。 */
    private val closingTasks = HashMap<Int, Long>()

    private fun isClosing(taskId: Int): Boolean {
        val until = closingTasks[taskId] ?: return false
        if (SystemClock.uptimeMillis() <= until) return true
        closingTasks.remove(taskId)
        return false
    }

    /** 任务从快照消失后清掉它的关闭记录；仍在快照里的保留到超时或消失。 */
    private fun pruneClosing(snap: DexSnapshot) {
        if (closingTasks.isEmpty()) return
        val ids = snap.tasks.map { it.taskId }.toHashSet()
        closingTasks.keys.retainAll(ids)
    }

    /**
     * Minimises one window: the desktop goes to the front covering everything, then
     * every other shown window is raised back above it — only [taskId] stays hidden.
     * The hidden set is tracked here instead of trusting the (stale) snapshot, so
     * minimising window B never pops a previously minimised window A back up.
     */
    fun minimizeTask(taskId: Int) {
        val snap = shell.snapshot
        // 全屏档期间不能最小化：全屏任务是独占位，回桌面会让层级混在一起。
        if (fullscreenTop(snap) != null) return
        pruneHidden(snap)
        hiddenTasks.add(taskId)
        val others = appWindows(snap)
            .filter { it.taskId != taskId && it.taskId !in hiddenTasks }
            .map { it.taskId }
        shell.minimizeTask(taskId, others)
    }

    fun showTask(taskId: Int) {
        hiddenTasks.remove(taskId)
        shell.toFront(taskId)
    }

    /** A hidden task that now sits above the desktop (shown again) is no longer hidden. */
    private fun pruneHidden(snap: DexSnapshot) {
        if (hiddenTasks.isEmpty()) return
        val ids = snap.tasks.map { it.taskId }.toHashSet()
        hiddenTasks.retainAll(ids)
        val launcherIdx = snap.tasks.indexOfFirst { it.packageName == context.packageName }
        if (launcherIdx < 0) return
        for (i in 0 until launcherIdx) {
            val t = snap.tasks[i]
            if (t.visible && !t.home) hiddenTasks.remove(t.taskId)
        }
    }

    /** Package of the front-most app window; null when the desktop is in front. */
    fun frontPackage(): String? {
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        val top = appWindows(snap).firstOrNull() ?: return null
        if (isFullscreenOf(top, snap, now)) return top.packageName
        return if (coveredByAbove(snap, top, RectF(boundsOf(top, now)))) null else top.packageName
    }

    /** Alt+Tab without a remote desktop in front: raise the next window. */
    fun cycleWindows() {
        val snap = shell.snapshot
        val list = appWindows(snap)
        if (list.size < 2) return
        val next = list[1]
        val now = SystemClock.uptimeMillis()
        if (!next.freeform || isFullscreenOf(next, snap, now)) {
            val blocked = snap.tasks.any { it.visible && it.freeform && it.taskId != next.taskId }
            if (!blocked) {
                showTask(next.taskId)
                return
            }
            val target = restoreBounds.remove(next.taskId) ?: defaultRect(snap.width, snap.height)
            exitFullscreen(next, target)
        } else {
            showTask(next.taskId)
        }
    }

    /** Esc while an app is fullscreen: leave fullscreen with the remembered bounds. */
    fun exitFullscreenFromKeyboard(): Boolean {
        val snap = shell.snapshot
        if (fullscreenTop(snap) == null) return false
        exitAllFullscreen(snap)
        return true
    }

    /**
     * "全屏档" is an all-or-nothing mode: entering fullscreen moves the desktop and
     * every visible window into the fullscreen layer (freeform = always-on-top would
     * cover a fullscreen app), so leaving it moves every fullscreen task back to a
     * window together — never a half-fullscreen mix.
     */
    private fun exitAllFullscreen(snap: DexSnapshot) {
        val now = SystemClock.uptimeMillis()
        val targets = snap.tasks.filter {
            !it.home && !it.freeform && it.packageName != context.packageName
        }
        val fallback = defaultRect(snap.width, snap.height)
        for (t in targets) {
            val target = restoreBounds.remove(t.taskId) ?: fallback
            exitFullscreen(t, target)
        }
        // A fullscreen app that the snapshot did not list yet (just entered): make
        // sure the top one is handled too.
        fullscreenTop(snap)?.let { fs ->
            if (targets.none { it.taskId == fs.taskId }) {
                exitFullscreen(fs, restoreBounds.remove(fs.taskId) ?: fallback)
            }
        }
        hiddenTasks.clear()
    }

    // -- App data -------------------------------------------------------------------

    private fun iconFor(pkg: String): Bitmap? {
        if (iconCache.containsKey(pkg)) return iconCache[pkg]
        val bmp = try {
            drawableToBitmap(context.packageManager.getApplicationIcon(pkg), 96)
        } catch (e: Exception) {
            null
        }
        iconCache[pkg] = bmp
        return bmp
    }

    private fun labelFor(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val label = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
        labelCache[pkg] = label
        return label
    }

    private fun apps(): List<AppEntry> {
        appList?.let { return it }
        val pm = context.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .map {
                val pkg = it.activityInfo.packageName
                AppEntry(it.loadLabel(pm).toString(), pkg, iconFor(pkg))
            }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        appList = list
        Log.i(TAG, "app drawer: ${list.size} apps")
        return list
    }

    private fun drawableToBitmap(drawable: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(c)
        return bmp
    }

}
