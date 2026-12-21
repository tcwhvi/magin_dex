package com.magicdex

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.app.AlertDialog
import com.magicdex.scrcpy.ScrcpySession
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The DeX desktop: wallpaper, app shortcuts and real system widgets (AppWidgetHost),
 * rendered full screen on the virtual display. App windows open as freeform windows on
 * top of it, and the taskbar is painted over the video by the viewer's desktop shell,
 * so this screen keeps its bottom strip clear for it.
 *
 * Layout is a 12x6 cell grid; both widgets and shortcuts occupy cells. Widgets are
 * bound through AppWidgetManager (the shell grants com.magicdex BIND_APPWIDGET via
 * `appwidget grantbind`; if the bind is refused the system's bind dialog is shown).
 * Long-press on empty desktop opens the add/remove menu.
 *
 * Sizes come from the display's pixel size (not dp): the virtual display's density is
 * unrelated to the phone's, so dp sizing made icons tiny at 1080p/4K.
 */
class LauncherActivity : Activity() {

    /**
     * 桌面窗口是否允许获得输入焦点。
     *
     * - 桌面前台（没有 App 窗口在前）时必须可聚焦：否则虚拟屏上没有 focused window，
     *   任何按键事件送进虚拟屏都会让 InputDispatcher 等焦点 10 秒后判应用 ANR
     *   （"Application does not have a focused window"）。
     * - 有 App 窗口在前时不可聚焦：这台 ROM 上触摸非焦点窗口会 setFocusedTask，
     *   把桌面任务提到 App 窗口上面，桌面会把前台 App 盖住。
     */
    private var desktopFocusable = true

    fun setDesktopFocusable(focusable: Boolean) {
        if (desktopFocusable == focusable) return
        desktopFocusable = focusable
        if (focusable) {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            window.decorView.requestFocus()
        } else {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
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
        var view: View? = null,        // live view on the desk (not persisted)
    )

    private val items = ArrayList<Item>()
    private var appList: List<Entry>? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var awm: AppWidgetManager
    private lateinit var host: AppWidgetHost
    private lateinit var desk: FrameLayout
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

    /** 小组件是否已经补建完（首帧只放图标和占位，不阻塞启动）。 */
    private var widgetsBuilt = false
    private val widgetBuildRunnable = Runnable { buildWidgetsNow() }

    /** 图标缓存 + 固定线程池：替代每个图标起一个线程，resize 后也不用重新加载。 */
    private val iconCache = HashMap<String, android.graphics.drawable.Drawable?>()
    private val iconWaiters = HashMap<String, MutableList<ImageView>>()
    private val iconExecutor = Executors.newFixedThreadPool(3)

    /**
     * 按桌面实际像素尺寸与密度重算网格几何。会话启动时 LauncherActivity 的窗口先是
     * 系统 freeform 默认的 1920×1080（即使目标屏是 4K），随后才被 DexShell 拉满整屏，
     * 所以不能只在 onCreate 里按当时的 displayMetrics 算一次。
     * 返回 true 表示尺寸或密度发生了变化。
     */
    private fun updateMetrics(w: Int, h: Int, density: Float): Boolean {
        if (w <= 0 || h <= 0) return false
        if (w == layoutW && h == layoutH && density == layoutDensity) return false
        layoutW = w
        layoutH = h
        layoutDensity = density
        padX = (w * 0.03f).toInt()
        padTop = (h * 0.05f).toInt()
        // Leave room for the taskbar the viewer paints at the bottom of the video.
        padBottom = (h * 0.115f).toInt()
        cellW = ((w - 2 * padX) / cols).coerceAtLeast(1)
        cellH = ((h - padTop - padBottom) / rows).coerceAtLeast(1)
        Log.i("Launcher", "metrics ${w}x${h} density=$density cell=${cellW}x${cellH}")
        return true
    }

    /** 桌面可视区域发生尺寸变化（自由窗口被外部拉大/还原）时只重排，不重建小组件。 */
    private fun onDeskSize(w: Int, h: Int) {
        if (!updateMetrics(w, h, resources.displayMetrics.density)) return
        relayoutItems()
        if (!widgetsBuilt) scheduleWidgets(200L)
    }

    /** AppWidget 的 minWidth/minHeight 与 OPTION_* 都是 dp：网格单元也换算成 dp。 */
    private fun cellDpW(): Float = cellW / layoutDensity.coerceAtLeast(0.1f)
    private fun cellDpH(): Float = cellH / layoutDensity.coerceAtLeast(0.1f)

    private var pendingBind: Item? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Start focusable so the desktop-only display has a focused window (keyboard
        // events are deliverable). ViewerActivity makes this window NOT_FOCUSABLE as
        // soon as an app window comes in front (see setDesktopFocusable).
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
        // Long-press on empty desktop -> add/remove menu.
        desk.setOnLongClickListener {
            showDeskMenu()
            true
        }

        hint = TextView(this).apply {
            text = "长按桌面：添加小组件 / 应用"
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
        // 小组件推迟到首帧之后补建：首次会话 provider 冷启动很慢，不能挡住图标和首帧。
        scheduleWidgets(300L)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        desk.removeCallbacks(widgetBuildRunnable)
        iconExecutor.shutdownNow()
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

    /**
     * 首帧渲染：只建应用图标和小组件占位块，主线程不被 host.createView 阻塞；
     * 小组件由 [scheduleWidgets] 在首帧后逐个补建。
     */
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

        // Drop widget items whose provider vanished / is no longer bound.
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

    /** 小组件占位块：浅色圆角矩形，等真正的 widget view 建好后原地替换。 */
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

    /** 尺寸/密度变化后只改已有 view 的几何与小组件 options，不销毁重建。 */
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

    /** 首帧之后逐个补建小组件：每个之间 post 一帧，主线程有机会处理输入和绘制。 */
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

    /** Adds just one item's view (no full re-render: recreating every widget stutters). */
    private fun addItemView(it: Item) {
        val v = when (it.kind) {
            "widget" -> buildWidgetView(it)
            else -> buildAppView(it)
        } ?: return
        desk.addView(v, itemLayoutParams(it))
        it.view = v
        updateHint()
    }

    /** Removes one item's view only. */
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
        Log.i(
            "Launcher",
            "widget ${it.widgetId} created in ${SystemClock.uptimeMillis() - t0}ms"
        )
        return v
    }

    /** Tell the widget how much room it actually got. AppWidget options are in dp,
     *  not px: pass the container's px size divided by the display density. */
    private fun updateWidgetOptions(it: Item) {
        val density = layoutDensity.coerceAtLeast(0.1f)
        val gap = (cellW * 0.04f).toInt()
        val optW = ((it.cw * cellW - gap) / density).roundToInt()
        val optH = ((it.ch * cellH - gap) / density).roundToInt()
        val opt = Bundle()
        opt.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, optW)
        opt.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, optH)
        opt.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, optW)
        opt.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, optH)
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
        val tv = TextView(this)
        tv.text = labelOf(item.pkg)
        tv.setTextColor(0xFFE9ECF1.toInt())
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, (cellH * 0.14f).coerceIn(10f, 28f))
        tv.gravity = Gravity.CENTER_HORIZONTAL
        tv.maxLines = 1
        tv.ellipsize = TextUtils.TruncateAt.END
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
        if (waiters.size > 1) return // 同包名已有加载任务，等它一起回填
        iconExecutor.execute {
            val d = try {
                packageManager.getApplicationIcon(pkg)
            } catch (e: Exception) {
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

    // -- Drag to reposition ----------------------------------------------------------

    private var dragView: View? = null
    private var dragItem: Item? = null
    private var dragging = false
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragDownTime = 0L
    private var dragMouse = false
    private var dragLogAt = 0L

    /** 拖拽诊断：logcat -s LauncherDrag，同时显示在桌面 HUD 的「拖拽」行。 */
    private fun dragDebug(msg: String) {
        Log.i("LauncherDrag", msg)
    }

    /**
     * The desk container: intercepts a press-and-hold (or a mouse drag) on an item and
     * slides its view; dropping snaps it to the nearest free grid cell. A plain tap
     * passes straight through to the widget / shortcut.
     */
    private inner class DeskLayout(context: android.content.Context) : FrameLayout(context) {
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
                    dragging = false
                    dragView = null
                    dragItem = null
                    val hit = itemViewAt(ev.x, ev.y)
                    if (hit != null) {
                        dragView = hit
                        dragItem = items.firstOrNull { it.view === hit }
                        dragDownX = ev.x
                        dragDownY = ev.y
                        dragDownTime = ev.eventTime
                        dragMouse = ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE)
                        val it = dragItem
                        dragDebug(
                            "down x=${ev.x.toInt()} y=${ev.y.toInt()} " +
                                "hit=#${items.indexOf(it)} cw=${it?.cw} ch=${it?.ch} " +
                                "at(${it?.cx},${it?.cy}) view=${hit.left},${hit.top},${hit.right},${hit.bottom} " +
                                "desk=${desk.width}x${desk.height} cell=${cellW}x${cellH} mouse=$dragMouse"
                        )
                    } else {
                        dragDebug(
                            "down x=${ev.x.toInt()} y=${ev.y.toInt()} hit=null " +
                                "desk=${desk.width}x${desk.height} cell=${cellW}x${cellH} " +
                                "mouse=${ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE)}"
                        )
                    }
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    val v = dragView
                    val item = dragItem
                    if (v != null && item != null) {
                        val dx = ev.x - dragDownX
                        val dy = ev.y - dragDownY
                        if (!dragging) {
                            val holdOk = dragMouse || ev.eventTime - dragDownTime > 350
                            if (holdOk && (Math.abs(dx) > 18f || Math.abs(dy) > 18f)) {
                                dragging = true
                                dragLogAt = 0L
                                dragDebug(
                                    "start x=${ev.x.toInt()} dx=${dx.toInt()} dy=${dy.toInt()} " +
                                        "holdOk=$holdOk dt=${ev.eventTime - dragDownTime} " +
                                        "item=${item.cw}x${item.ch} at(${item.cx},${item.cy})"
                                )
                                // Stop the child (widget button etc.) from treating this
                                // as its own press.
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
                            val now = ev.eventTime
                            if (now - dragLogAt > 150) {
                                dragLogAt = now
                                val cx0 = v.left + dx + v.width / 2f
                                val cy0 = v.top + dy + v.height / 2f
                                val ptx = Math.round((cx0 - padX) / cellW - item.cw / 2f)
                                    .coerceIn(0, maxOf(0, cols - item.cw))
                                val pty = Math.round((cy0 - padTop) / cellH - item.ch / 2f)
                                    .coerceIn(0, maxOf(0, rows - item.ch))
                                dragDebug(
                                    "move x=${ev.x.toInt()} dx=${dx.toInt()} " +
                                        "center=${cx0.toInt()},${cy0.toInt()} tx=$ptx ty=$pty " +
                                        "free=${fitsAt(item, ptx, pty)}"
                                )
                            }
                            return true
                        }
                    }
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
        val spot = nearestFree(item, tx, ty)
        dragDebug(
            "up center=${centerX.toInt()},${centerY.toInt()} raw=$rawTx,$rawTy " +
                "tx=$tx,$ty free=${fitsAt(item, tx, ty)} spot=${spot.first},${spot.second} " +
                "item=${item.cw}x${item.ch} at(${item.cx},${item.cy})->(${spot.first},${spot.second})"
        )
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

    private fun fitsAt(item: Item, cx: Int, cy: Int): Boolean {
        if (cx < 0 || cy < 0 || cx + item.cw > cols || cy + item.ch > rows) return false
        for (o in items) {
            if (o === item) continue
            if (cx < o.cx + o.cw && cx + item.cw > o.cx && cy < o.cy + o.ch && cy + item.ch > o.cy) {
                return false
            }
        }
        return true
    }

    /** Closest cell to (cx, cy) where the item fits without overlapping others. */
    private fun nearestFree(item: Item, cx: Int, cy: Int): Pair<Int, Int> {
        if (fitsAt(item, cx, cy)) return cx to cy
        var best: Pair<Int, Int>? = null
        var bestD = Int.MAX_VALUE
        for (y in 0..rows - item.ch) {
            for (x in 0..cols - item.cw) {
                if (!fitsAt(item, x, y)) continue
                val d = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                if (d < bestD) {
                    bestD = d
                    best = x to y
                }
            }
        }
        return best ?: (cx to cy)
    }

    // -- Desktop menu ---------------------------------------------------------------

    private fun showDeskMenu() {
        val options = ArrayList<String>()
        options.add("添加小组件")
        options.add("添加应用")
        for (it in items) options.add("移除：" + titleOf(it))

        AlertDialog.Builder(this)
            .setTitle("桌面")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showWidgetPicker()
                    which == 1 -> showAppPicker()
                    else -> removeItem(items[which - 2])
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
            } catch (e: Exception) {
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
        val info: AppWidgetProviderInfo,
        val label: String,
        val sub: String,
        val icon: android.graphics.drawable.Drawable?,
    ) {
        var preview: android.graphics.drawable.Drawable? = null
        var started = false
    }

    private fun showWidgetPicker() {
        val providers = try {
            awm.installedProviders
        } catch (e: Exception) {
            emptyList()
        }
        if (providers.isEmpty()) {
            AlertDialog.Builder(this).setTitle("添加小组件").setMessage("没有可用的小组件").show()
            return
        }
        val density = resources.displayMetrics.density

        val rows = providers.map { info ->
            val label = try {
                info.loadLabel(packageManager).toString()
            } catch (e: Exception) {
                info.provider.flattenToString()
            }
            val w = if (info.minWidth > 0) info.minWidth else 250
            val h = if (info.minHeight > 0) info.minHeight else 120
            val cw = ceil(w / cellDpW()).toInt().coerceIn(1, cols)
            val ch = ceil(h / cellDpH()).toInt().coerceIn(1, rows)
            val icon = try {
                info.loadIcon(this, resources.displayMetrics.densityDpi)
            } catch (e: Exception) {
                null
            }
            WidgetRow(info, label, "${info.provider.packageName} · 占 ${cw}×${ch} 格", icon)
        }

        val filtered = ArrayList<WidgetRow>()
        filtered.addAll(rows)

        val edit = EditText(this).apply {
            hint = "搜索小组件（名称 / 包名）"
            setSingleLine()
            setTextColor(0xFFE9ECF1.toInt())
            setHintTextColor(0x88FFFFFF.toInt())
            setPadding(28, 16, 28, 16)
        }
        val list = ListView(this)
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): Any = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = filtered[position]
                val col = LinearLayout(this@LauncherActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(28, 12, 28, 12)
                }
                val iv = ImageView(this@LauncherActivity)
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                iv.setImageDrawable(row.preview ?: row.icon)
                col.addView(
                    iv,
                    LinearLayout.LayoutParams((126 * density).toInt(), (84 * density).toInt())
                )
                val tv = TextView(this@LauncherActivity).apply {
                    text = row.label + "\n" + row.sub
                    setTextColor(0xFFE9ECF1.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setLineSpacing(0f, 1.2f)
                }
                col.addView(
                    tv,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { leftMargin = (18 * density).toInt() }
                )
                if (row.preview == null && !row.started) {
                    row.started = true
                    Thread({
                        val d = try {
                            row.info.loadPreviewImage(this@LauncherActivity, resources.displayMetrics.densityDpi)
                        } catch (e: Exception) {
                            null
                        }
                        if (d != null) runOnUiThread {
                            row.preview = d
                            notifyDataSetChanged()
                        }
                    }, "widget-preview").start()
                }
                return col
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
        edit.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered.clear()
                if (q.isEmpty()) {
                    filtered.addAll(rows)
                } else {
                    filtered.addAll(rows.filter { it.label.lowercase().contains(q) || it.sub.lowercase().contains(q) })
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
        } catch (e: Exception) {
            false
        }
        Log.i("Launcher", "bind widget $id ${info.provider.flattenToString()} -> $bound")
        if (bound) {
            placeWidget(id, info)
            return
        }
        // No permission yet: let the system show its confirm dialog.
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

    /** First grid position where a cw x ch block fits, row-major. */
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
                        if (used[yy][xx]) { ok = false; break@outer }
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

    // -- App data -------------------------------------------------------------------

    private fun labelOf(pkg: String): String {
        return try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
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

        /** 当前桌面 Activity 实例；ViewerActivity 根据前台是否有 App 窗口调整可聚焦性。 */
        @Volatile
        var instance: LauncherActivity? = null
            private set
    }
}
