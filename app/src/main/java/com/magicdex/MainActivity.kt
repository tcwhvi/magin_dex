package com.magicdex

import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var actionButton: Button
    private lateinit var refreshButton: Button
    private lateinit var configGroup: View
    private lateinit var displayInfoText: TextView
    private lateinit var detectButton: Button
    private lateinit var radioAuto: RadioButton
    private lateinit var radio1080: RadioButton
    private lateinit var radio1440: RadioButton
    private lateinit var radio4k: RadioButton
    private lateinit var dpiLabel: TextView
    private lateinit var dpiSeek: android.widget.SeekBar
    private lateinit var fps60: RadioButton
    private lateinit var fps30: RadioButton
    private lateinit var windowedSwitch: android.widget.CheckBox
    private lateinit var startButton: Button
    private lateinit var viewerButton: Button
    private lateinit var stopButton: Button

    private var detectedW = 1920
    private var detectedH = 1080
    private var detectedRefresh = 60

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        actionButton = findViewById(R.id.actionButton)
        refreshButton = findViewById(R.id.refreshButton)
        configGroup = findViewById(R.id.configGroup)
        displayInfoText = findViewById(R.id.displayInfoText)
        detectButton = findViewById(R.id.detectButton)
        radioAuto = findViewById(R.id.radioAuto)
        radio1080 = findViewById(R.id.radio1080)
        radio1440 = findViewById(R.id.radio1440)
        radio4k = findViewById(R.id.radio4k)
        dpiLabel = findViewById(R.id.dpiLabel)
        dpiSeek = findViewById(R.id.dpiSeek)
        fps60 = findViewById(R.id.fps60)
        fps30 = findViewById(R.id.fps30)
        windowedSwitch = findViewById(R.id.windowedSwitch)
        startButton = findViewById(R.id.startButton)
        viewerButton = findViewById(R.id.viewerButton)
        stopButton = findViewById(R.id.stopButton)

        // A session is already up (e.g. this app was tapped from the cover screen's app
        // tray while folded): go straight to the touchpad instead of showing setup.
        if (ScrcpySession.current != null) {
            startActivity(
                Intent(this, ViewerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            finish()
            return
        }

        // Restore last used DPI and FPS.
        val spec = Prefs.getDisplaySpec(this)
        val sdpi = spec.split("/").getOrNull(1)?.toIntOrNull() ?: 160
        setDpiSlider(sdpi)
        if (Prefs.getMaxFps(this) == 30) fps30.isChecked = true else fps60.isChecked = true
        windowedSwitch.isChecked = Prefs.getWindowed(this)

        dpiSeek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                updateDpiLabel(progress + 120)
            }

            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        refreshButton.setOnClickListener { checkStatus(forceCheck = true) }
        startButton.setOnClickListener { startDex() }
        detectButton.setOnClickListener { refreshDisplayInfo() }
        viewerButton.setOnClickListener {
            startActivity(Intent(this, ViewerActivity::class.java))
        }
        stopButton.setOnClickListener {
            DexService.stop(this)
            statusText.postDelayed({ checkStatus() }, 500)
        }

        // Headless start (used for testing from a computer, and for shortcuts).
        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true &&
            ScrcpySession.current == null
        ) {
            statusText.postDelayed({ startDex() }, 400)
        }
    }

    private fun updateDpiLabel(dpi: Int) {
        dpiLabel.text = "DPI：$dpi（数字越大，界面越大）"
    }

    private fun setDpiSlider(dpi: Int) {
        val clamped = dpi.coerceIn(120, 280)
        dpiSeek.progress = clamped - 120
        updateDpiLabel(clamped)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (ScrcpySession.current != null && !intent.getBooleanExtra(EXTRA_AUTOSTART, false)) {
            // Tapped again while a session is running (cover tray after folding, or the
            // app icon): straight to the touchpad, same as a cold start with a session.
            startActivity(Intent(this, ViewerActivity::class.java))
            finish()
            return
        }
        if (intent.getBooleanExtra(EXTRA_AUTOSTART, false) && ScrcpySession.current == null) {
            startDex()
        }
    }

    override fun onResume() {
        super.onResume()
        val fromPairing = intent?.getBooleanExtra(EXTRA_FROM_PAIRING, false) == true
        if (fromPairing) {
            intent.removeExtra(EXTRA_FROM_PAIRING)
        }
        checkStatus(forceCheck = fromPairing)
        refreshDisplayInfo()
    }

    /** Reads the attached external display and fills resolution/DPI automatically. */
    private fun refreshDisplayInfo() {
        val dm = getSystemService(DisplayManager::class.java)
        // The Flip's cover display is also a non-default display (748×720): pick
        // the largest candidate so the real external screen wins.
        val d = dm?.displays
            ?.filter {
                it.displayId != android.view.Display.DEFAULT_DISPLAY &&
                    !it.name.equals("scrcpy", ignoreCase = true) &&
                    it.isValid
            }
            ?.maxByOrNull { it.width.toLong() * it.height }
        if (d == null) {
            displayInfoText.text = "未检测到外接显示器。接好显示器后点「重新检测」。"
            radioAuto.text = "跟随显示器（未检测，用 1920×1080）"
            return
        }
        val mode = d.mode
        detectedW = mode.physicalWidth
        detectedH = mode.physicalHeight
        detectedRefresh = Math.round(d.refreshRate)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        d.getRealMetrics(metrics)
        var dpi = metrics.densityDpi
        // EDID-missing devices (e.g. glasses) report nonsense; fall back by resolution.
        if (dpi < 130 || dpi > 320) {
            dpi = when {
                detectedW >= 3840 -> 221
                detectedW >= 2560 -> 200
                else -> 160
            }
        }
        displayInfoText.text = "${d.name} · ${detectedW}×${detectedH} @${detectedRefresh}Hz"
        radioAuto.text = "跟随显示器（${detectedW}×${detectedH}）"
        setDpiSlider(dpi)
    }

    private fun checkStatus(forceCheck: Boolean = false) {
        if (ScrcpySession.current != null) {
            showRunningState()
            return
        }

        lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                Adb.getConnectionStatus(this@MainActivity, forceCheck)
            }

            when (status) {
                Adb.ConnectionStatus.CONNECTED -> {
                    showConnectedState()
                    stopService(Intent(this@MainActivity, PairingInputService::class.java))
                    Prefs.setHasPairedBefore(this@MainActivity)
                    acquireWirelessDebuggingPermission()
                }
                else -> {
                    // Holding WRITE_SECURE_SETTINGS lets us switch wireless debugging
                    // back on ourselves (it turns off on reboot / network change).
                    if (Prefs.hasPairedBefore(this@MainActivity) &&
                        !WirelessDebugging.isEnabled(this@MainActivity) &&
                        WirelessDebugging.canToggle(this@MainActivity)
                    ) {
                        statusText.text = "正在打开无线调试…"
                        val enabled = WirelessDebugging.enable(this@MainActivity)
                        if (enabled) {
                            checkStatus(forceCheck = true)
                            return@launch
                        }
                    }
                    showSetupChecklist()
                }
            }
        }
    }

    private fun acquireWirelessDebuggingPermission() {
        if (permissionGrantAttempted || WirelessDebugging.canToggle(this)) return
        permissionGrantAttempted = true
        lifecycleScope.launch {
            WirelessDebugging.tryAcquireTogglePermission(this@MainActivity)
        }
    }

    private fun showRunningState() {
        val displayId = ScrcpySession.current?.displayId ?: -1
        statusText.text = if (displayId >= 0) {
            "外接屏运行中（display $displayId）。\n\n返回查看器可继续操作，或用通知栏里的 Stop 结束。"
        } else {
            statusText.postDelayed({ if (ScrcpySession.current != null) checkStatus() }, 1000)
            "外接屏启动中…"
        }
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.GONE
        configGroup.visibility = View.GONE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.VISIBLE
        stopButton.visibility = View.VISIBLE
    }

    private fun showConnectedState() {
        statusText.text = "✅ ADB 已连接。"
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.VISIBLE
        configGroup.visibility = View.VISIBLE
        startButton.visibility = View.VISIBLE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    private fun showSetupChecklist() {
        val devModeEnabled = isDeveloperOptionsEnabled()
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()

        val step1 = if (devModeEnabled) "✅" else "⬜"
        val step2 = if (notificationsEnabled) "✅" else "⬜"
        val step3 = if (devModeEnabled && notificationsEnabled) "⬜" else "⚪"

        statusText.text = buildString {
            append("设置进度：\n\n")
            append("$step1 第 1 步：打开开发者选项\n")
            if (!devModeEnabled) {
                append("   • 设置 → 关于手机 → 软件信息\n")
                append("   • 连点「版本号」7 次\n\n")
            } else {
                append("   已完成！\n\n")
            }
            append("$step2 第 2 步：开启通知\n")
            if (!notificationsEnabled) {
                append("   • 用来输入配对码\n\n")
            } else {
                append("   已完成！\n\n")
            }
            append("$step3 第 3 步：与无线 ADB 配对\n")
            if (devModeEnabled && notificationsEnabled) {
                append("   • 点下面的「开始配对」\n")
                append("   • 在无线调试里点「使用配对码配对设备」\n")
                append("   • 在 MagicDex 通知里输入配对码")
            } else {
                append("   请先完成前面的步骤\n")
            }
        }

        when {
            !devModeEnabled -> {
                actionButton.text = "打开设置"
                actionButton.setOnClickListener {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(this, "请手动打开设置", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            !notificationsEnabled -> {
                actionButton.text = "开启通知"
                actionButton.setOnClickListener {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    )
                }
            }
            else -> {
                actionButton.text = "开始配对"
                actionButton.setOnClickListener { startPairing() }
            }
        }

        actionButton.visibility = View.VISIBLE
        refreshButton.visibility = View.VISIBLE
        configGroup.visibility = View.GONE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    private fun startPairing() {
        startService(Intent(this, PairingInputService::class.java))
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (ex: Exception) {
                Toast.makeText(
                    this,
                    "请手动打开 设置 → 开发者选项 → 无线调试",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startDex() {
        // Folded, the system reroutes every activity launch to the cover display (an
        // in-app ActivityOptions launch with the virtual display id is rerouted too,
        // verified), so the external screen can never host an app. The cover display is
        // the only one that is on while the phone is closed — checking it directly is
        // more reliable than asking which display this activity happens to run on
        // (that is null while the screen sleeps, and can be the external display).
        val dm = getSystemService(DisplayManager::class.java)
        val coverOn = dm?.getDisplay(COVER_DISPLAY_ID)?.state == android.view.Display.STATE_ON
        if (coverOn) {
            android.widget.Toast.makeText(
                this,
                "现在是合盖状态：请展开手机再启动（合盖时应用无法放到外接屏）",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        val (w, h) = when {
            radio1080.isChecked -> 1920 to 1080
            radio1440.isChecked -> 2560 to 1440
            radio4k.isChecked -> 3840 to 2160
            else -> detectedW to detectedH
        }
        val dpi = dpiSeek.progress + 120
        Prefs.setDisplaySpec(this, "${w}x${h}/${dpi}")
        Prefs.setMaxFps(this, if (fps30.isChecked) 30 else 60)
        Prefs.setWindowed(this, windowedSwitch.isChecked)

        DexService.start(this)
        startActivity(Intent(this, ViewerActivity::class.java))
    }

    private fun isDeveloperOptionsEnabled(): Boolean {
        return try {
            Settings.Global.getInt(
                contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) == 1
        } catch (e: Exception) {
            true
        }
    }

    companion object {
        /** Set by [PairingInputService] when it brings the app forward after pairing. */
        const val EXTRA_FROM_PAIRING = "com.magicdex.FROM_PAIRING"

        /** Launches a session immediately, without touching the UI. */
        const val EXTRA_AUTOSTART = "com.magicdex.AUTOSTART"

        /** The Flip's cover display: on exactly while the phone is closed. */
        private const val COVER_DISPLAY_ID = 1

        // Only try the self-grant once per session.
        private var permissionGrantAttempted = false
    }
}
