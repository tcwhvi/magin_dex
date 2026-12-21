package com.magicdex.scrcpy

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.magicdex.Adb
import com.magicdex.SurfaceBridge
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One DeX session: starts the MagicDex shell helper (tf.Helper, running as
 * app_process under the shell uid) which owns a public virtual display and renders
 * it straight into the Surface the viewer hands over via SurfaceBridge — no video
 * encoder, decoder or stream in the path. Input events go to the helper's stdin.
 */
class ScrcpySession(
    private val context: Context,
    private val displaySpec: String,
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

        private const val HELPER_ASSET = "magicdex-helper.jar"
        private const val HELPER_REMOTE_PATH = "/data/local/tmp/magicdex-helper.jar"

        private const val MOUSE_ASSET = "magicdex-mouse.jar"
        private const val MOUSE_REMOTE_PATH = "/data/local/tmp/magicdex-mouse.jar"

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

    /** Raw 鼠标报告统一在主线程应用：桌面壳状态与浮层重绘都要求主线程。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    private var manager: AbsAdbConnectionManager? = null
    private var shellStream: AdbStream? = null
    private var mouseStream: AdbStream? = null

    /** True while the raw evdev mouse reader is alive and driving the pointer. */
    @Volatile
    var rawMouseActive = false
        private set

    /** 实体键盘有按键按下（MouseReader 只读旁听 evdev 上报），在主线程回调。 */
    @Volatile
    var keyActivityListener: (() -> Unit)? = null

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

    private val displayIdPattern = Regex("MAGICDEX_DISPLAY (-?\\d+)")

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
        // Read into memory (~10 KB): AssetFileDescriptor can't report the size of a
        // compressed asset, and pushFile needs the exact byte count for `head -c`.
        val helperBytes = context.assets.open(HELPER_ASSET).use { it.readBytes() }
        Adb.pushFile(manager, helperBytes.inputStream(), helperBytes.size.toLong(), HELPER_REMOTE_PATH)
        val mouseBytes = context.assets.open(MOUSE_ASSET).use { it.readBytes() }
        Adb.pushFile(manager, mouseBytes.inputStream(), mouseBytes.size.toLong(), MOUSE_REMOTE_PATH)

        // "启用自由窗口" (a standard developer option). Without it, apps on
        // the DeX display open full screen with no window controls. Takes effect for
        // newly started apps; some builds want a reboot.
        try {
            Adb.runShell(manager, "settings put global enable_freeform_support 1")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable freeform windows", e)
        }

        // "1920x1080/160" -> 1920, 1080, 160
        val dims = displaySpec.substringBefore('/').split('x')
        val w = dims.getOrNull(0)?.toIntOrNull() ?: 1920
        val h = dims.getOrNull(1)?.toIntOrNull() ?: 1080
        val dpi = displaySpec.substringAfter('/', "160").toIntOrNull() ?: 160
        videoWidth = w
        videoHeight = h

        val command = "CLASSPATH=$HELPER_REMOTE_PATH app_process /system/bin tf.Helper $w $h $dpi ${android.os.Process.myPid()}"
        val shell = manager.openStream("shell:$command")
        shellStream = shell
        checkNotStopped(shell)
        startServerLogReader(shell)

        // stdin of the helper carries the control messages; there is no reply stream.
        val ctrl = Controller(shell.openOutputStream())
        controller = ctrl
        ctrl.start()
        if (SurfaceBridge.surface != null) ctrl.notifySurfaceChanged()
        Log.i(TAG, "Control stream up")
        startMouseReader(manager)

        // The helper prints its display id within a second or two; without it the
        // session would hang in "waiting for display" forever.
        scope.launch {
            delay(15_000L)
            if (displayId < 0 && !stopped.get()) {
                stop("helper 没有创建虚拟屏：\n${serverLogTail()}")
            }
        }

        setStarting("正在等待显示…")
    }

    /**
     * Hands the output surface to the helper: the virtual display renders straight
     * into it. Called from the viewer whenever a (new) SurfaceView surface appears.
     */
    fun setOutputSurface(surface: Surface) {
        SurfaceBridge.surface = surface
        controller?.notifySurfaceChanged()
    }

    /** A viewer surface went away; clear it if it is still the current one. */
    fun clearOutputSurface(surface: Surface?) {
        if (surface != null && SurfaceBridge.surface !== surface) return
        SurfaceBridge.surface = null
        controller?.notifySurfaceChanged()
    }

    /**
     * Starts the shell-side raw evdev mouse reader. The helper grabs the external
     * mouse node exclusively (EVIOCGRAB) and streams "R dx dy wheel hwheel buttons"
     * lines; we turn them into unbounded relative cursor movement injected into the
     * virtual display. Grabbing at the evdev level means Android never sees the mouse,
     * so the focused display stays on the virtual display and the physical keyboard
     * keeps its native path (no pointer capture / focus conflict).
     */
    private fun startMouseReader(m: AbsAdbConnectionManager) {
        try {
            val stream = m.openStream(
                "shell:CLASSPATH=$MOUSE_REMOTE_PATH app_process / com.magicdex.MouseReader"
            )
            mouseStream = stream
            rawMouseActive = true
            Log.i(TAG, "Mouse reader stream up")
            Thread({
                try {
                    stream.openInputStream().bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("R ")) {
                                val p = line.split(' ')
                                if (p.size >= 6) {
                                    val dx = p[1].toIntOrNull() ?: 0
                                    val dy = p[2].toIntOrNull() ?: 0
                                    val wheel = p[3].toIntOrNull() ?: 0
                                    val hwheel = p[4].toIntOrNull() ?: 0
                                    val buttons = p[5].toIntOrNull() ?: 0
                                    mainHandler.post {
                                        controller?.rawMouseReport(
                                            dx, dy, wheel, hwheel, buttons, videoWidth, videoHeight
                                        )
                                    }
                                }
                            } else if (line.startsWith("K")) {
                                mainHandler.post { keyActivityListener?.invoke() }
                            } else if (line.startsWith("D ")) {
                                Log.i(TAG, "[mouse] $line")
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Mouse reader ended", e)
                } finally {
                    rawMouseActive = false
                    mainHandler.post { controller?.cancelRawMouse(videoWidth, videoHeight) }
                    try { stream.close() } catch (_: Exception) {}
                }
            }, "magicdex-mouse-reader").start()
        } catch (e: Exception) {
            Log.w(TAG, "Mouse reader failed to start", e)
        }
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
     * Sends a key combination (Ctrl+C, ...) through the controller's FIFO control
     * queue: modifiers are held DOWN around the other keys and released afterwards.
     * No per-key shell round-trip, so order relative to mouse events is preserved.
     */
    fun sendKeyCombination(vararg keyCodes: Int) {
        if (keyCodes.isEmpty()) return
        controller?.sendKeyCombo(keyCodes)
    }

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
            if (!stopped.get()) {
                stop("helper 已退出：\n${serverLogTail()}")
            }
        }, "magicdex-server-log").start()
    }

    private fun parseDisplayId(logChunk: String) {
        if (displayId != -1) return
        val id = displayIdPattern.find(logChunk)?.groupValues?.get(1)?.toIntOrNull() ?: return
        if (id <= 0) {
            stop("显示未能启动。helper 返回：\n${serverLogTail()}")
            return
        }
        displayId = id
        Log.i(TAG, "Virtual display id: $id")
        if (_state.value !is State.Stopped) {
            _state.value = State.Running(videoWidth, videoHeight, id)
        }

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
            rawMouseActive = false
            controller?.stop()
            SurfaceBridge.surface = null

            try {
                mouseStream?.close()
            } catch (e: Exception) {
                // Best effort.
            }

            try {
                shellStream?.close()
            } catch (e: Exception) {
                // Best effort.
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
