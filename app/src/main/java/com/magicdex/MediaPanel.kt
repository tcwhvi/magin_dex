package com.magicdex

import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
 * 手机屏「媒体」页：控制手机本机的媒体会话（音频本来就留在手机）。
 *
 * 外屏（小屏）用横向紧凑排版（封面在左、歌名在右），内屏用居中的大排版；
 * 折叠 / 展开换屏后按新屏尺寸重排。元数据每 500ms 轮询比对，切歌后标题会跟着更新。
 */
class MediaPanel(
    private val activity: Activity,
    private val sessionProvider: () -> ScrcpySession?,
) : FrameLayout(activity) {

    companion object {
        private const val POLL_MS = 500L
        private const val GRANT_RETRY_MS = 4000L
        private const val COVER_DISPLAY_ID = 1
    }

    private val colorWhite = 0xFFF2F5F8.toInt()
    private val colorSub = 0xFFB9C2CE.toInt()
    private val colorMuted = 0xFF8E99A8.toInt()
    private val colorAccent = 0xFF6FB3FF.toInt()
    private val colorGreen = 0xFF5BD68A.toInt()
    private val colorAmber = 0xFFF2B84B.toInt()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var active = false
    private var compact = false

    private val audioManager = activity.getSystemService(AudioManager::class.java)
    private val sessionManager = activity.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(activity, MediaListenerService::class.java)

    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var durationMs = 0L
    private var playing = false
    private var userSeeking = false
    private var volumeDragging = false
    private var lastGrantAttempt = 0L
    private var lastMetaSig: String? = null
    private var hasArt = false
    private var contentRoot: LinearLayout? = null
    private var basePadTop = 0
    private var topInsetPx = 0

    private lateinit var statePill: TextView
    private lateinit var artView: ImageView
    private lateinit var titleView: TextView
    private lateinit var artistView: TextView
    private lateinit var progressBar: SeekBar
    private lateinit var timeCur: TextView
    private lateinit var timeTotal: TextView
    private lateinit var playButton: ImageButton
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var permRow: LinearLayout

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
        lastMetaSig = null

        basePadTop = dp(if (compact) 6 else 16)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // 内外屏都整块垂直居中：外屏用较小尺寸，内屏用大尺寸。
            gravity = Gravity.CENTER
            if (compact) {
                setPadding(dp(12), basePadTop + topInsetPx, dp(12), dp(52))
            } else {
                setPadding(dp(20), basePadTop + topInsetPx, dp(20), dp(76))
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
            setPadding(0, 0, 0, dp(if (compact) 2 else 6))
        }
        header.addView(text("媒体", if (compact) 13f else 20f, colorWhite, bold = true))
        header.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        statePill = text("未播放", if (compact) 9.5f else 12f, colorMuted).apply {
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

        // 封面 + 歌名：内外屏都是上下居中的竖排，外屏尺寸小一号
        val artSizeDp = if (compact) 100 else 160
        titleView = text("未在播放", if (compact) 15f else 22f, colorWhite, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        artistView = text("在手机上播放音乐 / 视频后，这里会出现播放控制", if (compact) 10.5f else 14f, colorSub).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        artView = ImageView(activity).apply {
            setBackgroundResource(R.drawable.panel_card_bg)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(if (compact) 30 else 46)
            setPadding(pad, pad, pad, pad)
            setImageResource(R.drawable.ic_mode_media)
            imageTintList = ColorStateList.valueOf(colorMuted)
        }
        val artSize = dp(artSizeDp)
        content.addView(
            artView,
            LinearLayout.LayoutParams(artSize, artSize).apply { topMargin = dp(if (compact) 4 else 18) }
        )
        content.addView(
            titleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 8 else 18) }
        )
        content.addView(
            artistView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 3 else 6) }
        )

        // 进度条
        progressBar = SeekBar(activity).apply {
            max = 1000
            isFocusable = false
            progressTintList = ColorStateList.valueOf(colorAccent)
            thumbTintList = ColorStateList.valueOf(colorAccent)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && durationMs > 0) {
                        timeCur.text = formatTime(durationMs * progress / 1000)
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    userSeeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val c = controller
                    if (c != null && durationMs > 0) {
                        c.transportControls.seekTo(durationMs * (bar?.progress ?: 0) / 1000)
                    }
                    userSeeking = false
                }
            })
        }
        content.addView(
            progressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(if (compact) 28 else 40)
            ).apply { topMargin = dp(if (compact) 2 else 8) }
        )

        val timeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeCur = text("00:00", if (compact) 10f else 12f, colorMuted)
        timeRow.addView(timeCur)
        timeRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        timeTotal = text("--:--", if (compact) 10f else 12f, colorMuted)
        timeRow.addView(timeTotal)
        content.addView(
            timeRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 传输控制
        val transport = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val prev = transportButton(R.drawable.ic_media_prev, if (compact) 40 else 54, if (compact) 9 else 12, 0) {
            controller?.transportControls?.skipToPrevious()
        }
        playButton = transportButton(
            R.drawable.ic_media_play, if (compact) 50 else 70, if (compact) 13 else 18,
            R.drawable.media_play_bg
        ) {
            val c = controller ?: return@transportButton
            if (playing) c.transportControls.pause() else c.transportControls.play()
        }
        val next = transportButton(R.drawable.ic_media_next, if (compact) 40 else 54, if (compact) 9 else 12, 0) {
            controller?.transportControls?.skipToNext()
        }
        transport.addView(prev)
        transport.addView(View(activity), LinearLayout.LayoutParams(dp(if (compact) 26 else 36), 1))
        transport.addView(playButton)
        transport.addView(View(activity), LinearLayout.LayoutParams(dp(if (compact) 26 else 36), 1))
        transport.addView(next)
        content.addView(
            transport,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 2 else 8) }
        )

        // 音量
        val volRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        volRow.addView(text("音量", if (compact) 11f else 13f, colorMuted))
        volumeBar = SeekBar(activity).apply {
            isFocusable = false
            progressTintList = ColorStateList.valueOf(colorAccent)
            thumbTintList = ColorStateList.valueOf(colorAccent)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0)
                        updateVolumeLabel(progress, bar?.max ?: 1)
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    volumeDragging = true
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    volumeDragging = false
                }
            })
        }
        volRow.addView(
            volumeBar,
            LinearLayout.LayoutParams(0, dp(if (compact) 26 else 34), 1f).apply {
                leftMargin = dp(if (compact) 4 else 8)
                rightMargin = dp(if (compact) 4 else 8)
            }
        )
        volumeLabel = text("—", if (compact) 11f else 13f, colorMuted).apply {
            gravity = Gravity.END
            minWidth = dp(if (compact) 34 else 42)
        }
        volRow.addView(volumeLabel)
        content.addView(
            volRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(if (compact) 6 else 16) }
        )

        // 权限兜底提示
        permRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        val permHint = text(
            "读取媒体信息需要通知使用权（会话启动时自动授权，失败可点下面手动开启）",
            if (compact) 10f else 12f, colorAmber
        ).apply {
            gravity = Gravity.CENTER
        }
        permRow.addView(permHint)
        val permBtn = text("去开启通知使用权", if (compact) 10.5f else 12f, colorAccent).apply {
            setBackgroundResource(R.drawable.panel_pill_bg)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            isClickable = true
            setOnClickListener {
                try {
                    activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }
        permRow.addView(
            permBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )
        content.addView(
            permRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        // 手机媒体音量初始值
        audioManager?.let { am ->
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            volumeBar.max = max
            volumeBar.progress = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            updateVolumeLabel(volumeBar.progress, max)
        }

        updateMetadata(force = true)
        updateFromController()
    }

    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        if (on) {
            startPolling()
        } else {
            pollJob?.cancel()
            pollJob = null
            unbind()
            playing = false
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (isActive) {
                if (tick % 4 == 0) {
                    refreshSessions()
                } else {
                    updateMetadata()
                    updateFromController()
                }
                tick++
                delay(POLL_MS)
            }
        }
    }

    private fun ensureListenerAccess() {
        val nm = activity.getSystemService(NotificationManager::class.java)
        val has = try {
            nm?.isNotificationListenerAccessGranted(listenerComponent) == true
        } catch (_: Exception) {
            false
        }
        if (has) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastGrantAttempt < GRANT_RETRY_MS) return
        lastGrantAttempt = now
        val s = sessionProvider() ?: return
        scope.launch {
            try {
                s.shell("cmd notification allow_listener ${listenerComponent.flattenToString()}", 4000L)
            } catch (_: Exception) {
            }
        }
    }

    private fun refreshSessions() {
        ensureListenerAccess()
        val list: List<MediaController> = try {
            val sessions = sessionManager?.getActiveSessions(listenerComponent) ?: emptyList()
            permRow.visibility = View.GONE
            sessions
        } catch (_: SecurityException) {
            permRow.visibility = View.VISIBLE
            emptyList()
        } catch (_: Exception) {
            permRow.visibility = View.VISIBLE
            emptyList()
        }
        // 优先播放中的会话；没有就取最近更新的一个
        val best = list.sortedWith(
            compareByDescending<MediaController> {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            }.thenByDescending { it.playbackState?.lastPositionUpdateTime ?: 0L }
        ).firstOrNull()
        bind(best)
        updateFromController()
    }

    private fun bind(newController: MediaController?) {
        val cur = controller
        if (newController != null && cur != null &&
            newController.sessionToken == cur.sessionToken
        ) {
            controller = newController
            return
        }
        unbind()
        controller = newController
        lastMetaSig = null
        hasArt = false
        if (newController != null) {
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    updateFromController()
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    updateMetadata(force = true)
                    updateFromController()
                }

                override fun onSessionDestroyed() {
                    bind(null)
                    updateMetadata(force = true)
                    updateFromController()
                }
            }
            callback = cb
            newController.registerCallback(cb, Handler(Looper.getMainLooper()))
        }
        updateMetadata(force = true)
    }

    private fun unbind() {
        val c = controller
        val cb = callback
        if (c != null && cb != null) {
            try {
                c.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        callback = null
    }

    private fun updateMetadata(force: Boolean = false) {
        if (!::titleView.isInitialized) return
        val c = controller
        if (c == null) {
            if (force || lastMetaSig != "<none>") {
                lastMetaSig = "<none>"
                hasArt = false
                durationMs = 0L
                titleView.text = "未在播放"
                artistView.text = "在手机上播放音乐 / 视频后，这里会出现播放控制"
                showPlaceholderArt()
            }
            return
        }
        val md = try {
            c.metadata
        } catch (_: Exception) {
            null
        }
        val desc = try {
            md?.description
        } catch (_: Exception) {
            null
        }
        val title = desc?.title?.toString() ?: md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val artist = desc?.subtitle?.toString()
            ?: md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val sig = "${title.orEmpty()}|${artist.orEmpty()}|${album.orEmpty()}|$dur"
        if (!force && sig == lastMetaSig) return
        lastMetaSig = sig
        durationMs = dur
        titleView.text = title?.takeIf { it.isNotBlank() } ?: "正在播放"
        val sub = listOfNotNull(artist, album).filter { it.isNotBlank() }.joinToString(" · ")
        artistView.text = sub.ifBlank { "—" }
        val bmp: Bitmap? = try {
            desc?.iconBitmap
        } catch (_: Exception) {
            null
        }
        if (bmp != null) {
            hasArt = true
            artView.setImageBitmap(bmp)
            artView.imageTintList = null
            artView.scaleType = ImageView.ScaleType.CENTER_CROP
            artView.setPadding(0, 0, 0, 0)
        } else {
            showPlaceholderArt()
        }
    }

    private fun showPlaceholderArt() {
        hasArt = false
        artView.setImageResource(R.drawable.ic_mode_media)
        artView.imageTintList = ColorStateList.valueOf(colorMuted)
        artView.scaleType = ImageView.ScaleType.FIT_CENTER
        val pad = dp(if (compact) 30 else 46)
        artView.setPadding(pad, pad, pad, pad)
    }

    private fun updateFromController() {
        if (!::statePill.isInitialized) return
        val c = controller
        val st = c?.playbackState
        val isPlay = st?.state == PlaybackState.STATE_PLAYING
        playing = isPlay

        statePill.text = when {
            c == null || st == null -> "未播放"
            st.state == PlaybackState.STATE_PLAYING -> "播放中"
            st.state == PlaybackState.STATE_BUFFERING -> "缓冲中"
            st.state == PlaybackState.STATE_PAUSED -> "已暂停"
            st.state == PlaybackState.STATE_STOPPED -> "已停止"
            else -> "待机"
        }
        statePill.setTextColor(
            when {
                isPlay -> colorGreen
                st?.state == PlaybackState.STATE_PAUSED -> colorAmber
                else -> colorMuted
            }
        )
        playButton.setImageResource(
            if (isPlay) R.drawable.ic_media_pause else R.drawable.ic_media_play
        )

        if (!userSeeking) {
            val dur = durationMs
            val pos = positionOf(st, dur)
            progressBar.isEnabled = c != null && dur > 0
            if (dur > 0) {
                progressBar.progress = (pos.coerceIn(0L, dur) * 1000 / dur).toInt()
                timeTotal.text = formatTime(dur)
            } else {
                progressBar.progress = 0
                timeTotal.text = "--:--"
            }
            timeCur.text = formatTime(pos)
        }

        if (!volumeDragging) {
            audioManager?.let { am ->
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
                if (volumeBar.max != max) volumeBar.max = max
                if (volumeBar.progress != cur) volumeBar.progress = cur
                updateVolumeLabel(cur, max)
            }
        }
    }

    private fun positionOf(st: PlaybackState?, dur: Long): Long {
        if (st == null) return 0L
        var pos = st.position
        if (st.state == PlaybackState.STATE_PLAYING) {
            val dt = SystemClock.elapsedRealtime() - st.lastPositionUpdateTime
            if (dt > 0) pos += (dt * st.playbackSpeed).toLong()
        }
        if (dur > 0) pos = pos.coerceIn(0L, dur)
        return pos.coerceAtLeast(0L)
    }

    private fun updateVolumeLabel(progress: Int, max: Int) {
        val pct = if (max > 0) (progress * 100f / max).toInt() else 0
        volumeLabel.text = "$pct%"
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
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

    private fun transportButton(
        iconRes: Int,
        sizeDp: Int,
        paddingDp: Int,
        bgRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(activity).apply {
        setImageResource(iconRes)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        if (bgRes != 0) setBackgroundResource(bgRes) else background = null
        imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
        isFocusable = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    override fun onDetachedFromWindow() {
        setActive(false)
        scope.cancel()
        super.onDetachedFromWindow()
    }
}
