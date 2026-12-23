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
 * Foreground service that owns the DeX session.
 *
 * Uses an event-driven [DisplayManager.DisplayListener] instead of 300ms background
 * polling to detect Flip cover-screen fold/unfold transitions instantaneously.
 */
class DexService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var displayManager: DisplayManager? = null
    private var displayListenerRegistered = false

    /** Last seen fold state; acts only on real fold/unfold transitions. */
    private var folded = false

    private val foldDisplayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = evaluateFoldTransition()
        override fun onDisplayChanged(displayId: Int) = evaluateFoldTransition()
        override fun onDisplayRemoved(displayId: Int) = evaluateFoldTransition()
    }

    private fun evaluateFoldTransition() {
        val coverOn = isCoverOn()
        if (coverOn == folded) return
        folded = coverOn

        if (coverOn) {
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
                try {
                    ScrcpySession.current?.shell(
                        "am start --display ${Display.DEFAULT_DISPLAY} " +
                            "--activity-clear-top -n ${packageName}/.ViewerActivity",
                        8000L
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "could not move touchpad back to main display", e)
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
                registerFoldListener()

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

    private fun registerFoldListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(DisplayManager::class.java) ?: return
        displayManager = dm
        dm.registerDisplayListener(foldDisplayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterFoldListener() {
        if (!displayListenerRegistered) return
        try {
            displayManager?.unregisterDisplayListener(foldDisplayListener)
        } catch (_: Exception) {
        }
        displayListenerRegistered = false
    }

    /** True while the phone is closed: the cover display is lit. */
    private fun isCoverOn(): Boolean {
        val dm = getSystemService(DisplayManager::class.java) ?: return false
        return dm.displays.any { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
                !d.name.equals("scrcpy", ignoreCase = true) &&
                !d.name.equals("magicdex", ignoreCase = true) &&
                d.state == Display.STATE_ON &&
                (d.displayId == COVER_DISPLAY_ID || d.width.toLong() * d.height < COVER_MAX_AREA)
        }
    }

    private fun shutDown() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterFoldListener()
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
        private const val COVER_DISPLAY_ID = 1
        private const val COVER_MAX_AREA = 1_000_000L

        private const val CHANNEL_ID = "dex_session"
        private const val NOTIFICATION_ID = 4001

        const val ACTION_STOP = "com.magicdex.STOP_DEX"
        const val ACTION_LAUNCH = "com.magicdex.LAUNCH_APP"
        const val EXTRA_PACKAGE = "pkg"

        fun start(context: Context, startedFolded: Boolean = false) {
            if (ScrcpySession.current == null) {
                val windowed = Prefs.getWindowed(context)
                val session = ScrcpySession(
                    context.applicationContext,
                    Prefs.getDisplaySpec(context),
                    windowed,
                    startedFolded = startedFolded,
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
