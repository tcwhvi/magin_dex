package com.magicdex.desktop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.icu.text.Transliterator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.KeyEvent
import java.nio.charset.Charset
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The desktop shell: window chrome, taskbar, scrollable/searchable app drawer,
 * multi-window Alt+Tab HUD, and cursor wake locator pulse drawn *over* the DeX video.
 *
 * Performance & UX enhancements:
 * - Zero-allocation hot `draw()` path (scratch Rect/RectF pool, pooled BarItems,
 *   minute-level cached clock strings, cached ellipsized labels).
 * - Full hover dirty-tracking across title-bar buttons, resize edges, taskbar items,
 *   app drawer cells, and recents rows.
 * - Background `preloadExecutor` pre-warming app icons, labels, and Pinyin search keys
 *   with live `ACTION_PACKAGE_*` invalidation.
 * - Unbounded wheel/two-finger-scrollable App Drawer with instant English & Chinese
 *   Pinyin-initial type-to-search.
 * - True N-window `Alt+Tab` / `Alt+Shift+Tab` HUD switcher plus `Win+Arrows`, `Win+D`,
 *   and `Alt+F4` desktop window management shortcuts.
 * - Expanding cyan locator pulse ring around the remote cursor upon waking from black screen.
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

        private const val SLOP = 14f
        private const val CLICK_CANCEL_SLOP = 40f
        private const val TITLE_BAR_H = 42f
        private const val FS_BAR_WIDTH = 0.38f
        private const val BTN_SIZE = 40f
        private const val BTN_GAP = 6f
        private const val BTN_MARGIN = 12f
        private const val BTN_HIT_PAD = 6f
        private const val REVEAL_ZONE = 10f
        private const val REVEAL_LINGER_MS = 1_400L

        private const val DRAWER_COLS = 8
        private const val DRAWER_VISIBLE_ROWS = 4
        private const val APPLY_INTERVAL_MS = 60L
        private const val CLOSE_HIDE_MS = 4_000L
        private const val CURSOR_PULSE_MS = 560L
        private const val ALT_TAB_TIMEOUT_MS = 2_400L

        private const val WEEKDAY_CHARS = "日一二三四五六"

        private val GB2312_BOUNDARIES = intArrayOf(
            0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
            0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
            0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
        )
        private val GB2312_INITIALS = charArrayOf(
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h',
            'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q',
            'r', 's', 't', 'w', 'x', 'y', 'z'
        )
    }

    enum class PressResult {
        NONE,
        CONSUMED,
        ARM_MOVE,
        ARM_RESIZE,
    }

    private class MutableBarItem {
        var kind: Int = KIND_ALL_APPS
        val rect: RectF = RectF()
        var task: DexTask? = null
    }

    private data class AppEntry(
        val label: String,
        val pkg: String,
        val icon: Bitmap?,
        val searchLower: String,
        val pinyinFull: String,
        val pinyinInitials: String,
    )

    private var vw = 1920f
    private var vh = 1080f
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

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

    private var padPending = false
    private var pendingEngageOnMove = false
    private var pressWasDoubled = false
    private var pressOnFullscreen = false
    private var clickCancelled = false
    private var drawerPressOutside = false

    private var fsBarVisible = false
    private var fsBarSeenAt = 0L
    private var fsTaskbarVisible = false
    private var fsTaskbarSeenAt = 0L

    private var drawerOpen = false
    private var pressedApp = -1
    private var drawerScrollPx = 0f
    private var drawerQuery = ""
    private var cachedFilteredQuery: String? = null
    private var cachedFilteredSource: List<AppEntry>? = null
    private var cachedFilteredApps: List<AppEntry> = emptyList()

    var onDrawerOpenChanged: ((Boolean) -> Unit)? = null
    var onChromeDirty: (() -> Unit)? = null

    private var recentsOpen = false
    private var pressedRecent = -1
    private var recentsPressOutside = false

    private var altTabActive = false
    private var altTabTasks: List<DexTask> = emptyList()
    private var altTabIndex = 0
    private var altTabLastStepAt = 0L

    private val showDesktopSavedIds = ArrayList<Int>()
    private var cursorPulseStartMs = 0L

    var onNavBack: (() -> Unit)? = null

    private var lastTitleTapAt = 0L
    private var lastTitleTapTask = -1
    private var lastHoverVX = -1f
    private var lastHoverVY = -1f

    private val optimistic = HashMap<Int, Pair<Rect, Long>>()
    private val restoreBounds = HashMap<Int, Rect>()

    private val iconCache = ConcurrentHashMap<String, Bitmap>()
    private val missingIcons = ConcurrentHashMap.newKeySet<String>()
    private val labelCache = ConcurrentHashMap<String, String>()
    @Volatile
    private var appList: List<AppEntry>? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val preloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "magicdex-app-preload").apply { isDaemon = true }
    }
    @Volatile
    private var disposed = false

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val pkg = intent?.data?.schemeSpecificPart
            if (!pkg.isNullOrEmpty()) {
                iconCache.remove(pkg)
                missingIcons.remove(pkg)
                labelCache.remove(pkg)
            }
            ellipsizeCache.clear()
            preloadAppsAsync()
        }
    }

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
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrow = Path()

    private val tmpTaskbarRect = RectF()
    private val tmpTitleBarRect = RectF()
    private val tmpFsBarRect = RectF()
    private val tmpShadowRect = RectF()
    private val tmpActiveFrame = RectF()
    private val tmpIconRect = RectF()
    private val tmpBtnRects = Array(4) { RectF() }
    private val tmpGlyphRect = RectF()
    private val tmpDraftRectF = RectF()
    private val tmpPillRect = RectF()
    private val tmpPillShadow = RectF()
    private val tmpIndicatorRect = RectF()
    private val tmpPanelRect = RectF()
    private val tmpRowRect = RectF()
    private val tmpCellRect = RectF()
    private val tmpCellInnerRect = RectF()
    private val tmpSearchRect = RectF()
    private val tmpScrollTrack = RectF()
    private val tmpScrollThumb = RectF()
    private val tmpOuterFrame = RectF()
    private val tmpCoverCheckInt = Rect()
    private val tmpBarInt = Rect()
    private val tmpCoversList = ArrayList<Rect>(4)

    private val barItemPool = ArrayList<MutableBarItem>(24)
    private val activeBarItems = ArrayList<MutableBarItem>(24)
    private val shownTasksScratch = ArrayList<DexTask>(16)

    private var cachedClockMinute = -1L
    private var cachedClockUnit = -1f
    private var cachedClockTime = ""
    private var cachedClockDate = ""
    private var cachedClockTimeHalfW = 0f
    private var cachedClockDateHalfW = 0f

    private val ellipsizeCache = HashMap<String, String>(128)

    private var hoverButton: Int? = null
    private var hoverTaskId = -1
    private var hoverResizeMask = 0
    private var hoverTaskbarIdx = -1
    private var hoverDrawerIdx = -1
    private var hoverRecentIdx = -1

    init {
        registerPackageReceiver()
        preloadAppsAsync()
    }

    private fun registerPackageReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(packageReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(packageReceiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "registerPackageReceiver failed", e)
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        try {
            context.unregisterReceiver(packageReceiver)
        } catch (_: Exception) {
        }
        preloadExecutor.shutdownNow()
    }

    fun isDrawerOpen(): Boolean = drawerOpen

    private fun setDrawerOpen(open: Boolean) {
        if (drawerOpen == open) return
        drawerOpen = open
        drawerScrollPx = 0f
        drawerQuery = ""
        cachedFilteredQuery = null
        hoverDrawerIdx = -1
        if (open) recentsOpen = false
        onDrawerOpenChanged?.invoke(open)
    }

    fun triggerCursorPulse() {
        cursorPulseStartMs = SystemClock.uptimeMillis()
    }

    fun hasActiveTimers(nowMs: Long): Boolean {
        if (cursorPulseStartMs > 0L && nowMs - cursorPulseStartMs <= CURSOR_PULSE_MS) return true
        if (altTabActive) return true
        if (fsBarVisible || fsTaskbarVisible) return true
        return false
    }

    fun tickTimers(nowMs: Long): Boolean {
        var dirty = false
        if (cursorPulseStartMs > 0L) {
            if (nowMs - cursorPulseStartMs <= CURSOR_PULSE_MS) {
                dirty = true
            } else {
                cursorPulseStartMs = 0L
                dirty = true
            }
        }
        if (altTabActive && nowMs - altTabLastStepAt > ALT_TAB_TIMEOUT_MS) {
            commitAltTab()
            dirty = true
        }
        if (fsBarVisible || fsTaskbarVisible) {
            val fs = fullscreenTop(shell.snapshot)
            if (fs == null) {
                fsBarVisible = false
                fsTaskbarVisible = false
                dirty = true
            } else {
                val wasBar = fsBarVisible
                val wasTb = fsTaskbarVisible
                if (lastHoverVX >= 0f) {
                    updateFullscreenReveal(fs, lastHoverVX, lastHoverVY, nowMs)
                }
                if (wasBar != fsBarVisible || wasTb != fsTaskbarVisible) {
                    dirty = true
                }
            }
        }
        return dirty
    }

    // -- Geometry -------------------------------------------------------------------

    private fun unit() = vh / 1080f
    private fun barHeight() = TITLE_BAR_H * unit()
    private fun taskbarHeight() = 56f * unit()
    private fun taskbarMargin() = 12f * unit()
    private fun usableBottom() = vh - taskbarHeight() - taskbarMargin()
    private fun edgeSlop() = (16f * unit()).coerceAtLeast(10f)

    private fun taskbarRect(out: RectF = tmpTaskbarRect): RectF {
        val h = taskbarHeight()
        val m = taskbarMargin()
        out.set(m, vh - h - m, vw - m, vh - m)
        return out
    }

    private fun titleBarRect(b: Rect, out: RectF = tmpTitleBarRect): RectF {
        val h = barHeight()
        val top = b.top - h
        out.set(b.left.toFloat(), top, b.right.toFloat(), top + h)
        return out
    }

    private fun inTitleBar(b: Rect, bar: RectF, vx: Float, vy: Float): Boolean {
        if (bar.contains(vx, vy)) return true
        if (b.top >= barHeight()) return false
        if (vx < b.left || vx > b.right) return false
        return vy >= maxOf(b.top.toFloat(), 0f) && vy < b.top + barHeight()
    }

    private fun fillButtonRects(bar: RectF, out: Array<RectF> = tmpBtnRects): Array<RectF> {
        val u = unit()
        val size = BTN_SIZE * u
        val gap = BTN_GAP * u
        var right = bar.right - BTN_MARGIN * u
        val cy = bar.centerY()
        for (i in 0 until 4) {
            out[i].set(right - size, cy - size / 2f, right, cy + size / 2f)
            right -= size + gap
        }
        return out
    }

    private fun hitZoneCopy(r: RectF): RectF {
        val pad = BTN_HIT_PAD * unit()
        return RectF(r).apply { inset(-pad, -pad) }
    }

    private fun containsInHitZone(r: RectF, vx: Float, vy: Float): Boolean {
        val pad = BTN_HIT_PAD * unit()
        return vx >= r.left - pad && vx <= r.right + pad &&
            vy >= r.top - pad && vy <= r.bottom + pad
    }

    private fun boundsOf(task: DexTask, now: Long): Rect {
        val o = optimistic[task.taskId]
        if (o != null && now < o.second) return o.first
        return task.bounds
    }

    private fun appWindows(snap: DexSnapshot): List<DexTask> = snap.tasks.filter {
        it.visible && !it.minimized && !it.home && it.packageName != context.packageName &&
            it.bounds.width() > 0 && it.bounds.height() > 0 &&
            it.taskId !in hiddenTasks && !isClosing(it.taskId)
    }

    private fun switchableTasks(snap: DexSnapshot): List<DexTask> {
        val visible = appWindows(snap)
        val visIds = visible.map { it.taskId }.toHashSet()
        val hidden = snap.tasks.filter {
            !it.home && it.packageName != context.packageName &&
                !isClosing(it.taskId) && it.taskId !in visIds
        }
        return visible + hidden
    }

    private fun isFullscreenBounds(b: Rect, w: Int, h: Int): Boolean =
        abs(b.left) <= 3 && abs(b.top) <= 3 &&
            abs(b.right - w) <= 3 && abs(b.bottom - h) <= 3

    private fun isFullscreenOf(t: DexTask, snap: DexSnapshot, now: Long): Boolean =
        isFullscreenBounds(boundsOf(t, now), snap.width, snap.height)

    private fun fullscreenTop(snap: DexSnapshot): DexTask? {
        val top = appWindows(snap).firstOrNull() ?: return null
        return top.takeIf { isFullscreenOf(it, snap, SystemClock.uptimeMillis()) }
    }

    private fun fsBarRect(out: RectF = tmpFsBarRect): RectF {
        val w = vw * FS_BAR_WIDTH
        val x = (vw - w) / 2f
        out.set(x, 0f, x + w, barHeight())
        return out
    }

    private fun coveredByAbove(snap: DexSnapshot, task: DexTask, rect: RectF): Boolean {
        val idx = snap.tasks.indexOfFirst { it.taskId == task.taskId }
        if (idx <= 0) return false
        tmpCoverCheckInt.set(
            rect.left.toInt(), rect.top.toInt(),
            rect.right.toInt(), rect.bottom.toInt()
        )
        val now = SystemClock.uptimeMillis()
        for (i in 0 until idx) {
            val above = snap.tasks[i]
            if (!above.visible || above.minimized) continue
            if (boundsOf(above, now).contains(tmpCoverCheckInt)) return true
        }
        return false
    }

    private fun fillCoverRectsAbove(snap: DexSnapshot, task: DexTask, rect: RectF, out: MutableList<Rect>) {
        out.clear()
        val idx = snap.tasks.indexOfFirst { it.taskId == task.taskId }
        if (idx <= 0) return
        tmpCoverCheckInt.set(
            rect.left.toInt(), rect.top.toInt(),
            rect.right.toInt(), rect.bottom.toInt()
        )
        val now = SystemClock.uptimeMillis()
        for (i in 0 until idx) {
            val above = snap.tasks[i]
            if (!above.visible || above.minimized) continue
            val b = boundsOf(above, now)
            if (Rect.intersects(b, tmpCoverCheckInt)) out.add(b)
        }
    }

    private fun updateTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        scale = min(viewW / vw, viewH / vh)
        offX = (viewW - vw * scale) / 2f
        offY = (viewH - vh * scale) / 2f
    }

    private fun ellipsizedLabel(raw: String, paint: TextPaint, maxWidth: Float): String {
        val wBucket = (maxWidth * 0.5f).toInt()
        val sBucket = paint.textSize.toInt()
        if (paint.measureText(raw) <= maxWidth) return raw
        val key = "$raw|$wBucket|$sBucket"
        ellipsizeCache[key]?.let { return it }
        if (ellipsizeCache.size >= 256) ellipsizeCache.clear()
        val res = TextUtils.ellipsize(raw, paint, maxWidth, TextUtils.TruncateAt.END).toString()
        ellipsizeCache[key] = res
        return res
    }

    // -- Drawing --------------------------------------------------------------------

    fun draw(
        canvas: Canvas,
        viewW: Int,
        viewH: Int,
        cursor: Pair<Float, Float>?,
        drawSoftwareCursor: Boolean = false,
    ) {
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

        if (fs == null || fsTaskbarVisible) {
            drawTaskbar(canvas, snap, cursor)
            if (drawerOpen) drawDrawer(canvas, cursor)
            if (recentsOpen) drawRecents(canvas, snap, cursor)
        }

        if (altTabActive) {
            drawAltTabHud(canvas)
        }

        if (cursor != null) {
            drawCursorPulse(canvas, cursor.first, cursor.second, now)
            if (drawSoftwareCursor) {
                drawCursor(canvas, cursor.first, cursor.second)
            }
        }
        canvas.restore()
    }

    private fun drawCursorPulse(canvas: Canvas, vx: Float, vy: Float, now: Long) {
        val start = cursorPulseStartMs
        if (start <= 0L) return
        val elapsed = now - start
        if (elapsed !in 0L..CURSOR_PULSE_MS) return
        val t = (elapsed.toFloat() / CURSOR_PULSE_MS).coerceIn(0f, 1f)
        val u = unit()
        val ease = 1f - (1f - t) * (1f - t)
        val radiusOuter = (12f + 46f * ease) * u
        val alphaOuter = ((1f - t) * 210f).toInt().coerceIn(0, 255)

        stroke.color = (alphaOuter shl 24) or 0x5EC2FF
        stroke.strokeWidth = (2.8f * (1f - 0.4f * t)) * u
        canvas.drawCircle(vx, vy, radiusOuter, stroke)

        val alphaFill = ((1f - t) * 58f).toInt().coerceIn(0, 255)
        fill.color = (alphaFill shl 24) or 0x5EC2FF
        canvas.drawCircle(vx, vy, radiusOuter * 0.55f, fill)
    }

    private fun drawWindows(canvas: Canvas, snap: DexSnapshot, now: Long, fs: DexTask?) {
        pruneClosing(snap)
        val list = appWindows(snap)
        if (list.isEmpty()) return

        val focusedId = list.firstOrNull()?.taskId ?: -1
        val u = unit()
        val fsIndex = if (fs != null) list.indexOfFirst { it.taskId == fs.taskId } else -1
        val top = if (fsIndex >= 0) fsIndex else list.size - 1

        for (i in top downTo 0) {
            val task = list[i]
            if (isFullscreenOf(task, snap, now)) continue
            val b = boundsOf(task, now)
            val bar = titleBarRect(b, tmpTitleBarRect)
            fillCoverRectsAbove(snap, task, bar, tmpCoversList)
            tmpBarInt.set(bar.left.toInt(), bar.top.toInt(), bar.right.toInt(), bar.bottom.toInt())
            var fullyCovered = false
            for (k in 0 until tmpCoversList.size) {
                if (tmpCoversList[k].contains(tmpBarInt)) {
                    fullyCovered = true
                    break
                }
            }
            if (fullyCovered) continue
            val focused = task.taskId == focusedId
            val active = task.taskId == activeTaskId && mode != MODE_NONE

            val clipSave = canvas.save()
            if (tmpCoversList.isNotEmpty()) {
                canvas.clipRect(bar)
                for (k in 0 until tmpCoversList.size) {
                    canvas.clipOutRect(tmpCoversList[k])
                }
            }

            fill.color = 0x33000000
            tmpShadowRect.set(bar.left - 2 * u, bar.top + 2 * u, bar.right + 2 * u, bar.bottom + 4 * u)
            canvas.drawRoundRect(tmpShadowRect, 10 * u, 10 * u, fill)

            fill.color = if (focused) 0xF22C313C.toInt() else 0xF2262A33.toInt()
            canvas.drawRoundRect(bar, 10 * u, 10 * u, fill)

            stroke.color = if (focused) 0x40FFFFFF else 0x1AFFFFFF
            stroke.strokeWidth = 1f * u
            canvas.drawLine(bar.left + 10 * u, bar.top + 0.5f, bar.right - 10 * u, bar.top + 0.5f, stroke)

            drawTaskIconAndTitle(canvas, task, bar, u, focused)
            drawWindowButtons(canvas, bar, u, focused, fullscreenBar = false, task.taskId)

            if (active) {
                stroke.color = 0xCC4C8DFF.toInt()
                stroke.strokeWidth = 2f * u
                tmpActiveFrame.set(b.left + 1 * u, bar.top, b.right - 1 * u, b.bottom - 1 * u)
                canvas.drawRoundRect(tmpActiveFrame, 8 * u, 8 * u, stroke)
            }
            canvas.restoreToCount(clipSave)
        }

        if (fs == null) list.firstOrNull()?.let { task ->
            val b = boundsOf(task, now)
            tmpActiveFrame.set(b)
            if (coveredByAbove(snap, task, tmpActiveFrame)) return@let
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

    private fun drawFullscreenBar(canvas: Canvas, task: DexTask) {
        val u = unit()
        val bar = fsBarRect(tmpFsBarRect)
        fill.color = 0x55000000
        tmpShadowRect.set(bar.left, bar.top, bar.right, bar.bottom + 5 * u)
        canvas.drawRoundRect(tmpShadowRect, 0f, 0f, fill)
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
        val cy = bar.centerY()
        tmpIconRect.set(iconX, cy - iconSize / 2f, iconX + iconSize, cy + iconSize / 2f)
        val icon = iconFor(task.packageName)
        if (icon != null) {
            canvas.drawBitmap(icon, null, tmpIconRect, iconPaint)
        } else {
            fill.color = 0xFF4C8DFF.toInt()
            canvas.drawRoundRect(tmpIconRect, 4 * u, 4 * u, fill)
        }

        val rects = fillButtonRects(bar, tmpBtnRects)
        val buttonsLeft = rects[3].left - 8 * u
        val titleX = iconX + iconSize + 8 * u
        val maxWidth = (buttonsLeft - titleX - 8 * u).coerceAtLeast(10f)
        text.textSize = 16 * u
        text.color = if (focused) 0xFFF1F3F7.toInt() else 0xFFB9BFCB.toInt()
        val label = ellipsizedLabel(labelFor(task.packageName), text, maxWidth)
        val baseline = cy - (text.descent() + text.ascent()) / 2f
        canvas.drawText(label, 0, label.length, titleX, baseline, text)
    }

    private fun drawWindowButtons(
        canvas: Canvas,
        bar: RectF,
        u: Float,
        focused: Boolean,
        fullscreenBar: Boolean,
        ownerTaskId: Int,
    ) {
        val rects = fillButtonRects(bar, tmpBtnRects)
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
            val cx = r.centerX()
            val cy = r.centerY()
            when (idx) {
                0 -> {
                    val d = 7 * u
                    canvas.drawLine(cx - d, cy - d, cx + d, cy + d, glyph)
                    canvas.drawLine(cx - d, cy + d, cx + d, cy - d, glyph)
                }
                1 -> {
                    val outer = 7 * u
                    val inner = 3.5f * u
                    val from = if (fullscreenBar) inner else outer
                    val to = if (fullscreenBar) outer else inner
                    for (sx in -1..1 step 2) {
                        for (sy in -1..1 step 2) {
                            canvas.drawLine(cx + sx * to, cy + sy * from, cx + sx * from, cy + sy * from, glyph)
                            canvas.drawLine(cx + sx * from, cy + sy * to, cx + sx * from, cy + sy * from, glyph)
                        }
                    }
                }
                2 -> {
                    tmpGlyphRect.set(cx - 7 * u, cy - 7 * u, cx + 7 * u, cy + 7 * u)
                    canvas.drawRoundRect(tmpGlyphRect, 2.5f * u, 2.5f * u, glyph)
                }
                else -> canvas.drawLine(cx - 8 * u, cy, cx + 8 * u, cy, glyph)
            }
        }
    }

    private fun drawResizeDraft(canvas: Canvas) {
        if (mode != MODE_RESIZE) return
        val r = draftRect ?: return
        val u = unit()
        fill.color = 0x224C8DFF
        tmpDraftRectF.set(r.left + 2 * u, r.top + 2 * u, r.right - 2 * u, r.bottom - 2 * u)
        canvas.drawRoundRect(tmpDraftRectF, 8 * u, 8 * u, fill)
        stroke.color = 0xCC4C8DFF.toInt()
        stroke.strokeWidth = 2f * u
        tmpDraftRectF.set(r.left + 1 * u, r.top + 1 * u, r.right - 1 * u, r.bottom - 1 * u)
        canvas.drawRoundRect(tmpDraftRectF, 8 * u, 8 * u, stroke)
    }

    private fun drawSnapPreview(canvas: Canvas) {
        val preview = snapPreview ?: return
        val u = unit()
        tmpDraftRectF.set(
            preview.left + 4 * u, preview.top + 4 * u,
            preview.right - 4 * u, preview.bottom - 4 * u
        )
        fill.color = 0x334C8DFF
        canvas.drawRoundRect(tmpDraftRectF, 10 * u, 10 * u, fill)
        stroke.color = 0xAA4C8DFF.toInt()
        stroke.strokeWidth = 1.5f * u
        canvas.drawRoundRect(tmpDraftRectF, 10 * u, 10 * u, stroke)
    }

    private var snapPreview: Rect? = null

    private val taskbarOrder = HashMap<String, Int>()
    private var taskbarOrderNext = 0

    private fun taskbarTasks(snap: DexSnapshot): List<DexTask> {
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

    private fun obtainPooledBarItem(index: Int): MutableBarItem {
        while (barItemPool.size <= index) {
            barItemPool.add(MutableBarItem())
        }
        return barItemPool[index]
    }

    private fun buildTaskbarItems(snap: DexSnapshot): List<MutableBarItem> {
        val bar = taskbarRect(tmpTaskbarRect)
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

        var width = inset + btn + afterBtn + clockW + navTotal + inset
        shownTasksScratch.clear()
        val maxWidth = (vw - 2 * bar.left).coerceAtLeast(200f)
        for (task in apps) {
            if (width + icon + appGap > maxWidth) break
            shownTasksScratch.add(task)
            width += icon + appGap
        }
        var x = ((vw - width) / 2f).coerceAtLeast(bar.left) + inset
        val cy = bar.centerY()

        activeBarItems.clear()
        var poolIdx = 0

        val allAppsItem = obtainPooledBarItem(poolIdx++)
        allAppsItem.kind = KIND_ALL_APPS
        allAppsItem.rect.set(x, cy - btn / 2f, x + btn, cy + btn / 2f)
        allAppsItem.task = null
        activeBarItems.add(allAppsItem)
        x += btn + afterBtn

        for (i in 0 until shownTasksScratch.size) {
            val task = shownTasksScratch[i]
            val item = obtainPooledBarItem(poolIdx++)
            item.kind = KIND_TASK
            item.rect.set(x, cy - icon / 2f, x + icon, cy + icon / 2f)
            item.task = task
            activeBarItems.add(item)
            x += icon + appGap
        }

        val clockItem = obtainPooledBarItem(poolIdx++)
        clockItem.kind = KIND_CLOCK
        clockItem.rect.set(x, bar.top, x + clockW, bar.bottom)
        clockItem.task = null
        activeBarItems.add(clockItem)
        x += clockW + beforeNav

        val navKinds = intArrayOf(KIND_BACK, KIND_HOME, KIND_RECENTS)
        for (kind in navKinds) {
            val navItem = obtainPooledBarItem(poolIdx++)
            navItem.kind = kind
            navItem.rect.set(x, cy - nav / 2f, x + nav, cy + nav / 2f)
            navItem.task = null
            activeBarItems.add(navItem)
            x += nav + navGap
        }
        return activeBarItems
    }

    private fun ensureClockCache(u: Float) {
        val minuteKey = System.currentTimeMillis() / 60_000L
        if (minuteKey == cachedClockMinute && abs(u - cachedClockUnit) < 0.001f) return
        cachedClockMinute = minuteKey
        cachedClockUnit = u
        val cal = Calendar.getInstance()
        val hh = cal.get(Calendar.HOUR_OF_DAY)
        val mm = cal.get(Calendar.MINUTE)
        cachedClockTime = "${if (hh < 10) "0$hh" else "$hh"}:${if (mm < 10) "0$mm" else "$mm"}"
        val wk = WEEKDAY_CHARS[(cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
        cachedClockDate = "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日 周$wk"

        boldText.textSize = 15 * u
        cachedClockTimeHalfW = boldText.measureText(cachedClockTime) / 2f
        text.textSize = 10 * u
        cachedClockDateHalfW = text.measureText(cachedClockDate) / 2f
    }

    private fun drawTaskbar(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val bar = taskbarRect(tmpTaskbarRect)
        val u = unit()
        val items = buildTaskbarItems(snap)
        val inset = 12 * u
        val firstLeft = items.firstOrNull()?.rect?.left ?: bar.left
        val lastRight = items.lastOrNull()?.rect?.right ?: bar.right
        tmpPillRect.set(firstLeft - inset, bar.top, lastRight + inset, bar.bottom)

        fill.color = 0x1A000000
        tmpPillShadow.set(tmpPillRect.left, tmpPillRect.top + 3 * u, tmpPillRect.right, tmpPillRect.bottom + 3 * u)
        val pillR = tmpPillRect.height() / 2.6f
        canvas.drawRoundRect(tmpPillShadow, pillR, pillR, fill)
        fill.color = 0xF0141720.toInt()
        canvas.drawRoundRect(tmpPillRect, pillR, pillR, fill)
        stroke.color = 0x22FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(tmpPillRect, pillR, pillR, stroke)

        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId ?: -1
        for (index in 0 until items.size) {
            val item = items[index]
            val hovered = cursor != null && item.rect.contains(cursor.first, cursor.second)
            when (item.kind) {
                KIND_ALL_APPS -> {
                    if (hovered || pressedItem == index || drawerOpen) {
                        fill.color = if (drawerOpen) 0x384C8DFF else 0x26FFFFFF
                        canvas.drawRoundRect(item.rect, 8 * u, 8 * u, fill)
                    }
                    glyph.color = if (hovered || drawerOpen) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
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
                        tmpIndicatorRect.set(
                            item.rect.centerX() - w / 2f, bar.bottom - 5 * u,
                            item.rect.centerX() + w / 2f, bar.bottom - 2 * u
                        )
                        canvas.drawRoundRect(tmpIndicatorRect, 2 * u, 2 * u, fill)
                    }
                }
                KIND_CLOCK -> {
                    ensureClockCache(u)
                    val cx = item.rect.centerX()
                    boldText.textSize = 15 * u
                    boldText.color = 0xFFE4E8EF.toInt()
                    canvas.drawText(
                        cachedClockTime, 0, cachedClockTime.length,
                        cx - cachedClockTimeHalfW,
                        item.rect.centerY() - 2 * u, boldText
                    )
                    text.textSize = 10 * u
                    text.color = 0xFFB9BFCB.toInt()
                    canvas.drawText(
                        cachedClockDate, 0, cachedClockDate.length,
                        cx - cachedClockDateHalfW,
                        item.rect.centerY() + 13 * u, text
                    )
                }
                KIND_BACK, KIND_HOME, KIND_RECENTS -> {
                    val activePanel = item.kind == KIND_RECENTS && recentsOpen
                    if (hovered || pressedItem == index || activePanel) {
                        fill.color = if (activePanel) 0x384C8DFF else 0x26FFFFFF
                        canvas.drawRoundRect(item.rect, 8 * u, 8 * u, fill)
                    }
                    glyph.color = if (hovered || activePanel) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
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
                            arrow.moveTo(cx + wdt / 2f, cy - half)
                            arrow.lineTo(cx - wdt / 2f, cy)
                            arrow.lineTo(cx + wdt / 2f, cy + half)
                            arrow.close()
                            canvas.drawPath(arrow, glyph)
                        }
                        KIND_HOME -> canvas.drawCircle(cx, cy, h * 0.20f, glyph)
                        KIND_RECENTS -> {
                            val s = h * 0.34f
                            tmpGlyphRect.set(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f)
                            canvas.drawRoundRect(tmpGlyphRect, h * 0.07f, h * 0.07f, glyph)
                        }
                    }
                }
            }
        }
    }

    // -- Recents (多任务) ------------------------------------------------------------

    private fun recentTasks(snap: DexSnapshot): List<DexTask> =
        snap.tasks.filter {
            !it.home && it.packageName != context.packageName && !isClosing(it.taskId)
        }.take(8)

    private fun fillRecentsPanel(tasksCount: Int, out: RectF = tmpPanelRect): RectF? {
        if (tasksCount <= 0) return null
        val bar = taskbarRect(tmpTaskbarRect)
        val u = unit()
        val rowH = 54 * u
        val w = 340 * u
        val panelH = tasksCount * rowH + 16 * u
        val bottom = bar.top - 10 * u
        val left = (bar.right - w).coerceAtLeast(bar.left)
        out.set(left, bottom - panelH, left + w, bottom)
        return out
    }

    private fun drawRecents(canvas: Canvas, snap: DexSnapshot, cursor: Pair<Float, Float>?) {
        val tasks = recentTasks(snap)
        val panel = fillRecentsPanel(tasks.size, tmpPanelRect) ?: return
        val u = unit()
        val rowH = 54 * u
        fill.color = 0xFF141821.toInt()
        canvas.drawRoundRect(panel, 16 * u, 16 * u, fill)
        stroke.color = 0x33FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(panel, 16 * u, 16 * u, stroke)

        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId ?: -1
        for (i in tasks.indices) {
            val task = tasks[i]
            val top = panel.top + 8 * u + i * rowH
            tmpRowRect.set(panel.left + 8 * u, top, panel.right - 8 * u, top + rowH)
            val hovered = cursor != null && tmpRowRect.contains(cursor.first, cursor.second)
            if (hovered || pressedRecent == i) {
                fill.color = 0x26FFFFFF
                canvas.drawRoundRect(tmpRowRect, 10 * u, 10 * u, fill)
            }
            val iconSize = 34 * u
            tmpIconRect.set(
                tmpRowRect.left + 10 * u, tmpRowRect.centerY() - iconSize / 2f,
                tmpRowRect.left + 10 * u + iconSize, tmpRowRect.centerY() + iconSize / 2f
            )
            val icon = iconFor(task.packageName)
            if (icon != null) {
                canvas.drawBitmap(icon, null, tmpIconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(tmpIconRect, 8 * u, 8 * u, fill)
            }
            text.textSize = 14 * u
            text.color = 0xFFE8EAED.toInt()
            val label = ellipsizedLabel(
                labelFor(task.packageName), text, (tmpRowRect.width() - 86 * u).coerceAtLeast(10f)
            )
            canvas.drawText(label, 0, label.length, tmpRowRect.left + 54 * u, tmpRowRect.centerY() + 5 * u, text)
            if (task.taskId == focusedId) {
                fill.color = 0xFF7FB0FF.toInt()
                canvas.drawCircle(tmpRowRect.right - 16 * u, tmpRowRect.centerY(), 4 * u, fill)
            }
        }
    }

    private fun hitRecents(vx: Float, vy: Float, snap: DexSnapshot): Int {
        val tasks = recentTasks(snap)
        val panel = fillRecentsPanel(tasks.size, tmpPanelRect) ?: return -1
        if (!panel.contains(vx, vy)) return -1
        val u = unit()
        val rowH = 54 * u
        for (i in tasks.indices) {
            val top = panel.top + 8 * u + i * rowH
            if (vx >= panel.left + 8 * u && vx <= panel.right - 8 * u && vy >= top && vy < top + rowH) {
                return i
            }
        }
        return -1
    }

    // -- Scrollable & Pinyin-searchable App Drawer ----------------------------------

    private fun filteredDrawerApps(): List<AppEntry> {
        val source = apps()
        val q = drawerQuery.trim().lowercase()
        if (q.isEmpty()) return source
        if (q == cachedFilteredQuery && source === cachedFilteredSource) {
            return cachedFilteredApps
        }
        val filtered = source.filter { entry ->
            entry.searchLower.contains(q) ||
                entry.pinyinInitials.contains(q) ||
                entry.pinyinFull.contains(q) ||
                entry.pkg.lowercase().contains(q)
        }
        cachedFilteredQuery = q
        cachedFilteredSource = source
        cachedFilteredApps = filtered
        return filtered
    }

    private fun fillDrawerGeometry(appsCount: Int): Float {
        val bar = taskbarRect(tmpTaskbarRect)
        val u = unit()
        val cell = 132 * u
        val searchH = 44 * u
        val headerPad = 12 * u
        val totalRows = max(1, (appsCount + DRAWER_COLS - 1) / DRAWER_COLS)
        val visRows = min(totalRows, DRAWER_VISIBLE_ROWS)
        val viewportH = visRows * cell
        val panelH = headerPad + searchH + 10 * u + viewportH + 14 * u
        val panelW = DRAWER_COLS * cell + 28 * u
        val panelBottom = bar.top - 10 * u
        val panelTop = panelBottom - panelH
        tmpPanelRect.set(bar.left, panelTop, min(vw - bar.left, bar.left + panelW), panelBottom)
        tmpSearchRect.set(
            tmpPanelRect.left + 14 * u,
            tmpPanelRect.top + headerPad,
            tmpPanelRect.right - 14 * u,
            tmpPanelRect.top + headerPad + searchH
        )
        val maxScroll = max(0f, (totalRows * cell) - viewportH)
        drawerScrollPx = drawerScrollPx.coerceIn(0f, maxScroll)
        return maxScroll
    }

    private fun drawDrawer(canvas: Canvas, cursor: Pair<Float, Float>?) {
        val allApps = apps()
        if (allApps.isEmpty()) return
        val matching = filteredDrawerApps()
        val maxScroll = fillDrawerGeometry(matching.size)
        val u = unit()
        val cell = 132 * u

        fill.color = 0xF5141821.toInt()
        canvas.drawRoundRect(tmpPanelRect, 16 * u, 16 * u, fill)
        stroke.color = 0x33FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(tmpPanelRect, 16 * u, 16 * u, stroke)

        val hasQuery = drawerQuery.isNotEmpty()
        fill.color = if (hasQuery) 0x334C8DFF else 0x1EFFFFFF
        canvas.drawRoundRect(tmpSearchRect, 11 * u, 11 * u, fill)
        stroke.color = if (hasQuery) 0x886FB3FF.toInt() else 0x26FFFFFF
        stroke.strokeWidth = 1f * u
        canvas.drawRoundRect(tmpSearchRect, 11 * u, 11 * u, stroke)

        text.textSize = 14f * u
        text.color = if (hasQuery) 0xFFFFFFFF.toInt() else 0x99CBD1DC.toInt()
        val prompt = if (hasQuery) {
            "搜索：$drawerQuery   （匹配 ${matching.size} 个，回车直达，Esc 清空）"
        } else {
            "全部应用（共 ${allApps.size} 个 · 滚轮/双指翻页，键盘直输名称或拼音首字母筛选）"
        }
        val promptText = ellipsizedLabel(prompt, text, tmpSearchRect.width() - 24 * u)
        val sBase = tmpSearchRect.centerY() - (text.descent() + text.ascent()) / 2f
        canvas.drawText(promptText, 0, promptText.length, tmpSearchRect.left + 12 * u, sBase, text)

        if (matching.isEmpty()) {
            text.textSize = 15f * u
            text.color = 0x99CBD1DC.toInt()
            val emptyMsg = "未找到匹配「$drawerQuery」的应用"
            val ew = text.measureText(emptyMsg)
            canvas.drawText(
                emptyMsg, 0, emptyMsg.length,
                tmpPanelRect.centerX() - ew / 2f,
                (tmpSearchRect.bottom + tmpPanelRect.bottom) / 2f,
                text
            )
            return
        }

        val viewportTop = tmpSearchRect.bottom + 8 * u
        val viewportBottom = tmpPanelRect.bottom - 12 * u
        val startX = tmpPanelRect.left + 10 * u

        val clipSave = canvas.save()
        canvas.clipRect(tmpPanelRect.left, viewportTop, tmpPanelRect.right, viewportBottom)

        for (index in matching.indices) {
            val r = index / DRAWER_COLS
            val c = index % DRAWER_COLS
            val top = viewportTop + r * cell - drawerScrollPx
            val bottom = top + cell
            if (bottom < viewportTop || top > viewportBottom) continue
            val app = matching[index]
            tmpCellRect.set(startX + c * cell, top, startX + (c + 1) * cell, bottom)
            val inViewport = cursor != null &&
                cursor.second in viewportTop..viewportBottom &&
                tmpCellRect.contains(cursor.first, cursor.second)
            val isTopQueryHit = hasQuery && index == 0
            if (inViewport || pressedApp == index || isTopQueryHit) {
                fill.color = when {
                    inViewport -> 0x33FFFFFF
                    isTopQueryHit -> 0x264C8DFF
                    else -> 0x22FFFFFF
                }
                tmpCellInnerRect.set(
                    tmpCellRect.left + 5 * u, tmpCellRect.top + 5 * u,
                    tmpCellRect.right - 5 * u, tmpCellRect.bottom - 5 * u
                )
                canvas.drawRoundRect(tmpCellInnerRect, 12 * u, 12 * u, fill)
            }
            val iconSize = 56 * u
            tmpIconRect.set(
                tmpCellRect.centerX() - iconSize / 2f, tmpCellRect.top + 16 * u,
                tmpCellRect.centerX() + iconSize / 2f, tmpCellRect.top + 16 * u + iconSize
            )
            val icon = app.icon ?: iconFor(app.pkg)
            if (icon != null) {
                canvas.drawBitmap(icon, null, tmpIconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(tmpIconRect, 9 * u, 9 * u, fill)
            }
            text.textSize = 15f * u
            text.color = if (inViewport || isTopQueryHit) 0xFFFFFFFF.toInt() else 0xFFCBD1DC.toInt()
            val label = ellipsizedLabel(app.label, text, tmpCellRect.width() - 10 * u)
            canvas.drawText(
                label, 0, label.length,
                tmpCellRect.centerX() - text.measureText(label) / 2f,
                tmpCellRect.top + 16 * u + iconSize + 19 * u, text
            )
        }
        canvas.restoreToCount(clipSave)

        if (maxScroll > 0.5f) {
            val trackH = (viewportBottom - viewportTop - 8 * u).coerceAtLeast(24 * u)
            val trackRight = tmpPanelRect.right - 5 * u
            tmpScrollTrack.set(trackRight - 4 * u, viewportTop + 4 * u, trackRight, viewportTop + 4 * u + trackH)
            fill.color = 0x18FFFFFF
            canvas.drawRoundRect(tmpScrollTrack, 2 * u, 2 * u, fill)

            val totalH = ((matching.size + DRAWER_COLS - 1) / DRAWER_COLS) * cell
            val visH = viewportBottom - viewportTop
            val thumbH = (trackH * (visH / totalH)).coerceIn(22 * u, trackH)
            val thumbTop = tmpScrollTrack.top + (trackH - thumbH) * (drawerScrollPx / maxScroll)
            tmpScrollThumb.set(tmpScrollTrack.left, thumbTop, tmpScrollTrack.right, thumbTop + thumbH)
            fill.color = 0x887FB0FF.toInt()
            canvas.drawRoundRect(tmpScrollThumb, 2 * u, 2 * u, fill)
        }
    }

    fun handleDesktopScroll(vx: Float, vy: Float, vScroll: Float): Boolean {
        if (!drawerOpen) return false
        val matching = filteredDrawerApps()
        val maxScroll = fillDrawerGeometry(matching.size)
        if (!tmpPanelRect.contains(vx, vy) && maxScroll <= 0f) return true
        if (maxScroll > 0f) {
            val step = 96f * unit()
            drawerScrollPx = (drawerScrollPx - vScroll * step).coerceIn(0f, maxScroll)
            if (lastHoverVX >= 0f) {
                hoverDrawerIdx = hitDrawer(lastHoverVX, lastHoverVY)
            }
        }
        return true
    }

    // -- Multi-window Alt+Tab HUD ---------------------------------------------------

    private fun drawAltTabHud(canvas: Canvas) {
        val list = altTabTasks
        if (list.isEmpty()) return
        val u = unit()
        val cardW = 136 * u
        val cardH = 128 * u
        val gap = 10 * u
        val pad = 18 * u
        val shown = min(list.size, 7)
        val startIdx = if (list.size <= shown) 0
        else (altTabIndex - shown / 2).coerceIn(0, list.size - shown)

        val panelW = shown * cardW + (shown - 1) * gap + pad * 2
        val panelH = cardH + pad * 2 + 24 * u
        tmpPanelRect.set(
            (vw - panelW) / 2f,
            (vh - panelH) / 2f,
            (vw + panelW) / 2f,
            (vh + panelH) / 2f
        )

        fill.color = 0xF2151A24.toInt()
        canvas.drawRoundRect(tmpPanelRect, 18 * u, 18 * u, fill)
        stroke.color = 0x44FFFFFF
        stroke.strokeWidth = 1.2f * u
        canvas.drawRoundRect(tmpPanelRect, 18 * u, 18 * u, stroke)

        var x = tmpPanelRect.left + pad
        val top = tmpPanelRect.top + pad
        for (offset in 0 until shown) {
            val idx = startIdx + offset
            val task = list[idx]
            val selected = idx == altTabIndex
            tmpCellRect.set(x, top, x + cardW, top + cardH)
            if (selected) {
                fill.color = 0x384C8DFF
                canvas.drawRoundRect(tmpCellRect, 14 * u, 14 * u, fill)
                stroke.color = 0xFF6FB3FF.toInt()
                stroke.strokeWidth = 2.2f * u
                canvas.drawRoundRect(tmpCellRect, 14 * u, 14 * u, stroke)
            } else {
                fill.color = 0x14FFFFFF
                canvas.drawRoundRect(tmpCellRect, 14 * u, 14 * u, fill)
            }

            val iconSize = 54 * u
            tmpIconRect.set(
                tmpCellRect.centerX() - iconSize / 2f, tmpCellRect.top + 16 * u,
                tmpCellRect.centerX() + iconSize / 2f, tmpCellRect.top + 16 * u + iconSize
            )
            val icon = iconFor(task.packageName)
            if (icon != null) {
                canvas.drawBitmap(icon, null, tmpIconRect, iconPaint)
            } else {
                fill.color = 0xFF4C8DFF.toInt()
                canvas.drawRoundRect(tmpIconRect, 10 * u, 10 * u, fill)
            }

            text.textSize = 14 * u
            text.color = if (selected) 0xFFFFFFFF.toInt() else 0xFFB9BFCB.toInt()
            val lbl = ellipsizedLabel(labelFor(task.packageName), text, cardW - 14 * u)
            canvas.drawText(
                lbl, 0, lbl.length,
                tmpCellRect.centerX() - text.measureText(lbl) / 2f,
                tmpCellRect.bottom - 18 * u, text
            )
            x += cardW + gap
        }

        val activeTask = list.getOrNull(altTabIndex)
        if (activeTask != null) {
            boldText.textSize = 13.5f * u
            boldText.color = 0xFFD6E4FF.toInt()
            val footer = "${labelFor(activeTask.packageName)}  (${altTabIndex + 1}/${list.size})"
            canvas.drawText(
                footer, 0, footer.length,
                tmpPanelRect.centerX() - boldText.measureText(footer) / 2f,
                tmpPanelRect.bottom - 11 * u, boldText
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

    // -- Keyboard Shortcuts & Drawer Search -----------------------------------------

    private var altTabSwallowedTabUp = false

    fun handleDesktopKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val meta = event.metaState
        val altOn = (meta and KeyEvent.META_ALT_ON) != 0
        val winOn = (meta and KeyEvent.META_META_ON) != 0
        val shiftOn = (meta and KeyEvent.META_SHIFT_ON) != 0
        val ctrlOn = (meta and KeyEvent.META_CTRL_ON) != 0

        if (keyCode == KeyEvent.KEYCODE_TAB && altOn && !ctrlOn && !winOn) {
            if (drawerOpen) setDrawerOpen(false)
            recentsOpen = false
            altTabSwallowedTabUp = true
            cycleWindows(reverse = shiftOn)
            onChromeDirty?.invoke()
            return true
        }
        if (altTabActive && keyCode == KeyEvent.KEYCODE_ESCAPE) {
            altTabActive = false
            altTabTasks = emptyList()
            onChromeDirty?.invoke()
            return true
        }

        if (drawerOpen && !altOn && !ctrlOn && !winOn) {
            when (keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (drawerQuery.isNotEmpty()) {
                        drawerQuery = ""
                        drawerScrollPx = 0f
                        cachedFilteredQuery = null
                    } else {
                        setDrawerOpen(false)
                    }
                    onChromeDirty?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_DEL -> {
                    if (drawerQuery.isNotEmpty()) {
                        drawerQuery = drawerQuery.dropLast(1)
                        drawerScrollPx = 0f
                        cachedFilteredQuery = null
                        onChromeDirty?.invoke()
                    }
                    return true
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    val topHit = filteredDrawerApps().firstOrNull()
                    if (topHit != null) {
                        shell.launch(topHit.pkg)
                        setDrawerOpen(false)
                        onChromeDirty?.invoke()
                    }
                    return true
                }
                else -> {
                    val ch = typedSearchChar(keyCode)
                    if (ch != null) {
                        drawerQuery += ch
                        drawerScrollPx = 0f
                        cachedFilteredQuery = null
                        onChromeDirty?.invoke()
                        return true
                    }
                }
            }
        }

        if (altOn && !ctrlOn && !winOn && keyCode == KeyEvent.KEYCODE_F4 && event.repeatCount == 0) {
            val snap = shell.snapshot
            val top = appWindows(snap).firstOrNull() ?: return false
            closeTaskOptimistically(top, snap)
            onChromeDirty?.invoke()
            return true
        }

        if (winOn && !altOn && !ctrlOn && event.repeatCount == 0) {
            val snap = shell.snapshot
            val videoW = snap.width
            val videoH = snap.height
            when (keyCode) {
                KeyEvent.KEYCODE_D -> {
                    toggleShowDesktop(snap)
                    onChromeDirty?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    snapFocusedWindow(snap, leftHalf = true)
                    onChromeDirty?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    snapFocusedWindow(snap, leftHalf = false)
                    onChromeDirty?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val top = appWindows(snap).firstOrNull() ?: return true
                    val now = SystemClock.uptimeMillis()
                    if (isFullscreenOf(top, snap, now)) {
                        exitFullscreen(top, fullRect(videoW, videoH))
                    } else if (!isMaximized(boundsOf(top, now), videoW, videoH)) {
                        toggleMaximize(top.taskId)
                    }
                    onChromeDirty?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val top = appWindows(snap).firstOrNull() ?: return true
                    val now = SystemClock.uptimeMillis()
                    val cur = boundsOf(top, now)
                    if (isFullscreenOf(top, snap, now)) {
                        exitFullscreen(top, restoreBounds.remove(top.taskId) ?: defaultRect(videoW, videoH))
                    } else if (isMaximized(cur, videoW, videoH) || isHalfSnapped(cur, videoW, videoH)) {
                        val target = restoreBounds.remove(top.taskId) ?: defaultRect(videoW, videoH)
                        shell.resize(top.taskId, target)
                        optimistic[top.taskId] = target to now + 1500
                    } else {
                        minimizeTask(top.taskId)
                    }
                    onChromeDirty?.invoke()
                    return true
                }
            }
        }
        return false
    }

    fun handleDesktopKeyUp(keyCode: Int, @Suppress("UNUSED_PARAMETER") event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_TAB && altTabSwallowedTabUp) {
            altTabSwallowedTabUp = false
            return true
        }
        if (altTabActive &&
            (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT)
        ) {
            commitAltTab()
            onChromeDirty?.invoke()
            // Return false so ViewerActivity still forwards the matching Alt UP to the virtual display.
            return false
        }
        return false
    }

    private fun typedSearchChar(keyCode: Int): Char? = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (keyCode - KeyEvent.KEYCODE_A))
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_0))
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0))
        KeyEvent.KEYCODE_SPACE -> if (drawerQuery.isNotEmpty()) ' ' else null
        KeyEvent.KEYCODE_PERIOD -> '.'
        KeyEvent.KEYCODE_MINUS -> '-'
        else -> null
    }

    private fun isHalfSnapped(b: Rect, videoW: Int, videoH: Int): Boolean {
        val top = barHeight().toInt()
        val usableH = (videoH - taskbarHeight() - taskbarMargin()).roundToInt()
        val topBottomMatch = abs(b.top - top) <= 4 && abs(b.bottom - usableH) <= 4
        if (!topBottomMatch) return false
        val leftHalf = abs(b.left) <= 4 && abs(b.right - videoW / 2) <= 6
        val rightHalf = abs(b.left - videoW / 2) <= 6 && abs(b.right - videoW) <= 4
        return leftHalf || rightHalf
    }

    private fun snapFocusedWindow(snap: DexSnapshot, leftHalf: Boolean) {
        val top = appWindows(snap).firstOrNull() ?: return
        val videoW = snap.width
        val videoH = snap.height
        val now = SystemClock.uptimeMillis()
        val cur = boundsOf(top, now)
        if (!isMaximized(cur, videoW, videoH) && !isHalfSnapped(cur, videoW, videoH) &&
            !isFullscreenBounds(cur, videoW, videoH)
        ) {
            restoreBounds[top.taskId] = Rect(cur)
        }
        val barTop = barHeight().toInt()
        val usableH = (videoH - taskbarHeight() - taskbarMargin()).roundToInt()
        val target = if (leftHalf) {
            Rect(0, barTop, videoW / 2, usableH)
        } else {
            Rect(videoW / 2, barTop, videoW, usableH)
        }
        if (isFullscreenOf(top, snap, now)) {
            exitFullscreen(top, target)
        } else {
            shell.resize(top.taskId, target)
            optimistic[top.taskId] = target to now + 1500
        }
    }

    private fun toggleShowDesktop(snap: DexSnapshot) {
        if (fullscreenTop(snap) != null) {
            exitAllFullscreen(snap)
            shell.showHome()
            return
        }
        if (frontPackage() != null) {
            val visible = appWindows(snap)
            showDesktopSavedIds.clear()
            for (i in visible.indices.reversed()) {
                showDesktopSavedIds.add(visible[i].taskId)
            }
            shell.showHome()
        } else if (showDesktopSavedIds.isNotEmpty()) {
            val aliveIds = snap.tasks.map { it.taskId }.toHashSet()
            val toRestore = showDesktopSavedIds.filter { it in aliveIds }
            showDesktopSavedIds.clear()
            for (id in toRestore) {
                showTask(id)
            }
        }
    }

    // -- Input ---------------------------------------------------------------------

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
        pressedItem = -1
        pressedApp = -1
        pressedRecent = -1
        pressBtn = BTN_NONE
        pressBtnZone = null

        if (altTabActive) {
            commitAltTab()
        }

        if (drawerOpen) {
            pressedApp = hitDrawer(vx, vy)
            val insidePanel = tmpPanelRect.contains(vx, vy)
            drawerPressOutside = pressedApp < 0 && !insidePanel
            return PressResult.CONSUMED
        }
        if (recentsOpen) {
            pressedRecent = hitRecents(vx, vy, snap)
            recentsPressOutside = pressedRecent < 0
            return PressResult.CONSUMED
        }

        val fs = fullscreenTop(snap)

        if ((fs == null || fsTaskbarVisible) && taskbarRect(tmpTaskbarRect).contains(vx, vy)) {
            val idx = hitTaskbar(vx, vy, snap)
            if (idx >= 0) {
                pressedItem = idx
                return PressResult.CONSUMED
            }
            return PressResult.NONE
        }

        if (fs != null) {
            val fsBar = fsBarRect(tmpFsBarRect)
            if (fsBarVisible && fsBar.contains(vx, vy)) {
                return pressTitleBar(fs, fsBar, snap, vx, vy, now, padMode, fullscreen = true)
            }
            return PressResult.NONE
        }

        for (task in appWindows(snap)) {
            if (isFullscreenOf(task, snap, now)) continue
            val b = boundsOf(task, now)
            val bar = titleBarRect(b, tmpTitleBarRect)
            val mask = edgeHit(b, vx, vy)
            if (mask != 0 && !coveredByAbove(snap, task, outerFrame(b, tmpOuterFrame))) {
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
            pendingEngageOnMove = false
            return PressResult.ARM_MOVE
        }
        if (fullscreen) {
            padPending = true
            pendingEngageOnMove = true
            return PressResult.ARM_MOVE
        }
        mode = MODE_MOVE
        return PressResult.CONSUMED
    }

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
            return true
        }

        val dx = vx - pressVX
        val dy = vy - pressVY
        if (!moved && abs(dx) + abs(dy) > SLOP) moved = true
        if (!clickCancelled && mode == MODE_NONE &&
            abs(dx) + abs(dy) > CLICK_CANCEL_SLOP
        ) {
            clickCancelled = true
        }

        when (mode) {
            MODE_MOVE -> {
                if (!moved) return true
                val maxW = videoW.toFloat()
                val maxH = videoH.toFloat()
                if (isMaximized(startRect, videoW, videoH) || isHalfSnapped(startRect, videoW, videoH)) {
                    val restore = restoreBounds.remove(activeTaskId)
                    if (restore != null && restore.width() < max(startRect.width(), (videoW * 0.9f).toInt())) {
                        val barH = barHeight()
                        val relX = ((pressVX - startRect.left) / startRect.width().coerceAtLeast(1)).coerceIn(0f, 1f)
                        val relY = ((pressVY - (startRect.top - barH)) / barH.coerceAtLeast(1f)).coerceIn(0f, 1f)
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
                draftRect = resizeRect(startRect, edgeMask, dx, dy, videoW)
            }
        }
        return true
    }

    fun beginPadDrag(vx: Float, vy: Float): Boolean {
        if (!padPending || mode != MODE_NONE) return false
        return engagePadDrag(vx, vy)
    }

    private fun engagePadDrag(vx: Float, vy: Float): Boolean {
        val snap = shell.snapshot
        val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
        if (task == null) {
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

    private fun closeTaskOptimistically(closing: DexTask, snap: DexSnapshot) {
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
            if (!moved && pressBtn == BTN_NONE) {
                if (edgeMask != 0) {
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
                        if (isMaximized(target, videoW, videoH) || isHalfSnapped(target, videoW, videoH)) {
                            restoreBounds[task.taskId] = task.bounds
                        }
                        shell.resize(task.taskId, target)
                        optimistic[task.taskId] = target to SystemClock.uptimeMillis() + 1500
                    }
                } else if (rect != null) {
                    shell.resize(activeTaskId, rect)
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
                if (!clickCancelled && pressBtn != BTN_NONE && activeTaskId >= 0 &&
                    pressBtnZone?.contains(vx, vy) == true
                ) {
                    val task = snap.tasks.firstOrNull { it.taskId == activeTaskId }
                    when (pressBtn) {
                        BTN_CLOSE -> task?.let { closeTaskOptimistically(it, snap) }
                        BTN_FULL -> toggleFullscreen(activeTaskId)
                        BTN_MAX -> {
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
                    val matching = filteredDrawerApps()
                    if (pressedApp < matching.size) {
                        shell.launch(matching[pressedApp].pkg)
                    }
                    setDrawerOpen(false)
                } else if (drawerOpen && drawerPressOutside && !clickCancelled && !moved) {
                    setDrawerOpen(false)
                }
                if (!clickCancelled && pressedRecent >= 0) {
                    val t = recentTasks(snap).getOrNull(pressedRecent)
                    if (t != null) {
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

    fun resizeCursorMask(): Int = hoverResizeMask

    fun updateHover(vx: Float, vy: Float): Boolean {
        lastHoverVX = vx
        lastHoverVY = vy
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        var foundBtn: Int? = null
        var taskId = -1
        var resizeMask = 0
        val wasBar = fsBarVisible
        val wasTaskbar = fsTaskbarVisible

        val fs = fullscreenTop(snap)
        if (fs != null) {
            updateFullscreenReveal(fs, vx, vy, now)
            if (fsBarVisible) {
                val btn = hitButton(fsBarRect(tmpFsBarRect), vx, vy)
                if (btn != BTN_NONE) {
                    foundBtn = buttonIndex(btn)
                    taskId = fs.taskId
                }
            }
        } else {
            fsBarVisible = false
            fsTaskbarVisible = false
            for (task in appWindows(snap)) {
                if (isFullscreenOf(task, snap, now)) continue
                val b = boundsOf(task, now)
                val bar = titleBarRect(b, tmpTitleBarRect)
                val outerMask = edgeHit(b, vx, vy)
                if (outerMask != 0 && !coveredByAbove(snap, task, outerFrame(b, tmpOuterFrame))) {
                    resizeMask = outerMask
                    break
                }
                if (inTitleBar(b, bar, vx, vy)) {
                    if (!coveredByAbove(snap, task, bar)) {
                        val btn = hitButton(bar, vx, vy)
                        if (btn != BTN_NONE) {
                            foundBtn = buttonIndex(btn)
                            taskId = task.taskId
                        }
                    }
                    break
                }
            }
        }

        val tbIdx = if (fs == null || fsTaskbarVisible) hitTaskbar(vx, vy, snap) else -1
        val drIdx = if (drawerOpen) hitDrawer(vx, vy) else -1
        val rcIdx = if (recentsOpen) hitRecents(vx, vy, snap) else -1

        var changed = fsBarVisible != wasBar || fsTaskbarVisible != wasTaskbar
        if (foundBtn != hoverButton || taskId != hoverTaskId) {
            hoverButton = foundBtn
            hoverTaskId = taskId
            changed = true
        }
        if (resizeMask != hoverResizeMask) {
            hoverResizeMask = resizeMask
            changed = true
        }
        if (tbIdx != hoverTaskbarIdx) {
            hoverTaskbarIdx = tbIdx
            changed = true
        }
        if (drIdx != hoverDrawerIdx) {
            hoverDrawerIdx = drIdx
            changed = true
        }
        if (rcIdx != hoverRecentIdx) {
            hoverRecentIdx = rcIdx
            changed = true
        }
        return changed
    }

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
            if (fsBarRect(tmpFsBarRect).contains(vx, vy)) fsBarSeenAt = now
            val dragging = mode != MODE_NONE && activeTaskId == fs.taskId
            if (!dragging && now - fsBarSeenAt > REVEAL_LINGER_MS) fsBarVisible = false
        }
        if (fsTaskbarVisible) {
            if (taskbarRect(tmpTaskbarRect).contains(vx, vy)) fsTaskbarSeenAt = now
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
        base: Rect, mask: Int, dx: Float, dy: Float, videoW: Int,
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

    private fun outerFrame(b: Rect, out: RectF = tmpOuterFrame): RectF {
        out.set(b.left.toFloat(), b.top - barHeight(), b.right.toFloat(), b.bottom.toFloat())
        return out
    }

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
        if (inX && vy > bottom && vy <= bottom + e) mask = mask or 8
        if (vx >= left - e && vx < left && inY) mask = mask or 1
        if (vx > right && vx <= right + e && inY) mask = mask or 4
        return mask
    }

    private fun hitButton(bar: RectF, vx: Float, vy: Float): Int {
        val rects = fillButtonRects(bar, tmpBtnRects)
        for (idx in 0 until 4) {
            if (containsInHitZone(rects[idx], vx, vy)) {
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
        hitZoneCopy(fillButtonRects(bar, tmpBtnRects)[buttonIndex(btn)])

    private fun hitTaskbar(vx: Float, vy: Float, snap: DexSnapshot): Int {
        if (!taskbarRect(tmpTaskbarRect).contains(vx, vy)) return -1
        val items = buildTaskbarItems(snap)
        for (index in 0 until items.size) {
            if (items[index].rect.contains(vx, vy)) return index
        }
        return -1
    }

    private fun hitDrawer(vx: Float, vy: Float): Int {
        val matching = filteredDrawerApps()
        if (matching.isEmpty()) {
            fillDrawerGeometry(0)
            return -1
        }
        fillDrawerGeometry(matching.size)
        if (!tmpPanelRect.contains(vx, vy)) return -1
        val u = unit()
        val cell = 132 * u
        val viewportTop = tmpSearchRect.bottom + 8 * u
        val viewportBottom = tmpPanelRect.bottom - 12 * u
        if (vy < viewportTop || vy > viewportBottom) return -1
        val startX = tmpPanelRect.left + 10 * u
        val relX = vx - startX
        if (relX < 0f || relX >= DRAWER_COLS * cell) return -1
        val col = (relX / cell).toInt().coerceIn(0, DRAWER_COLS - 1)
        val row = ((vy - viewportTop + drawerScrollPx) / cell).toInt()
        if (row < 0) return -1
        val idx = row * DRAWER_COLS + col
        return if (idx in matching.indices) idx else -1
    }

    private fun handleTaskbarItem(index: Int, snap: DexSnapshot) {
        val items = buildTaskbarItems(snap)
        val item = items.getOrNull(index) ?: return
        when (item.kind) {
            KIND_ALL_APPS -> setDrawerOpen(!drawerOpen)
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
                if (recentsOpen) setDrawerOpen(false)
            }
        }
    }

    private fun activateTask(task: DexTask, snap: DexSnapshot, toggleIfFocused: Boolean = true) {
        val focusedId = snap.tasks.firstOrNull { it.visible && !it.home }?.taskId
        showDesktopSavedIds.clear()
        if (toggleIfFocused && task.taskId == focusedId) {
            minimizeTask(task.taskId)
        } else if (!task.freeform || isFullscreenOf(task, snap, SystemClock.uptimeMillis())) {
            val now = SystemClock.uptimeMillis()
            val window = appWindows(snap).firstOrNull {
                it.packageName == task.packageName && it.taskId != task.taskId &&
                    it.freeform && !isFullscreenOf(it, snap, now)
            }
            val blocked = snap.tasks.any { it.visible && it.freeform && it.taskId != task.taskId }
            if (window != null) {
                showTask(window.taskId)
            } else if (!blocked) {
                showTask(task.taskId)
            } else {
                hiddenTasks.remove(task.taskId)
                val target = restoreBounds.remove(task.taskId) ?: defaultRect(snap.width, snap.height)
                exitFullscreen(task, target)
            }
        } else {
            showTask(task.taskId)
        }
    }

    private fun fullRect(videoW: Int, videoH: Int): Rect =
        Rect(0, barHeight().toInt(), videoW, (videoH - taskbarHeight() - taskbarMargin()).roundToInt())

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

    private fun toggleMaximize(taskId: Int) {
        val snap = shell.snapshot
        val task = snap.tasks.firstOrNull { it.taskId == taskId } ?: return
        val videoW = snap.width
        val videoH = snap.height
        val current = boundsOf(task, SystemClock.uptimeMillis())
        val target = if (isMaximized(current, videoW, videoH)) {
            restoreBounds.remove(taskId) ?: defaultRect(videoW, videoH)
        } else {
            if (!isHalfSnapped(current, videoW, videoH)) {
                restoreBounds[taskId] = Rect(current)
            }
            fullRect(videoW, videoH)
        }
        shell.resize(taskId, target)
        optimistic[taskId] = target to SystemClock.uptimeMillis() + 1500
    }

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

    private val hiddenTasks = HashSet<Int>()
    private val closingTasks = HashMap<Int, Long>()

    private fun isClosing(taskId: Int): Boolean {
        val until = closingTasks[taskId] ?: return false
        if (SystemClock.uptimeMillis() <= until) return true
        closingTasks.remove(taskId)
        return false
    }

    private fun pruneClosing(snap: DexSnapshot) {
        if (closingTasks.isEmpty()) return
        val ids = snap.tasks.map { it.taskId }.toHashSet()
        closingTasks.keys.retainAll(ids)
    }

    fun minimizeTask(taskId: Int) {
        val snap = shell.snapshot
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

    fun frontPackage(): String? {
        val snap = shell.snapshot
        val now = SystemClock.uptimeMillis()
        val top = appWindows(snap).firstOrNull() ?: return null
        if (isFullscreenOf(top, snap, now)) return top.packageName
        tmpActiveFrame.set(boundsOf(top, now))
        return if (coveredByAbove(snap, top, tmpActiveFrame)) null else top.packageName
    }

    fun cycleWindows(reverse: Boolean = false) {
        val snap = shell.snapshot
        if (!altTabActive) {
            val list = switchableTasks(snap)
            if (list.isEmpty()) return
            if (list.size == 1) {
                activateTask(list[0], snap, toggleIfFocused = false)
                return
            }
            altTabTasks = list
            altTabIndex = if (reverse) list.lastIndex else 1
            altTabActive = true
            altTabLastStepAt = SystemClock.uptimeMillis()
        } else {
            val size = altTabTasks.size
            if (size <= 0) {
                altTabActive = false
                return
            }
            val step = if (reverse) -1 else 1
            altTabIndex = (altTabIndex + step + size) % size
            altTabLastStepAt = SystemClock.uptimeMillis()
        }
    }

    private fun commitAltTab() {
        if (!altTabActive) return
        val chosen = altTabTasks.getOrNull(altTabIndex)
        altTabActive = false
        altTabTasks = emptyList()
        altTabIndex = 0
        if (chosen != null) {
            activateTask(chosen, shell.snapshot, toggleIfFocused = false)
        }
    }

    fun exitFullscreenFromKeyboard(): Boolean {
        val snap = shell.snapshot
        if (fullscreenTop(snap) == null) return false
        exitAllFullscreen(snap)
        return true
    }

    private fun exitAllFullscreen(snap: DexSnapshot) {
        val targets = snap.tasks.filter {
            !it.home && !it.freeform && it.packageName != context.packageName
        }
        val fallback = defaultRect(snap.width, snap.height)
        for (t in targets) {
            val target = restoreBounds.remove(t.taskId) ?: fallback
            exitFullscreen(t, target)
        }
        fullscreenTop(snap)?.let { fs ->
            if (targets.none { it.taskId == fs.taskId }) {
                exitFullscreen(fs, restoreBounds.remove(fs.taskId) ?: fallback)
            }
        }
        hiddenTasks.clear()
    }

    // -- Background App Preload & Pinyin Search Indexing ----------------------------

    private fun preloadAppsAsync() {
        if (disposed) return
        preloadExecutor.execute {
            if (disposed) return@execute
            try {
                val built = buildAppEntries()
                appList = built
                cachedFilteredQuery = null
                uiHandler.post { onChromeDirty?.invoke() }
            } catch (e: Exception) {
                Log.w(TAG, "preloadAppsAsync failed", e)
            }
        }
    }

    private fun buildAppEntries(): List<AppEntry> {
        val pm = context.packageManager
        val translit = try {
            Transliterator.getInstance("Han-Latin; Latin-ASCII; Lower")
        } catch (_: Throwable) {
            null
        }
        val gbkCharset = try {
            Charset.forName("GBK")
        } catch (_: Throwable) {
            null
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .asSequence()
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { ri ->
                val pkg = ri.activityInfo.packageName
                val lbl = ri.loadLabel(pm).toString()
                labelCache[pkg] = lbl
                val bmp = iconFor(pkg)
                val (pyFull, pyInit) = computePinyinKeys(lbl, translit, gbkCharset)
                AppEntry(
                    label = lbl,
                    pkg = pkg,
                    icon = bmp,
                    searchLower = lbl.lowercase(),
                    pinyinFull = pyFull,
                    pinyinInitials = pyInit,
                )
            }
            .sortedBy { it.searchLower }
            .toList()
    }

    private fun computePinyinKeys(
        label: String,
        translit: Transliterator?,
        gbkCharset: Charset?,
    ): Pair<String, String> {
        if (translit != null) {
            try {
                val latin = translit.transliterate(label)
                val full = StringBuilder(latin.length)
                val initials = StringBuilder(16)
                var atWordStart = true
                for (ch in latin) {
                    if (ch in 'a'..'z' || ch in '0'..'9') {
                        full.append(ch)
                        if (atWordStart) {
                            initials.append(ch)
                            atWordStart = false
                        }
                    } else {
                        atWordStart = true
                    }
                }
                if (initials.isNotEmpty()) {
                    return full.toString() to initials.toString()
                }
            } catch (_: Throwable) {
            }
        }
        val initials = StringBuilder(label.length)
        for (ch in label) {
            val lower = ch.lowercaseChar()
            if (lower in 'a'..'z' || lower in '0'..'9') {
                initials.append(lower)
            } else if (gbkCharset != null && ch.code >= 0x4E00) {
                val bytes = ch.toString().toByteArray(gbkCharset)
                if (bytes.size == 2) {
                    val code = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
                    val py = gb2312Initial(code)
                    if (py != '\u0000') initials.append(py)
                }
            }
        }
        val initStr = initials.toString()
        return initStr to initStr
    }

    private fun gb2312Initial(code: Int): Char {
        if (code < 0xB0A1 || code > 0xD7F9) return '\u0000'
        for (i in GB2312_BOUNDARIES.indices.reversed()) {
            if (code >= GB2312_BOUNDARIES[i]) return GB2312_INITIALS[i]
        }
        return '\u0000'
    }

    private fun iconFor(pkg: String): Bitmap? {
        iconCache[pkg]?.let { return it }
        if (missingIcons.contains(pkg)) return null
        val bmp = try {
            drawableToBitmap(context.packageManager.getApplicationIcon(pkg), 96)
        } catch (_: Exception) {
            null
        }
        if (bmp != null) {
            iconCache[pkg] = bmp
        } else {
            missingIcons.add(pkg)
        }
        return bmp
    }

    private fun labelFor(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val label = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
        labelCache[pkg] = label
        return label
    }

    private fun apps(): List<AppEntry> {
        appList?.let { return it }
        val built = buildAppEntries()
        appList = built
        return built
    }

    private fun drawableToBitmap(drawable: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(c)
        return bmp
    }
}
