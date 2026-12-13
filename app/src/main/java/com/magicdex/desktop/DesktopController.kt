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

        /** Pointer travel before a press turns into a drag, in video px. */
        private const val SLOP = 14f

        /**
         * Moving this far while a button / taskbar icon is pressed cancels the click:
         * the finger was moving the pointer, not tapping. Matches the pad engine's
         * own tap threshold (~24 pad px at default sensitivity).
         */
        private const val CLICK_CANCEL_SLOP = 40f

        private const val TITLE_BAR_H = 52f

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
        private const val DRAWER_ROWS = 3
        private const val APPLY_INTERVAL_MS = 60L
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

    private var drawerOpen = false
    private var pressedApp = -1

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
    private fun taskbarHeight() = 58f * unit()
    private fun taskbarMargin() = 12f * unit()
    private fun edgeSlop() = (9f * unit()).coerceAtLeast(6f)

    private fun taskbarRect(): RectF {
        val h = taskbarHeight()
        val m = taskbarMargin()
        return RectF(m, vh - h - m, vw - m, vh - m)
    }

    private fun titleBarRect(b: Rect): RectF {
        val h = barHeight()
        val top = (b.top - h).coerceAtLeast(1f * unit())
        return RectF(b.left.toFloat(), top, b.right.toFloat(), top + h)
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
            it.bounds.width() > 0 && it.bounds.height() > 0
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

    private fun updateTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        scale = min(viewW / vw, viewH / vh)
        offX = (viewW - vw * scale) / 2f
        offY = (viewH - vh * scale) / 2f
    }

    /** Maps a point in a view that shows the video onto video coordinates. */
    fun toVideo(x: Float, y: Float, viewW: Int, viewH: Int): Pair<Float, Float> {
        updateTransform(viewW, viewH)
        if (scale <= 0f) return 0f to 0f
        return (x - offX) / scale to (y - offY) / scale
    }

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
        drawSnapPreview(canvas)
        // A fullscreen app owns the whole screen: no taskbar, no drawer.
        if (fs == null) {
            drawTaskbar(canvas, snap, cursor)
            if (drawerOpen) drawDrawer(canvas, snap, cursor)
        }

        cursor?.let { drawCursor(canvas, it.first, it.second) }
        canvas.restore()
    }

    private fun drawWindows(canvas: Canvas, snap: DexSnapshot, now: Long, fs: DexTask?) {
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
            // Hidden behind something above (the desktop after a minimize, another
            // window): no bar — it would float at a fake position on screen.
            if (coveredByAbove(snap, task, bar)) continue
            val focused = task.taskId == focusedId
            val active = task.taskId == activeTaskId && mode != MODE_NONE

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
        }

        // Resize affordance: a small grip on the bottom-right corner of the focused
        // window, so the user can find the edge hits.
        if (fs == null) list.firstOrNull()?.let { task ->
            val b = boundsOf(task, now)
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

    /** First-seen order of taskbar tasks, so icons never jump around on activation. */
    private val taskbarOrder = HashMap<Int, Int>()
    private var taskbarOrderNext = 0

    private fun taskbarTasks(snap: DexSnapshot): List<DexTask> {
        val apps = snap.tasks.filter {
            !it.home && it.packageName != context.packageName
        }
        val present = apps.map { it.taskId }.toHashSet()
        taskbarOrder.keys.retainAll(present)
        for (task in apps) {
            if (!taskbarOrder.containsKey(task.taskId)) {
                taskbarOrder[task.taskId] = taskbarOrderNext++
            }
        }
        return apps.sortedBy { taskbarOrder[it.taskId] ?: Int.MAX_VALUE }
    }

    private fun taskbarItems(snap: DexSnapshot): List<BarItem> {
        val bar = taskbarRect()
        val u = unit()
        val items = ArrayList<BarItem>()
        val inset = 8 * u
        var x = bar.left + inset
        val btn = bar.height() * 0.66f

        items.add(
            BarItem(
                KIND_ALL_APPS,
                RectF(x, bar.centerY() - btn / 2, x + btn, bar.centerY() + btn / 2),
                null
            )
        )
        x += btn + 10 * u

        // Every app task on the display, visible or hidden behind the desktop: a
        // minimised window has to stay reachable from the taskbar. Icons keep the
        // order apps were first seen in — z-order changes must not reshuffle them.
        val apps = taskbarTasks(snap)
        val clockWidth = 60 * u
        val limit = bar.right - inset - clockWidth
        for (task in apps) {
            val icon = bar.height() * 0.72f
            if (x + icon > limit) break
            items.add(
                BarItem(KIND_TASK, RectF(x, bar.centerY() - icon / 2, x + icon, bar.centerY() + icon / 2), task)
            )
            x += icon + 8 * u
        }

        items.add(
            BarItem(
                KIND_CLOCK,
                RectF(bar.right - inset - clockWidth, bar.top, bar.right - inset, bar.bottom),
                null
            )
        )
        return items
    }

    private fun drawTaskbar(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val bar = taskbarRect()
        val u = unit()

        fill.color = 0x1A000000
        canvas.drawRoundRect(
            RectF(bar.left, bar.top + 3 * u, bar.right, bar.bottom + 3 * u),
            bar.height() / 2.6f, bar.height() / 2.6f, fill
        )
        fill.color = 0xF0141720.toInt()
        canvas.drawRoundRect(bar, bar.height() / 2.6f, bar.height() / 2.6f, fill)
        stroke.color = 0x22FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(bar, bar.height() / 2.6f, bar.height() / 2.6f, stroke)

        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId ?: -1
        val items = taskbarItems(snap)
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
                    boldText.textSize = 15 * u
                    boldText.color = 0xFFE4E8EF.toInt()
                    val label = "$hh:$mm"
                    canvas.drawText(
                        label, 0, label.length,
                        item.rect.right - boldText.measureText(label),
                        item.rect.centerY() - (boldText.descent() + boldText.ascent()) / 2f,
                        boldText
                    )
                }
            }
        }
    }

    // -- App drawer ----------------------------------------------------------------

    private fun drawDrawer(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val apps = apps()
        if (apps.isEmpty()) return
        val bar = taskbarRect()
        val u = unit()
        val cols = DRAWER_COLS
        val cell = 104 * u
        val rows = ((apps.size + cols - 1) / cols).coerceAtMost(DRAWER_ROWS)
        val panelBottom = bar.top - 10 * u
        val panelTop = panelBottom - (rows * cell + 18 * u)
        val panel = RectF(bar.left, panelTop, bar.right, panelBottom)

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
            val iconSize = 42 * u
            val iconRect = RectF(
                cellRect.centerX() - iconSize / 2, cellRect.top + 14 * u,
                cellRect.centerX() + iconSize / 2, cellRect.top + 14 * u + iconSize
            )
            val icon = app.icon
            if (icon != null) {
                canvas.drawBitmap(icon, null, iconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(iconRect, 9 * u, 9 * u, fill)
            }
            text.textSize = 12.5f * u
            text.color = if (hovered) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
            val label = TextUtils.ellipsize(
                app.label, text, cellRect.width() - 10 * u, TextUtils.TruncateAt.END
            )
            canvas.drawText(
                label.toString(), 0, label.length,
                cellRect.centerX() - text.measureText(label.toString()) / 2f,
                cellRect.top + 14 * u + iconSize + 16 * u, text
            )
        }
    }

    private fun drawCursor(canvas: Canvas, vx: Float, vy: Float) {
        val u = unit()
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
        edgeMask = 0
        // A new press owns the gesture: drop any stale selection from a lost release.
        pressedItem = -1
        pressedApp = -1
        pressBtn = BTN_NONE
        pressBtnZone = null

        if (drawerOpen) {
            // A press never closes the drawer — the finger may be starting a swipe to
            // reach it. Only a clean tap outside closes (see release()).
            pressedApp = hitDrawer(vx, vy)
            drawerPressOutside = pressedApp < 0
            return PressResult.CONSUMED
        }

        val fs = fullscreenTop(snap)

        // Taskbar first: it floats above every window. A fullscreen app hides it
        // completely — it must never steal clicks at the bottom of the screen.
        if (fs == null && taskbarRect().contains(vx, vy)) {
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
            if (bar.contains(vx, vy) && !coveredByAbove(snap, task, bar)) {
                return pressTitleBar(task, bar, snap, vx, vy, now, padMode, fullscreen = false)
            }
            if (b.contains(vx.toInt(), vy.toInt()) && !coveredByAbove(snap, task, RectF(b))) {
                val mask = edgeHit(b, vx, vy)
                if (mask != 0) {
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
                var left = startRect.left + dx
                var top = startRect.top + dy
                val w = startRect.width()
                val h = startRect.height()
                left = left.coerceIn(-w * 0.35f, maxW - w * 0.65f)
                top = top.coerceIn(-h * 0.25f, maxH - h * 0.5f)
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
                applyIfDue(r)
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
        edgeMask = 0
        draftRect = null
        snapPreview = null
        padPending = false
        pendingEngageOnMove = false
        pressWasDoubled = false
        pressOnFullscreen = false
        clickCancelled = false
        drawerPressOutside = false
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
                draftRect?.let { optimistic[activeTaskId] = it to SystemClock.uptimeMillis() + 1500 }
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
                        BTN_CLOSE -> task?.let { shell.close(it.packageName) }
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
                        BTN_MIN -> shell.showHome()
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
            }
        }

        clearPress()
        return clickThrough
    }

    /** Highlights the button under the pointer; called from the viewer's pointer tick. */
    fun updateHover(vx: Float, vy: Float) {
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        var found: Int? = null
        var taskId = -1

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
            for (task in appWindows(snap)) {
                if (isFullscreenOf(task, snap, now)) continue
                val bar = titleBarRect(boundsOf(task, now))
                if (bar.contains(vx, vy)) {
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
        if (found != hoverButton || taskId != hoverTaskId) {
            hoverButton = found
            hoverTaskId = taskId
        }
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
        if (fsBarVisible) {
            if (fsBarRect().contains(vx, vy)) fsBarSeenAt = now
            // Keep the bar while its window is being dragged out of fullscreen.
            val dragging = mode != MODE_NONE && activeTaskId == fs.taskId
            if (!dragging && now - fsBarSeenAt > REVEAL_LINGER_MS) fsBarVisible = false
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
        val usableH = (videoH - taskbarHeight() - taskbarMargin()).roundToInt()
        if (vy < zone) return Rect(0, 0, videoW, usableH)
        if (vx < zone) return Rect(0, 0, videoW / 2, usableH)
        if (vx > videoW - zone) return Rect(videoW / 2, 0, videoW, usableH)
        return null
    }

    private fun resizeRect(
        base: Rect, mask: Int, dx: Float, dy: Float, videoW: Int, videoH: Int,
    ): Rect {
        val u = unit()
        val minW = 320 * u
        val minH = 220 * u
        var l = base.left.toFloat()
        var t = base.top.toFloat()
        var r = base.right.toFloat()
        var b = base.bottom.toFloat()
        if (mask and 1 != 0) l = (l + dx).coerceIn(0f, r - minW)
        if (mask and 2 != 0) t = (t + dy).coerceIn(0f, b - minH)
        if (mask and 4 != 0) r = (r + dx).coerceIn(l + minW, videoW.toFloat())
        if (mask and 8 != 0) b = (b + dy).coerceIn(t + minH, videoH.toFloat())
        return Rect(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt())
    }

    private fun edgeHit(b: Rect, vx: Float, vy: Float): Int {
        val e = edgeSlop()
        var mask = 0
        if (vx - b.left <= e) mask = mask or 1
        if (vy - b.top <= e) mask = mask or 2
        if (b.right - vx <= e) mask = mask or 4
        if (b.bottom - vy <= e) mask = mask or 8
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
        val cell = 104 * u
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
            KIND_ALL_APPS -> drawerOpen = !drawerOpen
            KIND_TASK -> {
                val task = item.task ?: return
                val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId
                Log.i(TAG, "taskbar tap: task=${task.taskId} focused=$focusedId")
                if (task.taskId == focusedId) {
                    // Clicking the focused app's icon hides it — same as DeX.
                    shell.showHome()
                } else {
                    shell.toFront(task.taskId)
                }
            }
            KIND_CLOCK -> shell.showHome()
        }
    }

    /** What "maximised" means here: the whole display above the taskbar. */
    private fun fullRect(videoW: Int, videoH: Int): Rect =
        Rect(0, 0, videoW, (videoH - taskbarHeight() - taskbarMargin()).roundToInt())

    /** A window to fall back on when there is no remembered size. */
    private fun defaultRect(videoW: Int, videoH: Int): Rect {
        val w = (videoW * 0.66f).roundToInt()
        val h = (videoH * 0.72f).roundToInt()
        val x = (videoW - w) / 2
        val y = ((videoH - h) / 2 - taskbarMargin()).roundToInt().coerceAtLeast(0)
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
            exitFullscreen(task, restoreBounds.remove(taskId) ?: defaultRect(videoW, videoH))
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

    /** Esc while an app is fullscreen: leave fullscreen with the remembered bounds. */
    fun exitFullscreenFromKeyboard(): Boolean {
        val snap = shell.snapshot
        val fs = fullscreenTop(snap) ?: return false
        exitFullscreen(fs, restoreBounds.remove(fs.taskId) ?: defaultRect(snap.width, snap.height))
        return true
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

    fun isDrawerOpen() = drawerOpen
}
