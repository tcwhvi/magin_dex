package com.magicdex

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.BatteryManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 手机屏「状态」页：手机电量/温度、外接键鼠名称与电量、按键丢包率/队列/无线调试、
 * 外接屏分辨率/DPI。
 *
 * 外屏（小屏，360×374dp 左右）和内屏（大屏）分别排版：都是 2 列 × 3 行的数据块，
 * 外屏用紧凑字号和 70dp 矮块，内屏用大字号和 122dp 高块并多一行细节。
 * 只在 [setActive] 为 true 时轮询；不显示也不探测 ADB 延迟。
 */
class StatusPanel(
    private val activity: Activity,
    private val sessionProvider: () -> ScrcpySession?,
) : FrameLayout(activity) {

    companion object {
        private const val POLL_MS = 1000L
        private const val PROBE_EVERY_TICKS = 10
        private const val COVER_DISPLAY_ID = 1

        private val PHONE_SUPPLY = Regex("battery|usb|wireless|dc|main|wlan|ac|otg|pc|bms|smb|charger|fuel")
        private val CPU_ZONE = Regex("cpu|soc|exynos|tsens|cluster|core|gpu|board")

        /** 一条 shell 同时读 power_supply（键鼠电量）与 thermal_zone（CPU 温度）。
         *  用 sh 内建 read 代替 cat：几十个 thermal_zone 不用 fork 上百个进程，1 秒内能跑完。 */
        private const val PROBE_CMD =
            "echo '##PS'; for d in /sys/class/power_supply/*; do n=; c=; " +
                "read n < \"\$d/name\" 2>/dev/null; read c < \"\$d/capacity\" 2>/dev/null; " +
                "[ -n \"\$c\" ] && echo \"\$n|\$c\"; done; " +
                "echo '##TH'; for z in /sys/class/thermal/thermal_zone*; do t=; v=; " +
                "read t < \"\$z/type\" 2>/dev/null; read v < \"\$z/temp\" 2>/dev/null; " +
                "[ -n \"\$v\" ] && echo \"\$t|\$v\"; done; echo '##END'"
    }

    private val colorWhite = 0xFFF2F5F8.toInt()
    private val colorSub = 0xFFB9C2CE.toInt()
    private val colorMuted = 0xFF8E99A8.toInt()
    private val colorGreen = 0xFF5BD68A.toInt()
    private val colorAmber = 0xFFF2B84B.toInt()

    private class Tile(
        val root: LinearLayout,
        val title: TextView,
        val value: TextView,
        val sub: TextView,
        val extra: TextView?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var active = false
    private var batteryRegistered = false
    private var compact = false

    private var tiles: List<Tile> = emptyList()
    private var statePill: TextView? = null
    private var contentRoot: LinearLayout? = null
    private var basePadTop = 0
    private var topInsetPx = 0

    // -- 状态数据 -----------------------------------------------------------------
    private var batteryPct = -1
    private var batteryTemp = Float.NaN
    private var charging = false
    private var cpuTemp = Float.NaN
    private val powerSupplies = mutableListOf<Pair<String, String>>()
    private var externalKeyboards: List<String> = emptyList()
    private var externalMice: List<String> = emptyList()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val t = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            batteryTemp = if (t != Int.MIN_VALUE && t > 0) t / 10f else Float.NaN
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            charging = plugged != 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            render()
        }
    }

    init {
        setBackgroundColor(0xFF0E1116.toInt())
        isClickable = true
        build()
    }

    private fun isCompactDisplay(): Boolean {
        val id = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        if (id == COVER_DISPLAY_ID) return true
        val dm = resources.displayMetrics
        return dm.heightPixels / dm.density < 560f
    }

    /** 折叠 / 展开换屏后按新屏尺寸重排。 */
    fun onDisplayChanged() {
        if (isCompactDisplay() != compact) build()
    }

    /** 内屏顶部状态栏高度（px）：内容下移，标题不被时间和电池图标压住。 */
    fun setTopInset(px: Int) {
        if (px == topInsetPx) return
        topInsetPx = px
        contentRoot?.let { c ->
            c.setPadding(c.paddingLeft, basePadTop + px, c.paddingRight, c.paddingBottom)
        }
    }

    private fun build() {
        compact = isCompactDisplay()
        removeAllViews()
        tiles = emptyList()
        statePill = null

        basePadTop = dp(if (compact) 7 else 22)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(if (compact) 12 else 20),
                basePadTop + topInsetPx,
                dp(if (compact) 12 else 20),
                dp(if (compact) 52 else 76)
            )
            if (compact) {
                // 外屏：2×3 数据块按权重撑满整块可用高度，不留大片空白。
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
        }
        contentRoot = content
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(content)
        }
        addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 标题行
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(if (compact) 5 else 12))
        }
        header.addView(text("状态", if (compact) 13f else 20f, colorWhite, bold = true))
        header.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        statePill = text("实时", if (compact) 9.5f else 12f, colorGreen).apply {
            setBackgroundResource(R.drawable.panel_pill_bg)
            setPadding(
                dp(if (compact) 6 else 9), dp(if (compact) 2 else 3),
                dp(if (compact) 6 else 9), dp(if (compact) 2 else 3)
            )
        }
        header.addView(statePill)
        content.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 2 列 × 3 行数据块
        val gap = dp(if (compact) 7 else 12)
        val rowH = dp(if (compact) 70 else 122)
        val titles = listOf("手机电量", "电池温度", "键盘", "鼠标", "按键丢包率", "外接显示")
        val list = ArrayList<Tile>()
        var idx = 0
        for (r in 0 until 3) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val tile = makeTile(titles[idx++])
                val lp = if (compact) {
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                } else {
                    LinearLayout.LayoutParams(0, rowH, 1f)
                }
                if (c == 0) lp.rightMargin = gap else lp.leftMargin = gap
                row.addView(tile.root, lp)
                list.add(tile)
            }
            val rlp = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowH)
            }
            if (r > 0) rlp.topMargin = gap
            content.addView(row, rlp)
        }
        tiles = list
        render()
    }

    private fun makeTile(title: String): Tile {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (compact) gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.panel_card_bg)
            setPadding(
                dp(if (compact) 12 else 14),
                dp(if (compact) 7 else 12),
                dp(if (compact) 12 else 14),
                dp(if (compact) 7 else 12)
            )
        }
        val t = text(title, if (compact) 10f else 12f, colorMuted)
        val v = text("—", if (compact) 21f else 28f, colorWhite, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val s = text("—", if (compact) 10f else 12.5f, colorSub).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        root.addView(t)
        root.addView(
            v,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 1 else 4) }
        )
        root.addView(
            s,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 1 else 3) }
        )
        val extra = if (compact) null else {
            text("", 11.5f, colorMuted).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }.also {
                root.addView(
                    it,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                )
            }
        }
        return Tile(root, t, v, s, extra)
    }

    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        if (on) {
            if (!batteryRegistered) {
                try {
                    activity.registerReceiver(
                        batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                    )
                    batteryRegistered = true
                } catch (_: Exception) {
                }
            }
            startPolling()
        } else {
            pollJob?.cancel()
            pollJob = null
            if (batteryRegistered) {
                try {
                    activity.unregisterReceiver(batteryReceiver)
                } catch (_: Exception) {
                }
                batteryRegistered = false
            }
        }
    }

    /** 页面刚打开时立刻重来一轮。 */
    fun refreshNow() {
        if (!active) return
        startPolling()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (isActive) {
                if (tick % PROBE_EVERY_TICKS == 0) {
                    val s = sessionProvider()
                    if (s != null) {
                        try {
                            parseDeviceProbe(s.shell(PROBE_CMD, 8000L))
                            android.util.Log.i(
                                "StatusPanel",
                                "probe: ps=${powerSupplies.size} cpu=$cpuTemp"
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
                refreshInputDevices()
                render()
                tick++
                delay(POLL_MS)
            }
        }
    }

    private fun refreshInputDevices() {
        val im = activity.getSystemService(InputManager::class.java) ?: return
        val kbd = mutableListOf<String>()
        val mouse = mutableListOf<String>()
        for (id in im.inputDeviceIds) {
            val d = im.getInputDevice(id) ?: continue
            if (!d.isExternal) continue
            val src = d.sources
            val name = d.name ?: continue
            if (src and InputDevice.SOURCE_KEYBOARD != 0 && !kbd.contains(name)) kbd.add(name)
            if (src and InputDevice.SOURCE_MOUSE != 0 && !mouse.contains(name)) mouse.add(name)
        }
        externalKeyboards = kbd
        externalMice = mouse
    }

    private fun parseDeviceProbe(out: String) {
        powerSupplies.clear()
        cpuTemp = Float.NaN
        var section = ""
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            if (line == "##PS") {
                section = "ps"
                continue
            }
            if (line == "##TH") {
                section = "th"
                continue
            }
            if (line == "##END") {
                section = ""
                continue
            }
            if (!line.contains('|')) continue
            val a = line.substringBefore('|').trim()
            val b = line.substringAfter('|').trim()
            if (section == "ps") {
                if (a.isEmpty() || b.isEmpty()) continue
                if (PHONE_SUPPLY.containsMatchIn(a.lowercase())) continue
                powerSupplies.add(a to b)
            } else if (section == "th") {
                val t = b.toFloatOrNull() ?: continue
                val c = if (t > 1000f) t / 1000f else t
                if (c in 15f..115f && CPU_ZONE.containsMatchIn(a.lowercase())) {
                    if (cpuTemp.isNaN() || c > cpuTemp) cpuTemp = c
                }
            }
        }
    }

    private fun roleOfSupply(name: String): String? {
        val l = name.lowercase()
        return when {
            l.contains("kbd") || l.contains("keyboard") || l.contains("key") ||
                l.contains("kb-") || l.endsWith("kb") -> "kbd"
            l.contains("mouse") || l.contains("mou") -> "mouse"
            else -> null
        }
    }

    private fun deviceBatteryCaps(): Pair<String?, String?> {
        var kbd: String? = null
        var mouse: String? = null
        val generic = mutableListOf<String>()
        for ((n, cap) in powerSupplies) {
            when (roleOfSupply(n)) {
                "kbd" -> if (kbd == null) kbd = cap
                "mouse" -> if (mouse == null) mouse = cap
                else -> generic.add(cap)
            }
        }
        if (generic.isNotEmpty() && (externalKeyboards.isNotEmpty() || externalMice.isNotEmpty())) {
            for (cap in generic) {
                if (kbd == null && externalKeyboards.isNotEmpty()) {
                    kbd = cap
                } else if (mouse == null && externalMice.isNotEmpty()) {
                    mouse = cap
                }
            }
        }
        return kbd to mouse
    }

    private fun render() {
        if (tiles.size < 6) return
        val tPhone = tiles[0]
        val tTemp = tiles[1]
        val tKbd = tiles[2]
        val tMouse = tiles[3]
        val tLoss = tiles[4]
        val tDisplay = tiles[5]

        // 手机电量
        tPhone.value.text = if (batteryPct >= 0) "$batteryPct%" else "—"
        tPhone.sub.text = when {
            charging && batteryPct >= 100 -> "已充满"
            charging -> "充电中"
            batteryPct >= 0 -> "未充电"
            else -> "—"
        }
        tPhone.sub.setTextColor(if (charging) colorGreen else colorMuted)

        // 电池 / CPU 温度
        val bt = if (batteryTemp.isNaN()) "—"
        else String.format(Locale.US, "%.1f°C", batteryTemp)
        val ct = if (cpuTemp.isNaN()) "—"
        else String.format(Locale.US, "%.1f°C", cpuTemp)
        tTemp.value.text = bt
        if (compact) {
            tTemp.sub.text = "CPU $ct"
        } else {
            tTemp.sub.text = "电池温度"
            tTemp.extra?.text = "CPU $ct"
        }
        tTemp.sub.setTextColor(
            if (!batteryTemp.isNaN() && batteryTemp >= 42f) colorAmber else colorSub
        )

        // 键鼠
        val (kbdCap, mouseCap) = deviceBatteryCaps()
        tKbd.value.text = kbdCap?.let { "$it%" } ?: "—"
        tKbd.sub.text = externalKeyboards.firstOrNull() ?: "未连接"
        tMouse.value.text = mouseCap?.let { "$it%" } ?: "—"
        tMouse.sub.text = externalMice.firstOrNull() ?: "未连接"
        tKbd.sub.setTextColor(if (externalKeyboards.isEmpty()) colorMuted else colorSub)
        tMouse.sub.setTextColor(if (externalMice.isEmpty()) colorMuted else colorSub)

        // 按键丢包率 / 队列 / 无线调试
        val ctrl = sessionProvider()?.controller
        val sent = ctrl?.keyEvents ?: 0
        val dropped = ctrl?.keyDropped ?: 0
        val queue = ctrl?.queueDepth ?: 0
        val total = sent + dropped
        val rate = if (total > 0) dropped * 100f / total else 0f
        val adbWifi = try {
            Settings.Global.getInt(activity.contentResolver, "adb_wifi_enabled", 0) == 1
        } catch (_: Exception) {
            false
        }
        tLoss.value.text = String.format(Locale.US, "%.1f%%", rate)
        tLoss.value.setTextColor(if (dropped > 0) colorAmber else colorWhite)
        if (compact) {
            tLoss.sub.text = "去重 $dropped · 队列 $queue · 无线${if (adbWifi) "开" else "关"}"
        } else {
            tLoss.sub.text = "去重 $dropped 次 / 共 $total 次"
            tLoss.extra?.text = "队列 $queue · 无线调试 ${if (adbWifi) "开" else "关"}"
        }

        // 外接显示
        renderDisplay(tDisplay)

        statePill?.text = "实时"
    }

    private fun renderDisplay(t: Tile) {
        val dm = activity.getSystemService(DisplayManager::class.java)
        val myId = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        val virtualId = sessionProvider()?.displayId ?: -1
        val ext = dm?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.filter { d ->
                d.displayId != Display.DEFAULT_DISPLAY &&
                    d.displayId != COVER_DISPLAY_ID &&
                    d.displayId != myId &&
                    d.displayId != virtualId &&
                    !d.name.equals("scrcpy", ignoreCase = true) &&
                    !d.name.equals("magicdex", ignoreCase = true)
            }?.maxByOrNull { it.width.toLong() * it.height }
        // "1920×1080" 这种长数值在小块里用默认 28sp 会被省略号截断，单独调小一点。
        t.value.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 18f else 22f)
        if (ext != null) {
            t.value.text = "${ext.width}×${ext.height}"
            val hz = ext.mode?.refreshRate?.let { String.format(Locale.US, "%.0f", it) } ?: "—"
            val metrics = android.util.DisplayMetrics()
            ext.getRealMetrics(metrics)
            t.sub.text = "${metrics.densityDpi} dpi · $hz Hz"
            t.extra?.text = "外接屏 / 眼镜"
        } else {
            val s = sessionProvider()
            t.value.text = "未连接"
            t.sub.text = if (s != null && s.videoWidth > 0) {
                "虚拟屏 ${s.videoWidth}×${s.videoHeight}"
            } else {
                "未检测到外接屏"
            }
            t.extra?.text = "外接屏 / 眼镜"
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(
        s: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView = TextView(activity).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        includeFontPadding = false
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    override fun onDetachedFromWindow() {
        setActive(false)
        scope.cancel()
        super.onDetachedFromWindow()
    }
}
