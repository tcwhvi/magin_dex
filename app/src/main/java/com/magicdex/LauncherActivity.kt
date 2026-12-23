package com.magicdex

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.magicdex.scrcpy.ScrcpySession
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The DeX desktop: wallpaper, app shortcuts and real system widgets ([AppWidgetHost]),
 * rendered full screen on the virtual display.
 *
 * Enhancements:
 * - Bounded `previewExecutor` + tag-verified ViewHolder partial updates in [showWidgetPicker]
 *   (eliminating unbounded thread creation and whole-list `notifyDataSetChanged()` jank).
 * - Right-click (`BUTTON_SECONDARY`) & stationary long-press context menu on desktop items
 *   and empty desktop space.
 * - Interactive `cw × ch` grid resizing for placed widgets with live collision search and
 *   dp-accurate `AppWidgetManager.updateAppWidgetOptions` refresh.
 */
class LauncherActivity : Activity() {

    private var desktopFocusable = true

    fun setDesktopFocusable(focusable: Boolean) {
        if (desktopFocusable == focusable) return
        desktopFocusable = focusable
        if (focusable) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            window.decorView.requestFocus()
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    private data class Entry(
        val label: String,
        val pkg: String,
        val info: android.content.pm.ResolveInfo,
    )

    private data class Item(
        var kind: String = "widget",   // "widget" | "app"
        var widgetId: Int = -1,
        var provider: String = "",
        var pkg: String = "",
        var cx: Int = 0,
        var cy: Int = 0,
        var cw: Int = 1,
        var ch: Int = 1,
        var view: View? = null,
    )

    private val items = ArrayList<Item>()
    private var appList: List<Entry>? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var awm: AppWidgetManager
    private lateinit var host: AppWidgetHost
    private lateinit var desk: DeskLayout
    private lateinit var hint: TextView

    private val cols = 12
    private val rows = 6
    private var padX = 0
    private var padTop = 0
    private var padBottom = 0
    private var cellW = 1
    private var cellH = 1
    private var layoutW = 0
    private var layoutH = 0
    private var layoutDensity = 0f

    private var widgetsBuilt = false
    private val widgetBuildRunnable = Runnable { buildWidgetsNow() }

    private val iconCache = HashMap<String, Drawable?>()
    private val iconWaiters = HashMap<String, MutableList<ImageView>>()
    private val iconExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "launcher-icon").apply { isDaemon = true }
    }
    private val previewExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "widget-preview").apply { isDaemon = true }
    }

    private fun updateMetrics(w: Int, h: Int, density: Float): Boolean {
        if (w <= 0 || h <= 0) return false
        if (w == layoutW && h == layoutH && density == layoutDensity) return false
        layoutW = w
        layoutH = h
        layoutDensity = density
        padX = (w * 0.03f).toInt()
        padTop = (h * 0.05f).toInt()
        padBottom = (h * 0.115f).toInt()
        cellW = ((w - 2 * padX) / cols).coerceAtLeast(1)
        cellH = ((h - padTop - padBottom) / rows).coerceAtLeast(1)
        Log.i("Launcher", "metrics ${w}x${h} density=$density cell=${cellW}x${cellH}")
        return true
    }

    private fun onDeskSize(w: Int, h: Int) {
        if (!updateMetrics(w, h, resources.displayMetrics.density)) return
        relayoutItems()
        if (!widgetsBuilt) scheduleWidgets(200L)
    }

    private fun cellDpW(): Float = cellW / layoutDensity.coerceAtLeast(0.1f)
    private fun cellDpH(): Float = cellH / layoutDensity.coerceAtLeast(0.1f)

    private var pendingBind: Item? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        desktopFocusable = true

        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        updateMetrics(w, h, metrics.density)

        prefs = getSharedPreferences("magicdex_desktop", MODE_PRIVATE)
        awm = AppWidgetManager.getInstance(this)
        host = AppWidgetHost(this, HOST_ID)
        host.startListening()

        desk = DeskLayout(this)
        desk.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF0D1017.toInt(), 0xFF16202E.toInt(), 0xFF1E2A3C.toInt())
        )
        desk.setOnLongClickListener {
            if (!dragging && !itemMenuOpenedThisPress && dragItem == null) {
                showDeskMenu()
            }
            true
        }

        hint = TextView(this).apply {
            text = "右键或长按桌面：添加小组件 / 应用 · 右键小组件可调整大小"
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.018f)
            gravity = Gravity.CENTER
        }
        desk.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        setContentView(desk)

        load()
        render()
        scheduleWidgets(300L)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        desk.removeCallbacks(widgetBuildRunnable)
        desk.removeCallbacks(itemHoldRunnable)
        iconExecutor.shutdownNow()
        previewExecutor.shutdownNow()
        host.stopListening()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = resources.displayMetrics
        if (updateMetrics(metrics.widthPixels, metrics.heightPixels, metrics.density)) {
            relayoutItems()
            if (!widgetsBuilt) scheduleWidgets(200L)
        }
    }

    // -- Rendering ------------------------------------------------------------------

    private fun render() {
        desk.removeAllViews()
        desk.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        val dead = items.filter { it.kind == "widget" && awm.getAppWidgetInfo(it.widgetId) == null }
        if (dead.isNotEmpty()) {
            items.removeAll(dead.toSet())
            save()
        }
        updateHint()

        for (it in items) {
            val v = when (it.kind) {
                "widget" -> if (widgetsBuilt) buildWidgetView(it) else buildWidgetPlaceholder()
                else -> buildAppView(it)
            } ?: continue
            desk.addView(v, itemLayoutParams(it))
            it.view = v
        }
    }

    private fun itemLayoutParams(it: Item): FrameLayout.LayoutParams {
        val gap = (cellW * 0.04f).toInt()
        val lp = FrameLayout.LayoutParams(it.cw * cellW - gap, it.ch * cellH - gap)
        lp.leftMargin = padX + it.cx * cellW + gap / 2
        lp.topMargin = padTop + it.cy * cellH + gap / 2
        return lp
    }

    private fun buildWidgetPlaceholder(): View {
        val d = resources.displayMetrics.density
        return View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f * d
                setColor(0x1AFFFFFF)
                setStroke((1 * d).toInt(), 0x22FFFFFF)
            }
        }
    }

    private fun relayoutItems() {
        val gap = (cellW * 0.04f).toInt()
        val iconSize = min(cellW * 0.62f, cellH * 0.55f).toInt().coerceAtLeast(24)
        val labelSize = (cellH * 0.14f).coerceIn(10f, 28f)
        for (it in items) {
            val v = it.view ?: continue
            val lp = v.layoutParams as? FrameLayout.LayoutParams ?: itemLayoutParams(it)
            lp.width = it.cw * cellW - gap
            lp.height = it.ch * cellH - gap
            lp.leftMargin = padX + it.cx * cellW + gap / 2
            lp.topMargin = padTop + it.cy * cellH + gap / 2
            v.layoutParams = lp
            if (it.kind == "widget") {
                if (widgetsBuilt) updateWidgetOptions(it)
            } else if (v is ViewGroup && v.childCount >= 2) {
                val icon = v.getChildAt(0)
                val ilp = icon.layoutParams
                ilp.width = iconSize
                ilp.height = iconSize
                icon.layoutParams = ilp
                (v.getChildAt(1) as? TextView)?.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX, labelSize
                )
            }
        }
    }

    private fun scheduleWidgets(delayMs: Long) {
        if (widgetsBuilt) return
        desk.removeCallbacks(widgetBuildRunnable)
        desk.postDelayed(widgetBuildRunnable, delayMs)
    }

    private fun buildWidgetsNow() {
        if (widgetsBuilt || isFinishing || isDestroyed) return
        widgetsBuilt = true
        buildNextWidget(0)
    }

    private fun buildNextWidget(start: Int) {
        if (isFinishing || isDestroyed) return
        val list = items.filter { it.kind == "widget" }
        if (start >= list.size) return
        val it = list[start]
        val real = buildWidgetView(it)
        if (real != null) {
            val old = it.view
            val lp = old?.layoutParams as? FrameLayout.LayoutParams ?: itemLayoutParams(it)
            if (old != null && old.parent === desk) {
                val idx = desk.indexOfChild(old)
                desk.removeView(old)
                desk.addView(real, idx.coerceAtLeast(0), lp)
            } else {
                if (old != null) desk.removeView(old)
                desk.addView(real, lp)
            }
            it.view = real
        }
        desk.post { buildNextWidget(start + 1) }
    }

    private fun updateHint() {
        hint.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun addItemView(it: Item) {
        val v = when (it.kind) {
            "widget" -> buildWidgetView(it)
            else -> buildAppView(it)
        } ?: return
        desk.addView(v, itemLayoutParams(it))
        it.view = v
        updateHint()
    }

    private fun removeItemView(it: Item) {
        it.view?.let { desk.removeView(it) }
        it.view = null
        updateHint()
    }

    private fun buildWidgetView(it: Item): View? {
        val info = awm.getAppWidgetInfo(it.widgetId) ?: return null
        val t0 = SystemClock.uptimeMillis()
        val v = try {
            host.createView(this, it.widgetId, info)
        } catch (e: Exception) {
            Log.w("Launcher", "createView(${it.widgetId}) failed", e)
            return null
        }
        updateWidgetOptions(it)
        Log.i("Launcher", "widget ${it.widgetId} created in ${SystemClock.uptimeMillis() - t0}ms")
        return v
    }

    /** AppWidget options MUST be passed in dp (container px divided by display density). */
    private fun updateWidgetOptions(it: Item) {
        val density = layoutDensity.coerceAtLeast(0.1f)
        val gap = (cellW * 0.04f).toInt()
        val optW = ((it.cw * cellW - gap) / density).roundToInt()
        val optH = ((it.ch * cellH - gap) / density).roundToInt()
        val opt = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, optW)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, optH)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, optW)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, optH)
        }
        try {
            awm.updateAppWidgetOptions(it.widgetId, opt)
        } catch (e: Exception) {
            Log.w("Launcher", "updateAppWidgetOptions failed", e)
        }
    }

    private fun buildAppView(item: Item): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setOnClickListener { launchApp(item.pkg) }
        }
        val iconSize = min(cellW * 0.62f, cellH * 0.55f).toInt().coerceAtLeast(24)
        val iv = ImageView(this)
        col.addView(iv, LinearLayout.LayoutParams(iconSize, iconSize))
        val tv = TextView(this).apply {
            text = labelOf(item.pkg)
            setTextColor(0xFFE9ECF1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_PX, (cellH * 0.14f).coerceIn(10f, 28f))
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        loadIcon(iv, item.pkg)
        return col
    }

    private fun loadIcon(view: ImageView, pkg: String) {
        if (iconCache.containsKey(pkg)) {
            iconCache[pkg]?.let { view.setImageDrawable(it) }
            return
        }
        val waiters = iconWaiters.getOrPut(pkg) { ArrayList() }
        waiters.add(view)
        if (waiters.size > 1) return
        iconExecutor.execute {
            val d = try {
                packageManager.getApplicationIcon(pkg)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                iconCache[pkg] = d
                iconWaiters.remove(pkg)?.forEach { v -> if (d != null) v.setImageDrawable(d) }
            }
        }
    }

    private fun launchApp(pkg: String) {
        val s = ScrcpySession.current
        if (s != null && s.displayId >= 0) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                val opts = android.app.ActivityOptions.makeBasic()
                    .setLaunchDisplayId(s.displayId)
                    .toBundle()
                try {
                    startActivity(intent, opts)
                    return
                } catch (e: Exception) {
                    Log.w("Launcher", "display launch failed", e)
                }
            }
        }
        startService(
            Intent(this, DexService::class.java)
                .setAction(DexService.ACTION_LAUNCH)
                .putExtra(DexService.EXTRA_PACKAGE, pkg)
        )
    }

    // -- Drag to reposition + Right-click / Stationary Hold Context Menu ------------

    private var dragView: View? = null
    private var dragItem: Item? = null
    private var dragging = false
    private var itemMenuOpenedThisPress = false
    private var rightClickConsumed = false
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragDownTime = 0L
    private var dragMouse = false

    private val itemHoldRunnable = Runnable {
        val item = dragItem ?: return@Runnable
        if (dragging || itemMenuOpenedThisPress) return@Runnable
        desk.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        desk.cancelActiveChildTouch(dragDownX, dragDownY)
        itemMenuOpenedThisPress = true
        showItemContextMenu(item)
    }

    private inner class DeskLayout(context: android.content.Context) : FrameLayout(context) {
        fun cancelActiveChildTouch(x: Float, y: Float) {
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w != layoutW || h != layoutH) {
                post {
                    if (!isFinishing && !isDestroyed) onDeskSize(desk.width, desk.height)
                }
            }
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(itemHoldRunnable)
                    dragging = false
                    itemMenuOpenedThisPress = false
                    val isSecondary = (ev.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 ||
                        ev.actionButton == MotionEvent.BUTTON_SECONDARY
                    val hit = itemViewAt(ev.x, ev.y)
                    val matchedItem = if (hit != null) items.firstOrNull { it.view === hit } else null

                    if (isSecondary) {
                        rightClickConsumed = true
                        dragView = null
                        dragItem = null
                        if (matchedItem != null) {
                            showItemContextMenu(matchedItem)
                        } else {
                            showDeskMenu()
                        }
                        return true
                    }

                    rightClickConsumed = false
                    dragView = hit
                    dragItem = matchedItem
                    if (hit != null && matchedItem != null) {
                        dragDownX = ev.x
                        dragDownY = ev.y
                        dragDownTime = ev.eventTime
                        dragMouse = ev.isFromSource(InputDevice.SOURCE_MOUSE)
                        val handled = super.dispatchTouchEvent(ev)
                        // Prevent DeskLayout's own ~500ms long-click from firing over item menus.
                        cancelLongPress()
                        postDelayed(itemHoldRunnable, 540L)
                        return handled
                    }
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (rightClickConsumed || itemMenuOpenedThisPress) return true
                    val v = dragView
                    val item = dragItem
                    if (v != null && item != null) {
                        val dx = ev.x - dragDownX
                        val dy = ev.y - dragDownY
                        if (abs(dx) > 18f || abs(dy) > 18f) {
                            removeCallbacks(itemHoldRunnable)
                        }
                        if (!dragging) {
                            val holdOk = dragMouse || ev.eventTime - dragDownTime > 320
                            if (holdOk && (abs(dx) > 18f || abs(dy) > 18f)) {
                                dragging = true
                                val cancel = MotionEvent.obtain(ev)
                                cancel.action = MotionEvent.ACTION_CANCEL
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                v.alpha = 0.82f
                                v.scaleX = 1.03f
                                v.scaleY = 1.03f
                            }
                        }
                        if (dragging) {
                            v.translationX = dx
                            v.translationY = dy
                            return true
                        }
                    }
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(itemHoldRunnable)
                    if (rightClickConsumed) {
                        rightClickConsumed = false
                        return true
                    }
                    if (itemMenuOpenedThisPress) {
                        itemMenuOpenedThisPress = false
                        dragView = null
                        dragItem = null
                        super.dispatchTouchEvent(ev)
                        return true
                    }
                    val v = dragView
                    val item = dragItem
                    val wasDragging = dragging
                    dragging = false
                    dragView = null
                    dragItem = null
                    if (wasDragging && v != null && item != null) {
                        if (ev.actionMasked == MotionEvent.ACTION_UP) {
                            finishDrag(v, item)
                        } else {
                            v.translationX = 0f
                            v.translationY = 0f
                            v.alpha = 1f
                            v.scaleX = 1f
                            v.scaleY = 1f
                        }
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private fun itemViewAt(x: Float, y: Float): View? {
        for (i in items.indices.reversed()) {
            val v = items[i].view ?: continue
            if (x >= v.left && x < v.right && y >= v.top && y < v.bottom) return v
        }
        return null
    }

    private fun finishDrag(v: View, item: Item) {
        val gap = (cellW * 0.04f).toInt()
        val centerX = v.left + v.translationX + v.width / 2f
        val centerY = v.top + v.translationY + v.height / 2f
        val rawTx = Math.round((centerX - padX) / cellW - item.cw / 2f)
        val rawTy = Math.round((centerY - padTop) / cellH - item.ch / 2f)
        val tx = rawTx.coerceIn(0, maxOf(0, cols - item.cw))
        val ty = rawTy.coerceIn(0, maxOf(0, rows - item.ch))
        val spot = nearestFreeForSize(item, tx, ty, item.cw, item.ch) ?: (item.cx to item.cy)
        item.cx = spot.first
        item.cy = spot.second
        v.translationX = 0f
        v.translationY = 0f
        v.alpha = 1f
        v.scaleX = 1f
        v.scaleY = 1f
        val lp = v.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = padX + item.cx * cellW + gap / 2
        lp.topMargin = padTop + item.cy * cellH + gap / 2
        v.layoutParams = lp
        save()
    }

    private fun fitsAtSize(item: Item, cx: Int, cy: Int, cw: Int, ch: Int): Boolean {
        if (cx < 0 || cy < 0 || cx + cw > cols || cy + ch > rows) return false
        for (o in items) {
            if (o === item) continue
            if (cx < o.cx + o.cw && cx + cw > o.cx && cy < o.cy + o.ch && cy + ch > o.cy) {
                return false
            }
        }
        return true
    }

    /** Closest cell to (cx, cy) where [item] fits with dimensions [cw] × [ch], or null if full. */
    private fun nearestFreeForSize(
        item: Item, cx: Int, cy: Int, cw: Int, ch: Int,
    ): Pair<Int, Int>? {
        if (cw > cols || ch > rows) return null
        val clampedX = cx.coerceIn(0, cols - cw)
        val clampedY = cy.coerceIn(0, rows - ch)
        if (fitsAtSize(item, clampedX, clampedY, cw, ch)) return clampedX to clampedY
        var best: Pair<Int, Int>? = null
        var bestD = Int.MAX_VALUE
        for (y in 0..(rows - ch)) {
            for (x in 0..(cols - cw)) {
                if (!fitsAtSize(item, x, y, cw, ch)) continue
                val d = (x - clampedX) * (x - clampedX) + (y - clampedY) * (y - clampedY)
                if (d < bestD) {
                    bestD = d
                    best = x to y
                }
            }
        }
        return best
    }

    // -- Desktop & Item Context Menus + Interactive Widget Resize -------------------

    private fun showItemContextMenu(item: Item) {
        val title = titleOf(item)
        if (item.kind == "widget") {
            val opts = arrayOf(
                "调整大小（当前 ${item.cw}×${item.ch} 格）",
                "从桌面移除",
                "桌面菜单（添加小组件 / 应用）"
            )
            AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(opts) { _, which ->
                    when (which) {
                        0 -> showWidgetResizeDialog(item)
                        1 -> removeItem(item)
                        2 -> showDeskMenu()
                    }
                }
                .show()
        } else {
            val opts = arrayOf(
                "打开应用",
                "从桌面移除",
                "桌面菜单（添加小组件 / 应用）"
            )
            AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(opts) { _, which ->
                    when (which) {
                        0 -> launchApp(item.pkg)
                        1 -> removeItem(item)
                        2 -> showDeskMenu()
                    }
                }
                .show()
        }
    }

    private fun showWidgetResizeDialog(item: Item) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        var selW = item.cw.coerceIn(1, cols)
        var selH = item.ch.coerceIn(1, rows)

        val rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(10))
        }

        val statusTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(10), 0, dp(6))
        }
        val wValTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(76)
        }
        val hValTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(76)
        }

        var positiveBtn: Button? = null

        fun refreshState() {
            wValTv.text = "$selW 格"
            hValTv.text = "$selH 格"
            val spot = nearestFreeForSize(item, item.cx, item.cy, selW, selH)
            if (spot == null) {
                statusTv.text = "桌面剩余网格不足以容纳 ${selW}×${selH} 格，请减小尺寸或移除其他项"
                statusTv.setTextColor(0xFFFF7A7A.toInt())
                positiveBtn?.isEnabled = false
            } else if (spot.first == item.cx && spot.second == item.cy) {
                statusTv.text = "尺寸 ${selW}×${selH} 格（原地直接缩放）"
                statusTv.setTextColor(0xFF8CC4FF.toInt())
                positiveBtn?.isEnabled = true
            } else {
                statusTv.text = "尺寸 ${selW}×${selH} 格（将自动停靠至邻近空位 ${spot.first + 1},${spot.second + 1}）"
                statusTv.setTextColor(0xFFE8EAED.toInt())
                positiveBtn?.isEnabled = true
            }
        }

        fun buildStepperRow(label: String, valView: TextView, onDelta: (Int) -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                val lbl = TextView(this@LauncherActivity).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                }
                addView(lbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val minus = Button(this@LauncherActivity).apply {
                    text = "−"
                    setOnClickListener { onDelta(-1) }
                }
                addView(minus, LinearLayout.LayoutParams(dp(48), dp(42)))
                addView(valView)
                val plus = Button(this@LauncherActivity).apply {
                    text = "+"
                    setOnClickListener { onDelta(1) }
                }
                addView(plus, LinearLayout.LayoutParams(dp(48), dp(42)))
            }
        }

        rootCol.addView(
            buildStepperRow("宽度（1–$cols 格）", wValTv) { d ->
                selW = (selW + d).coerceIn(1, cols)
                refreshState()
            }
        )
        rootCol.addView(
            buildStepperRow("高度（1–$rows 格）", hValTv) { d ->
                selH = (selH + d).coerceIn(1, rows)
                refreshState()
            }
        )

        val presetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val presets = listOf(2 to 2, 4 to 2, 4 to 3, 6 to 3, 6 to 4, 8 to 4)
        for ((pw, ph) in presets) {
            if (pw > cols || ph > rows) continue
            val chip = Button(this).apply {
                text = "${pw}×${ph}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener {
                    selW = pw
                    selH = ph
                    refreshState()
                }
            }
            presetsRow.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            )
        }
        rootCol.addView(presetsRow)
        rootCol.addView(statusTv)

        val dialog = AlertDialog.Builder(this)
            .setTitle("调整小组件大小：${titleOf(item)}")
            .setView(rootCol)
            .setPositiveButton("应用") { _, _ ->
                applyWidgetResize(item, selW, selH)
            }
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            refreshState()
        }
        dialog.show()
    }

    private fun applyWidgetResize(item: Item, newCw: Int, newCh: Int) {
        val spot = nearestFreeForSize(item, item.cx, item.cy, newCw, newCh) ?: return
        item.cx = spot.first
        item.cy = spot.second
        item.cw = newCw
        item.ch = newCh
        item.view?.layoutParams = itemLayoutParams(item)
        if (widgetsBuilt && item.kind == "widget") {
            updateWidgetOptions(item)
        }
        save()
    }

    private fun showDeskMenu() {
        val options = ArrayList<String>()
        options.add("添加小组件")
        options.add("添加应用")
        val widgets = items.filter { it.kind == "widget" }
        for (w in widgets) {
            options.add("调整大小：${titleOf(w)}（${w.cw}×${w.ch}）")
        }
        for (it in items) {
            options.add("移除：" + titleOf(it))
        }

        AlertDialog.Builder(this)
            .setTitle("桌面")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showWidgetPicker()
                    which == 1 -> showAppPicker()
                    which < 2 + widgets.size -> showWidgetResizeDialog(widgets[which - 2])
                    else -> removeItem(items[which - 2 - widgets.size])
                }
            }
            .show()
    }

    private fun titleOf(it: Item): String {
        if (it.kind == "app") return labelOf(it.pkg)
        val info = awm.getAppWidgetInfo(it.widgetId)
        if (info != null) {
            return try {
                info.loadLabel(packageManager).toString()
            } catch (_: Exception) {
                it.provider
            }
        }
        return it.provider
    }

    private fun removeItem(it: Item) {
        if (it.kind == "widget" && it.widgetId >= 0) {
            try {
                host.deleteAppWidgetId(it.widgetId)
            } catch (e: Exception) {
                Log.w("Launcher", "deleteAppWidgetId failed", e)
            }
        }
        items.remove(it)
        save()
        removeItemView(it)
    }

    private class WidgetRow(
        val key: String,
        val info: AppWidgetProviderInfo,
        val label: String,
        val sub: String,
        val icon: Drawable?,
    ) {
        @Volatile
        var preview: Drawable? = null
        @Volatile
        var started = false
    }

    private class PickerViewHolder(
        val root: LinearLayout,
        val image: ImageView,
        val text: TextView,
    )

    private fun showWidgetPicker() {
        val providers = try {
            awm.installedProviders
        } catch (_: Exception) {
            emptyList()
        }
        if (providers.isEmpty()) {
            AlertDialog.Builder(this).setTitle("添加小组件").setMessage("没有可用的小组件").show()
            return
        }
        val density = resources.displayMetrics.density
        val densityDpi = resources.displayMetrics.densityDpi

        val rows = providers.map { info ->
            val key = info.provider.flattenToString()
            val label = try {
                info.loadLabel(packageManager).toString()
            } catch (_: Exception) {
                key
            }
            val w = if (info.minWidth > 0) info.minWidth else 250
            val h = if (info.minHeight > 0) info.minHeight else 120
            val cw = ceil(w / cellDpW()).toInt().coerceIn(1, cols)
            val ch = ceil(h / cellDpH()).toInt().coerceIn(1, rows)
            val icon = try {
                info.loadIcon(this, densityDpi)
            } catch (_: Exception) {
                null
            }
            WidgetRow(key, info, label, "${info.provider.packageName} · 默认 ${cw}×${ch} 格", icon)
        }

        val filtered = ArrayList<WidgetRow>(rows)

        val edit = EditText(this).apply {
            hint = "搜索小组件（名称 / 包名）"
            setSingleLine()
            setTextColor(0xFFE9ECF1.toInt())
            setHintTextColor(0x88FFFFFF.toInt())
            setPadding(28, 16, 28, 16)
        }
        val list = ListView(this)
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): Any = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val holder: PickerViewHolder
                if (convertView != null && convertView.tag is PickerViewHolder) {
                    holder = convertView.tag as PickerViewHolder
                } else {
                    val col = LinearLayout(this@LauncherActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(28, 12, 28, 12)
                    }
                    val iv = ImageView(this@LauncherActivity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    col.addView(
                        iv,
                        LinearLayout.LayoutParams((126 * density).toInt(), (84 * density).toInt())
                    )
                    val tv = TextView(this@LauncherActivity).apply {
                        setTextColor(0xFFE9ECF1.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setLineSpacing(0f, 1.2f)
                    }
                    col.addView(
                        tv,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { leftMargin = (18 * density).toInt() }
                    )
                    holder = PickerViewHolder(col, iv, tv)
                    col.tag = holder
                }

                val row = filtered[position]
                holder.image.tag = row.key
                holder.image.setImageDrawable(row.preview ?: row.icon)
                holder.text.text = "${row.label}\n${row.sub}"

                if (row.preview == null && !row.started) {
                    row.started = true
                    val boundView = holder.image
                    val expectedKey = row.key
                    previewExecutor.execute {
                        val d = try {
                            row.info.loadPreviewImage(this@LauncherActivity, densityDpi)
                        } catch (_: Exception) {
                            null
                        }
                        if (d != null) {
                            row.preview = d
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && boundView.tag == expectedKey) {
                                    boundView.setImageDrawable(d)
                                }
                            }
                        }
                    }
                }
                return holder.root
            }
        }
        list.adapter = adapter

        val dialog = AlertDialog.Builder(this)
            .setTitle("添加小组件")
            .setView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(
                        list,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (resources.displayMetrics.heightPixels * 0.55f).toInt()
                        )
                    )
                }
            )
            .setNegativeButton("取消", null)
            .create()

        list.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            addWidget(filtered[position].info)
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered.clear()
                if (q.isEmpty()) {
                    filtered.addAll(rows)
                } else {
                    filtered.addAll(
                        rows.filter { it.label.lowercase().contains(q) || it.sub.lowercase().contains(q) }
                    )
                }
                adapter.notifyDataSetChanged()
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        dialog.show()
    }

    private fun addWidget(info: AppWidgetProviderInfo) {
        val id = host.allocateAppWidgetId()
        val bound = try {
            awm.bindAppWidgetIdIfAllowed(id, info.provider)
        } catch (_: Exception) {
            false
        }
        Log.i("Launcher", "bind widget $id ${info.provider.flattenToString()} -> $bound")
        if (bound) {
            placeWidget(id, info)
            return
        }
        pendingBind = Item(kind = "widget", widgetId = id, provider = info.provider.flattenToString())
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_BIND)
        } catch (e: Exception) {
            Log.w("Launcher", "bind dialog failed", e)
        }
    }

    @Deprecated("Activity result API is enough here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_BIND) return
        val p = pendingBind
        pendingBind = null
        if (resultCode != RESULT_OK || p == null) return
        val info = awm.getAppWidgetInfo(p.widgetId) ?: return
        placeWidget(p.widgetId, info)
    }

    private fun placeWidget(id: Int, info: AppWidgetProviderInfo) {
        val wantW = if (info.minWidth > 0) info.minWidth else 250
        val wantH = if (info.minHeight > 0) info.minHeight else 120
        val cw = ceil(wantW / cellDpW()).toInt().coerceIn(1, cols)
        val ch = ceil(wantH / cellDpH()).toInt().coerceIn(1, rows)
        val spot = findFree(cw, ch) ?: (0 to 0)
        val item = Item(
            kind = "widget", widgetId = id,
            provider = info.provider.flattenToString(),
            cx = spot.first, cy = spot.second, cw = cw, ch = ch
        )
        items.add(item)
        save()
        addItemView(item)
    }

    private fun showAppPicker() {
        val apps = queryApps()
        if (apps.isEmpty()) return
        val labels = apps.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("添加应用")
            .setItems(labels) { _, which ->
                val entry = apps[which]
                val spot = findFree(1, 1) ?: (0 to 0)
                val item = Item(kind = "app", pkg = entry.pkg, cx = spot.first, cy = spot.second, cw = 1, ch = 1)
                items.add(item)
                save()
                addItemView(item)
            }
            .show()
    }

    private fun findFree(cw: Int, ch: Int): Pair<Int, Int>? {
        val used = Array(rows) { BooleanArray(cols) }
        for (it in items) {
            for (y in it.cy until min(it.cy + it.ch, rows)) {
                for (x in it.cx until min(it.cx + it.cw, cols)) {
                    if (y >= 0 && x >= 0) used[y][x] = true
                }
            }
        }
        for (y in 0..rows - ch) {
            for (x in 0..cols - cw) {
                var ok = true
                outer@ for (yy in y until y + ch) {
                    for (xx in x until x + cw) {
                        if (used[yy][xx]) {
                            ok = false
                            break@outer
                        }
                    }
                }
                if (ok) return x to y
            }
        }
        return null
    }

    // -- Persistence ----------------------------------------------------------------

    private fun save() {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject()
                    .put("kind", it.kind)
                    .put("wid", it.widgetId)
                    .put("prov", it.provider)
                    .put("pkg", it.pkg)
                    .put("cx", it.cx)
                    .put("cy", it.cy)
                    .put("cw", it.cw)
                    .put("ch", it.ch)
            )
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun load() {
        items.clear()
        val raw = prefs.getString("items", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    Item(
                        kind = o.optString("kind", "widget"),
                        widgetId = o.optInt("wid", -1),
                        provider = o.optString("prov", ""),
                        pkg = o.optString("pkg", ""),
                        cx = o.optInt("cx", 0),
                        cy = o.optInt("cy", 0),
                        cw = o.optInt("cw", 1),
                        ch = o.optInt("ch", 1)
                    )
                )
            }
        } catch (e: Exception) {
            Log.w("Launcher", "load items failed", e)
        }
    }

    private fun labelOf(pkg: String): String {
        return try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun queryApps(): List<Entry> {
        appList?.let { return it }
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { Entry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        appList = list
        return list
    }

    companion object {
        private const val HOST_ID = 0x4D44
        private const val REQ_BIND = 41

        @Volatile
        var instance: LauncherActivity? = null
            private set
    }
}
