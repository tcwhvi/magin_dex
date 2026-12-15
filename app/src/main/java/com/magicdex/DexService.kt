package com.magicdex

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that owns the DeX session. Its notification is the guaranteed
 * way to stop everything even if the viewer UI is gone.
 */
class DexService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    /** Last seen fold state; the watcher only acts on transitions. */
    private var folded = false

    private val foldWatcher = object : Runnable {
        override fun run() {
            handler.postDelayed(this, FOLD_POLL_MS)
            // 只看外屏：它只在合盖时点亮。内屏的逻辑 state 在折叠后仍可能报 ON，
            // 不能拿它当判据。
            val dm = getSystemService(DisplayManager::class.java)
            val coverOn = dm?.displays?.any { d ->
                d.displayId != Display.DEFAULT_DISPLAY &&
                    !d.name.equals("scrcpy", ignoreCase = true) &&
                    d.state == Display.STATE_ON &&
                    d.width.toLong() * d.height < COVER_MAX_AREA
            } == true
            if (coverOn == folded) return
            folded = coverOn

            // 会话保持不动，把触摸板搬到亮着的那块屏上。
            // 合盖 → 外屏当触摸板（眼镜继续显示桌面）；展开 → 回内屏。
            if (coverOn) {
                // Folded: the main screen sleeps, which stops the viewer and takes the
                // glasses presentation down with it (the whole desktop goes black, apps
                // look "gone"). Bring MagicDex up on the cover display instead — a plain
                // `am start` is rerouted there by the system, MainActivity forwards
                // straight to the viewer (singleTask), and the presentation comes back.
                Log.i(TAG, "folded: moving the pad to the cover display")
                serviceScope.launch {
                    withContext(Dispatchers.IO) {
                        try {
                            ScrcpySession.current?.shell(
                                "am start -n ${packageName}/.MainActivity",
                                8000L
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "could not bring the pad to the cover display", e)
                        }
                    }
                }
                return
            }
            Log.i(TAG, "unfolded, moving the touchpad back to the main display")
            serviceScope.launch {
                withContext(Dispatchers.IO) {
                    ScrcpySession.current?.shell(
                        "am start --display ${Display.DEFAULT_DISPLAY} " +
                            "--activity-clear-top -n ${packageName}/.ViewerActivity",
                        8000L
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ScrcpySession.current?.stop()
                shutDown()
                return START_NOT_STICKY
            }
            ACTION_LAUNCH -> {
                val pkg = intent.getStringExtra(EXTRA_PACKAGE)
                if (!pkg.isNullOrEmpty()) {
                    ScrcpySession.current?.launchApp(pkg)
                }
                return START_NOT_STICKY
            }
            else -> {
                createNotificationChannel()
                startForeground(NOTIFICATION_ID, buildNotification())

                folded = isCoverOn()
                handler.postDelayed(foldWatcher, FOLD_POLL_MS)

                // The session is created in [Companion.start] (synchronously, in the
                // caller) so the viewer can never race an async service start.
                val session = ScrcpySession.current
                if (session == null) {
                    shutDown()
                } else {
                    serviceScope.launch {
                        session.state.collectLatest { state ->
                            when (state) {
                                is ScrcpySession.State.Stopped -> shutDown()
                                is ScrcpySession.State.Running -> {
                                    getSystemService(NotificationManager::class.java)
                                        .notify(NOTIFICATION_ID, buildNotification(state.displayId))
                                }
                                else -> {}
                            }
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    /** True while the phone is closed: the cover display is the only lit one. */
    private fun isCoverOn(): Boolean {
        val dm = getSystemService(DisplayManager::class.java) ?: return false
        return dm.displays.any { d ->
            d.displayId == COVER_DISPLAY_ID && d.state == Display.STATE_ON
        }
    }

    private fun shutDown() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(foldWatcher)
        // The service dying must never leave a session (and the overlay display) behind.
        ScrcpySession.current?.stop()
        serviceScope.cancel()
    }

    private fun buildNotification(displayId: Int = -1): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DexService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, ViewerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(
                if (displayId >= 0) "MagicDex 运行中（显示 $displayId）"
                else "MagicDex 运行中"
            )
            .setContentText("点按打开预览")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "DeX 会话",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "DeX 会话运行时显示"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent): IBinder? = null

    companion object {
        private const val TAG = "DexService"

        /** 合盖检测的轮询间隔。 */
        private const val FOLD_POLL_MS = 300L

        /** Flip 的外屏 display id。 */
        private const val COVER_DISPLAY_ID = 1

        /** 外屏面积远小于内屏，用它把「内置外屏」和真正的 Type-C 外接屏区分开。 */
        private const val COVER_MAX_AREA = 1_000_000L

        private const val CHANNEL_ID = "dex_session"
        private const val NOTIFICATION_ID = 4001

        const val ACTION_STOP = "com.magicdex.STOP_DEX"
        const val ACTION_LAUNCH = "com.magicdex.LAUNCH_APP"
        const val EXTRA_PACKAGE = "pkg"

        fun start(context: Context) {
            if (ScrcpySession.current == null) {
                val windowed = Prefs.getWindowed(context)
                val session = ScrcpySession(
                    context.applicationContext,
                    Prefs.getDisplaySpec(context),
                    windowed,
                )
                ScrcpySession.current = session
                session.start()
            }
            ContextCompat.startForegroundService(
                context,
                Intent(context, DexService::class.java)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, DexService::class.java).setAction(ACTION_STOP))
        }
    }
}
