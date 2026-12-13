package com.magicdex.scrcpy

import android.content.Context
import android.util.Log
import com.magicdex.Adb
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * One DeX session: starts scrcpy-server on the device (over the device's own wireless
 * debugging), which creates a virtual display, and owns the video/control sockets
 * until stopped.
 *
 * A virtual display shows no preview window on the main screen (unlike an overlay
 * display) and touches no global display settings. On Android 16 QPR2+ / One UI 8.5+
 * such displays default to fullscreen windowing (scrcpy issue #6143), so once the
 * display id is known the session forces it to freeform with
 * `wm set-display-windowing-mode` — giving movable, resizable windows.
 */
class ScrcpySession(
    private val context: Context,
    private val displaySpec: String,
    private val maxFps: Int = 60,
    /**
     * DeX 风窗口模式：App 以可拖动/缩放的窗口打开。
     * 需要虚拟屏带系统装饰（标题栏来自 SystemUI），否则窗口没法拖也没法关。
     */
    private val windowed: Boolean = false,
) {
    sealed class State {
        data class Starting(val message: String) : State()
        data class Running(val videoWidth: Int, val videoHeight: Int, val displayId: Int) : State()
        data class Stopped(val error: String?) : State()
    }

    companion object {
        private const val TAG = "ScrcpySession"

        private const val SERVER_ASSET = "scrcpy-server"
        private const val SERVER_REMOTE_PATH = "/data/local/tmp/magicdex-scrcpy-server.jar"
        private const val SERVER_VERSION = "5.0.1"

        private const val CONNECT_RETRIES = 40
        private const val CONNECT_RETRY_DELAY_MS = 250L

        /** The one live session, owned by DexService. */
        @Volatile
        var current: ScrcpySession? = null
    }

    private val _state = MutableStateFlow<State>(State.Starting("Connecting…"))
    val state: StateFlow<State> = _state

    // Survives cancellation of callers: stop() must always run to completion so
    // nothing (server process, streams) leaks past the session.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val stopped = AtomicBoolean(false)

    private var manager: AbsAdbConnectionManager? = null
    private var shellStream: AdbStream? = null
    private var videoStream: AdbStream? = null
    private var controlStream: AdbStream? = null

    var videoDecoder: VideoDecoder? = null
        private set
    var controller: Controller? = null
        private set

    @Volatile
    var videoWidth = 0
        private set

    @Volatile
    var videoHeight = 0
        private set

    /** The Android display id of the virtual display, for `scrcpy --display-id=N`. */
    @Volatile
    var displayId = -1
        private set

    /** True while apps on the virtual display run as freeform windows. */
    val isWindowed: Boolean get() = windowed

    /**
     * Runs a shell command with this session's ADB connection. Used by the desktop
     * shell to read the task list and to move/resize windows.
     */
    suspend fun shell(command: String, timeoutMs: Long = 15_000L): String {
        val m = manager ?: throw IllegalStateException("ADB 未连接")
        return Adb.runShell(m, command, timeoutMs)
    }

    /** Tail of the server's stdout/stderr, kept for error reporting. */
    private val serverLog = StringBuilder()

    private val displayIdPattern = Regex("New display: .*\\(id=(\\d+)\\)")

    fun start() {
        scope.launch {
            try {
                runSession()
            } catch (e: Exception) {
                Log.e(TAG, "Session failed", e)
                stop(errorForUser(e))
            }
        }
    }

    private suspend fun runSession() {
        val manager = Adb.createManager(context)
        this.manager = manager

        if (!manager.autoConnect(context, 10_000)) {
            throw IOException("无法连接 ADB。无线调试是否已打开并完成配对？")
        }

        setStarting("正在准备显示…")
        // Read into memory (~700 KB): AssetFileDescriptor can't report the size of a
        // compressed asset, and pushFile needs the exact byte count for `head -c`.
        val serverBytes = context.assets.open(SERVER_ASSET).use { it.readBytes() }
        Adb.pushFile(manager, serverBytes.inputStream(), serverBytes.size.toLong(), SERVER_REMOTE_PATH)

        // "启用自由窗口" (a standard developer option). Without it, apps on
        // the DeX display open full screen with no window controls. Takes effect for
        // newly started apps; some builds want a reboot.
        try {
            Adb.runShell(manager, "settings put global enable_freeform_support 1")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable freeform windows", e)
        }

        val scid = Random.nextInt(1, Int.MAX_VALUE)
        val scidHex = String.format("%08x", scid)
        // Higher resolutions need a higher bitrate to keep desktop text crisp.
        val specWidth = displaySpec.substringBefore('x').toIntOrNull() ?: 1920
        val bitRate = when {
            specWidth >= 3000 -> 24_000_000
            specWidth >= 1800 -> 16_000_000
            else -> 8_000_000
        }
        val command = "CLASSPATH=$SERVER_REMOTE_PATH app_process / com.genymobile.scrcpy.Server " +
            "$SERVER_VERSION scid=$scidHex log_level=info " +
            "video=true audio=false control=true video_codec=h264 video_bit_rate=$bitRate " +
            "max_fps=$maxFps " +
            "tunnel_forward=true send_device_meta=false send_dummy_byte=false " +
            "vd_system_decorations=false new_display=$displaySpec"

        val shell = manager.openStream("shell:$command")
        shellStream = shell
        checkNotStopped(shell)
        startServerLogReader(shell)

        setStarting("正在等待显示…")
        val socketName = "localabstract:scrcpy_$scidHex"
        val video = connectWithRetry(manager, socketName)
        videoStream = video
        checkNotStopped(video)
        val control = connectWithRetry(manager, socketName, retries = 8)
        controlStream = control
        checkNotStopped(control)

        val decoder = VideoDecoder(
            input = video.openInputStream(),
            onVideoSize = { w, h ->
                videoWidth = w
                videoHeight = h
                _state.value = State.Running(w, h, displayId)
            },
            onError = { message -> stop(message) },
            onNeedKeyframe = { controller?.resetVideo() },
        )
        videoDecoder = decoder
        decoder.start()

        val ctrl = Controller(control.openOutputStream(), control.openInputStream())
        controller = ctrl
        ctrl.start()
        Log.i(TAG, "Control stream up")

        setStarting("正在等待显示…")
    }

    /** Starts [packageName] on the DeX virtual display in fullscreen mode. */
    fun launchApp(packageName: String) {
        scope.launch {
            try {
                val m = manager ?: return@launch
                val id = displayId
                if (id < 0) return@launch
                val resolved = Adb.runShell(
                    m,
                    "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                        "-c android.intent.category.LAUNCHER $packageName"
                )
                val component = resolved.lineSequence().map { it.trim() }
                    .lastOrNull { it.contains('/') }
                if (component != null) {
                    Adb.runShell(
                        m,
                        "am start --display $id --windowingMode ${if (windowed) 5 else 1} -n $component"
                    )
                    Log.i(TAG, "Launched $component on display $id")
                } else {
                    Log.w(TAG, "No launcher activity for $packageName")
                }
            } catch (e: Exception) {
                Log.w(TAG, "launchApp failed", e)
            }
        }
    }

    /** Starts an explicit activity component on the DeX virtual display. */
    fun launchActivity(component: String, fullscreen: Boolean = false) {
        scope.launch {
            try {
                val m = manager ?: return@launch
                val id = displayId
                if (id < 0) return@launch
                val mode = if (fullscreen || !windowed) 1 else 5
                Adb.runShell(m, "am start --display $id --windowingMode $mode -n $component")
                Log.i(TAG, "Launched $component on display $id")
            } catch (e: Exception) {
                Log.w(TAG, "launchActivity failed", e)
            }
        }
    }

    /**
     * Injects keys using the system `input` command — the same synthetic path a
     * hardware keyboard takes, which remote-desktop apps forward correctly.
     * NOTE: `input keycombination` requires KEYCODE *names* (numeric codes are
     * silently rejected), and One UI 9 additionally throws "keycombination
     * requires at least 2 keycodes" for single-key calls — so single keys go
     * through `input keyevent` instead.
     */
    fun sendKeyCombination(vararg keyCodes: Int) {
        if (keyCodes.isEmpty()) return
        scope.launch {
            try {
                val m = manager ?: return@launch
                val id = displayId
                if (id < 0) return@launch
                val names = keyCodes.joinToString(" ") { android.view.KeyEvent.keyCodeToString(it) }
                val cmd = if (keyCodes.size >= 2) "keycombination" else "keyevent"
                // Serialise the shell calls so fast typing keeps its order.
                keyMutex.lock()
                try {
                    Adb.runShell(m, "input -d $id $cmd $names")
                } finally {
                    keyMutex.unlock()
                }
                Log.i(TAG, "$cmd $names on display $id")
            } catch (e: Exception) {
                Log.w(TAG, "sendKeyCombination failed", e)
            }
        }
    }

    private val keyMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * If stop() ran while a stream was being opened, its cleanup may have missed the
     * stream that was just assigned — close it here and bail out of startup.
     */
    private fun checkNotStopped(stream: AdbStream) {
        if (stopped.get()) {
            try {
                stream.close()
            } catch (e: Exception) {
                // Best effort.
            }
            throw CancellationException("启动过程中会话被停止")
        }
    }

    private fun setStarting(message: String) {
        if (_state.value !is State.Stopped) {
            _state.value = State.Starting(message)
        }
    }

    private suspend fun connectWithRetry(
        manager: AbsAdbConnectionManager,
        socketName: String,
        retries: Int = CONNECT_RETRIES,
    ): AdbStream {
        var lastError: Exception? = null
        repeat(retries) {
            try {
                val stream = withTimeoutOrNull(3000L) {
                    runInterruptible { manager.openStream(socketName) }
                }
                if (stream != null) return stream
            } catch (e: Exception) {
                lastError = e
            }
            delay(CONNECT_RETRY_DELAY_MS)
        }
        throw IOException(
            "显示未能启动。服务端返回：\n${serverLogTail()}",
            lastError
        )
    }

    private fun startServerLogReader(shell: AdbStream) {
        Thread({
            try {
                val input = shell.openInputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val text = String(buffer, 0, read)
                    synchronized(serverLog) {
                        serverLog.append(text)
                        if (serverLog.length > 8192) serverLog.delete(0, serverLog.length - 8192)
                    }
                    parseDisplayId(text)
                    Log.i(TAG, "[server] ${text.trim()}")
                }
            } catch (e: IOException) {
                // Stream closed on stop; done.
            }
        }, "magicdex-server-log").start()
    }

    private fun parseDisplayId(logChunk: String) {
        if (displayId != -1) return
        val id = displayIdPattern.find(logChunk)?.groupValues?.get(1)?.toIntOrNull() ?: return
        displayId = id
        Log.i(TAG, "Virtual display id: $id")

        // App-created virtual displays default to fullscreen windowing on this
        // Android generation (scrcpy issue #6143). Remote-desktop style use wants
        // apps fullscreen, and freeform windows would get no title bar (no drag/
        // resize affordance) on a virtual display, so pin the display to fullscreen.
        scope.launch {
            try {
                val manager = this@ScrcpySession.manager ?: return@launch
                // 窗口模式用 freeform，App 各自成窗；否则整屏全屏。
                Adb.runShell(
                    manager,
                    "wm set-display-windowing-mode -d $id ${if (windowed) 5 else 1}"
                )
                // 忽略 App 自己声明的方向：竖屏 App 在横向虚拟屏上会被系统塞进一个
                // 居中的 608dp 竖条窗口（size compat），大屏上看起来就是"手机版"。
                // 忽略后按整屏 1920×1080dp 布局，平板/横屏资源才会生效。
                Adb.runShell(manager, "wm set-ignore-orientation-request -d $id true")
                // 声明不可调整大小的 App 也允许铺满这块屏。
                Adb.runShell(manager, "settings put global force_resizable_activities 1")
                val check = Adb.runShell(manager, "wm get-display-windowing-mode -d $id")
                Log.i(TAG, "Windowing mode after force: $check")
            } catch (e: Exception) {
                Log.w(TAG, "Could not force fullscreen on display $id", e)
            }
        }

        // If video is already running, re-emit so observers pick up the id.
        val current = _state.value
        if (current is State.Running) {
            _state.value = current.copy(displayId = id)
        }
    }

    private fun serverLogTail(): String = synchronized(serverLog) {
        serverLog.toString().trim().takeLast(500).ifEmpty { "(no output)" }
    }

    private fun errorForUser(e: Exception): String {
        return e.message ?: e.javaClass.simpleName
    }

    /** Idempotent; safe from any thread. Tears everything down, then reports [error]. */
    fun stop(error: String? = null) {
        if (!stopped.compareAndSet(false, true)) return

        scope.launch {
            videoDecoder?.stop()
            controller?.stop()

            listOf(videoStream, controlStream, shellStream).forEach { stream ->
                try {
                    stream?.close()
                } catch (e: Exception) {
                    // Best effort.
                }
            }

            try {
                manager?.close()
            } catch (e: Exception) {
                // Best effort.
            }

            _state.value = State.Stopped(error)
            if (current === this@ScrcpySession) current = null
            scope.cancel()
        }
    }
}
