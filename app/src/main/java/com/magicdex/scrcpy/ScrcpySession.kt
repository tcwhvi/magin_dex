package com.magicdex.scrcpy

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.magicdex.Adb
import com.magicdex.SurfaceBridge
import com.magicdex.desktop.DexSnapshot
import com.magicdex.desktop.DexTask
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One DeX session: starts the MagicDex shell helper (tf.Helper, running as
 * app_process under the shell uid) which owns a public virtual display and renders
 * it straight into the Surface the viewer hands over via SurfaceBridge.
 */
class ScrcpySession(
    private val context: Context,
    private val displaySpec: String,
    private val windowed: Boolean = false,
    /** True when started while a Flip device is folded: temporarily overrides DeviceState. */
    private val startedFolded: Boolean = false,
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

        private const val STAMP_REMOTE_PATH = "/data/local/tmp/magicdex-assets.stamp"

        /** The one live session, owned by DexService. */
        @Volatile
        var current: ScrcpySession? = null
    }

    private val _state = MutableStateFlow<State>(State.Starting("Connecting…"))
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopped = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var manager: AbsAdbConnectionManager? = null
    private var shellStream: AdbStream? = null
    private var mouseStream: AdbStream? = null

    @Volatile
    private var deviceStateOverridden = false

    @Volatile
    var rawMouseActive = false
        private set

    @Volatile
    var keyActivityListener: (() -> Unit)? = null

    // -- Zero-fork Binder window management capabilities reported by tf.Helper ------
    @Volatile
    var binderTasksSupported = true
        private set

    @Volatile
    var binderResizeSupported = true
        private set

    /** Fallback callback invoked if tf.Helper reports Binder resize unsupported on this ROM. */
    @Volatile
    var onBinderFallbackResize: ((Int, Rect) -> Unit)? = null

    private val querySeqGen = AtomicInteger(1)
    private val queryLock = Any()
    private var pendingTasksSeq = -1
    private var pendingTasksDeferred: CompletableDeferred<String?>? = null

    var controller: Controller? = null
        private set

    @Volatile
    var videoWidth = 0
        private set

    @Volatile
    var videoHeight = 0
        private set

    @Volatile
    var displayId = -1
        private set

    val isWindowed: Boolean get() = windowed

    suspend fun shell(command: String, timeoutMs: Long = 15_000L): String {
        val m = manager ?: throw IllegalStateException("ADB 未连接")
        return Adb.runShell(m, command, timeoutMs)
    }

    /**
     * Queries the virtual display's task list over tf.Helper's in-process Binder
     * connection (`IActivityTaskManager.getTasks`) with zero process forks.
     * Returns null if unsupported or timed out so DexShell seamlessly falls back.
     */
    suspend fun queryTasksViaBinder(
        targetDisplayId: Int,
        width: Int,
        height: Int,
        timeoutMs: Long = 900L,
    ): DexSnapshot? {
        if (!binderTasksSupported) return null
        val ctrl = controller ?: return null
        val seq = querySeqGen.getAndIncrement()
        val deferred = CompletableDeferred<String?>()
        synchronized(queryLock) {
            pendingTasksSeq = seq
            pendingTasksDeferred = deferred
        }
        ctrl.sendQueryTasks(seq, targetDisplayId)
        val payload = withTimeoutOrNull(timeoutMs) { deferred.await() }
        synchronized(queryLock) {
            if (pendingTasksSeq == seq) {
                pendingTasksSeq = -1
                pendingTasksDeferred = null
            }
        }
        if (payload == null) return null
        return parseBinderTasksPayload(payload, width, height)
    }

    private fun parseBinderTasksPayload(payload: String, videoW: Int, videoH: Int): DexSnapshot {
        val w = if (videoW > 0) videoW else 1920
        val h = if (videoH > 0) videoH else 1080
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return DexSnapshot(emptyList(), w, h)

        val tasks = ArrayList<DexTask>(8)
        for (entry in trimmed.split(';')) {
            if (entry.isEmpty()) continue
            val parts = entry.split('|')
            if (parts.size < 8) continue
            val taskId = parts[0].toIntOrNull() ?: continue
            val pkg = parts[1]
            val act = parts[2]
            if (pkg.isEmpty()) continue
            val coords = parts[3].split(',')
            val rect = if (coords.size == 4) {
                val l = coords[0].toIntOrNull() ?: 0
                val t = coords[1].toIntOrNull() ?: 0
                val r = coords[2].toIntOrNull() ?: 0
                val b = coords[3].toIntOrNull() ?: 0
                if (r > l && b > t) Rect(l, t, r, b) else Rect(0, 0, w, h)
            } else {
                Rect(0, 0, w, h)
            }
            val vis = parts[4] == "1"
            val min = parts[5] == "1"
            val ff = parts[6] == "1"
            val home = parts[7] == "1"
            tasks.add(DexTask(taskId, pkg, act, rect, vis, min, ff, home))
        }
        return DexSnapshot(tasks, w, h)
    }

    private val serverLog = StringBuilder()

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

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
            sb.append(Character.forDigit(b.toInt() and 0xF, 16))
        }
        return sb.toString()
    }

    private suspend fun ensureHelperAssetsPushed(manager: AbsAdbConnectionManager) {
        val helperBytes = context.assets.open(HELPER_ASSET).use { it.readBytes() }
        val mouseBytes = context.assets.open(MOUSE_ASSET).use { it.readBytes() }
        val helperSha = sha256Hex(helperBytes)
        val mouseSha = sha256Hex(mouseBytes)

        // Verify actual remote file digests directly instead of trusting a stamp file
        // (downgrading to an older APK overwrites /data/local/tmp/magicdex-helper.jar
        // without touching any stamp file, which would otherwise cause stale-helper mismatch).
        val remoteDigests = try {
            Adb.runShell(
                manager,
                "sha256sum $HELPER_REMOTE_PATH $MOUSE_REMOTE_PATH 2>/dev/null || echo MISS",
                4000L
            ).trim()
        } catch (_: Exception) {
            "MISS"
        }

        val lines = remoteDigests.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val helperUpToDate = lines.any {
            it.startsWith(helperSha, ignoreCase = true) && it.endsWith(HELPER_REMOTE_PATH)
        }
        val mouseUpToDate = lines.any {
            it.startsWith(mouseSha, ignoreCase = true) && it.endsWith(MOUSE_REMOTE_PATH)
        }

        if (helperUpToDate && mouseUpToDate) {
            Log.i(TAG, "Shell helper jars verified up-to-date via SHA-256, skipping push")
            return
        }

        if (!helperUpToDate) {
            Adb.pushFile(manager, helperBytes.inputStream(), helperBytes.size.toLong(), HELPER_REMOTE_PATH)
        }
        if (!mouseUpToDate) {
            Adb.pushFile(manager, mouseBytes.inputStream(), mouseBytes.size.toLong(), MOUSE_REMOTE_PATH)
        }
    }

    private suspend fun runSession() {
        val manager = Adb.createManager(context)
        this.manager = manager

        if (!manager.autoConnect(context, 10_000)) {
            throw IOException("无法连接 ADB。无线调试是否已打开并完成配对？")
        }

        setStarting("正在准备显示…")
        ensureHelperAssetsPushed(manager)

        // When starting while folded on a Flip device, temporarily override DeviceState
        // to OPENED (state 3) so One UI does not redirect virtual-display creation and
        // LauncherActivity back onto the cover screen. Reset automatically once up.
        if (startedFolded) {
            try {
                deviceStateOverridden = true
                Adb.runShell(manager, "cmd device_state state 3", 3000L)
                delay(180L)
                Log.i(TAG, "Temporarily overrode device_state=3 for folded blind-start")
            } catch (e: Exception) {
                deviceStateOverridden = false
                Log.w(TAG, "device_state override unavailable", e)
            }
        }

        try {
            Adb.runShell(manager, "settings put global enable_freeform_support 1")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable freeform windows", e)
        }

        val dims = displaySpec.substringBefore('/').split('x')
        val w = dims.getOrNull(0)?.toIntOrNull() ?: 1920
        val h = dims.getOrNull(1)?.toIntOrNull() ?: 1080
        val dpi = displaySpec.substringAfter('/', "160").toIntOrNull() ?: 160
        videoWidth = w
        videoHeight = h

        val myPid = android.os.Process.myPid()
        val command = "CLASSPATH=$HELPER_REMOTE_PATH app_process /system/bin tf.Helper $w $h $dpi $myPid"
        val shell = manager.openStream("shell:$command")
        shellStream = shell
        checkNotStopped(shell)
        startServerLogReader(shell)

        val ctrl = Controller(shell.openOutputStream())
        controller = ctrl
        ctrl.start()
        if (SurfaceBridge.surface != null) ctrl.notifySurfaceChanged()
        Log.i(TAG, "Control stream up")
        startMouseReader(manager)

        scope.launch {
            delay(15_000L)
            if (displayId < 0 && !stopped.get()) {
                stop("helper 没有创建虚拟屏：\n${serverLogTail()}")
            }
        }

        setStarting("正在等待显示…")
    }

    fun setOutputSurface(surface: Surface) {
        SurfaceBridge.surface = surface
        controller?.notifySurfaceChanged()
    }

    fun clearOutputSurface(surface: Surface?) {
        if (surface != null && SurfaceBridge.surface !== surface) return
        SurfaceBridge.surface = null
        controller?.notifySurfaceChanged()
    }

    /**
     * Zero-allocation parser for MouseReader's `R <dx> <dy> <wheel> <hwheel> <buttons>` lines.
     * Avoids `String.split(' ')` object churn at 1000Hz polling rates.
     */
    private fun parseRawMouseLine(line: String, out: IntArray): Boolean {
        var idx = 2 // skip "R "
        val len = line.length
        var field = 0
        while (idx < len && field < 5) {
            while (idx < len && line[idx] == ' ') idx++
            if (idx >= len) break
            var neg = false
            if (line[idx] == '-') {
                neg = true
                idx++
            }
            var value = 0
            var digits = 0
            while (idx < len) {
                val c = line[idx]
                if (c in '0'..'9') {
                    value = value * 10 + (c - '0')
                    digits++
                    idx++
                } else {
                    break
                }
            }
            if (digits == 0) return false
            out[field++] = if (neg) -value else value
        }
        return field == 5
    }

    private fun startMouseReader(m: AbsAdbConnectionManager) {
        try {
            val stream = m.openStream(
                "shell:CLASSPATH=$MOUSE_REMOTE_PATH app_process / com.magicdex.MouseReader"
            )
            mouseStream = stream
            rawMouseActive = true
            Log.i(TAG, "Mouse reader stream up")
            Thread({
                val parsed = IntArray(5)
                try {
                    stream.openInputStream().bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("R ")) {
                                if (parseRawMouseLine(line, parsed)) {
                                    val dx = parsed[0]
                                    val dy = parsed[1]
                                    val wheel = parsed[2]
                                    val hwheel = parsed[3]
                                    val buttons = parsed[4]
                                    // 与 GitHub v0.0.71 一致：每条 raw 报告都立刻回主线程注入，
                                    // 不经过 VSYNC 合并队列（合并会多等一帧，手感发粘）。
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

    fun sendKeyCombination(vararg keyCodes: Int) {
        if (keyCodes.isEmpty()) return
        controller?.sendKeyCombo(keyCodes)
    }

    private fun checkNotStopped(stream: AdbStream) {
        if (stopped.get()) {
            try {
                stream.close()
            } catch (_: Exception) {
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
                shell.openInputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        handleServerLine(line)
                    }
                }
            } catch (_: IOException) {
                // Stream closed on stop; done.
            }
            synchronized(queryLock) {
                pendingTasksDeferred?.complete(null)
                pendingTasksDeferred = null
            }
            if (!stopped.get()) {
                stop("helper 已退出：\n${serverLogTail()}")
            }
        }, "magicdex-server-log").start()
    }

    private fun handleServerLine(rawLine: String) {
        val line = rawLine.trimEnd('\r', '\n')
        if (line.startsWith("MAGICDEX_TASKS ")) {
            // Format: MAGICDEX_TASKS <seq> <displayId> [payload]
            val firstSpace = line.indexOf(' ', 15)
            if (firstSpace > 15) {
                val seq = line.substring(15, firstSpace).toIntOrNull() ?: -1
                val secondSpace = line.indexOf(' ', firstSpace + 1)
                val payload = if (secondSpace > 0 && secondSpace + 1 <= line.length) {
                    line.substring(secondSpace + 1)
                } else {
                    ""
                }
                synchronized(queryLock) {
                    if (seq == pendingTasksSeq) {
                        pendingTasksDeferred?.complete(payload)
                        pendingTasksDeferred = null
                    }
                }
            }
            return
        }
        if (line == "MAGICDEX_TASKS_UNSUPPORTED") {
            binderTasksSupported = false
            synchronized(queryLock) {
                pendingTasksDeferred?.complete(null)
                pendingTasksDeferred = null
            }
            Log.i(TAG, "Binder task query unsupported on this ROM; falling back to dumpsys")
            return
        }
        if (line.startsWith("MAGICDEX_BINDER_FALLBACK resize ")) {
            binderResizeSupported = false
            val parts = line.substring("MAGICDEX_BINDER_FALLBACK resize ".length).trim().split(' ')
            if (parts.size >= 5) {
                val tid = parts[0].toIntOrNull()
                val l = parts[1].toIntOrNull()
                val t = parts[2].toIntOrNull()
                val r = parts[3].toIntOrNull()
                val b = parts[4].toIntOrNull()
                if (tid != null && l != null && t != null && r != null && b != null) {
                    onBinderFallbackResize?.invoke(tid, Rect(l, t, r, b))
                }
            }
            return
        }

        synchronized(serverLog) {
            serverLog.append(line).append('\n')
            if (serverLog.length > 8192) serverLog.delete(0, serverLog.length - 8192)
        }
        if (line.startsWith("MAGICDEX_DISPLAY ")) {
            val id = line.substring("MAGICDEX_DISPLAY ".length).trim().toIntOrNull()
            if (id != null) onDisplayIdReady(id)
        }
        Log.i(TAG, "[server] $line")
    }

    private fun onDisplayIdReady(id: Int) {
        if (displayId != -1) return
        if (id <= 0) {
            stop("显示未能启动。helper 返回：\n${serverLogTail()}")
            return
        }
        displayId = id
        Log.i(TAG, "Virtual display id: $id")
        if (_state.value !is State.Stopped) {
            _state.value = State.Running(videoWidth, videoHeight, id)
        }

        scope.launch {
            try {
                val manager = this@ScrcpySession.manager ?: return@launch
                val mode = if (windowed) 5 else 1
                Adb.runShell(
                    manager,
                    "wm set-display-windowing-mode -d $id $mode; " +
                        "wm set-ignore-orientation-request -d $id true; " +
                        "settings put global force_resizable_activities 1"
                )
                if (startedFolded) {
                    // Place LauncherActivity onto the virtual display BEFORE releasing the
                    // simulated unfolded state, then return DeviceState to physical sensor
                    // and bring MagicDex's touchpad onto the cover screen.
                    Adb.runShell(
                        manager,
                        "am start --display $id --windowingMode $mode -n ${context.packageName}/.LauncherActivity",
                        6000L
                    )
                    delay(650L)
                    resetDeviceStateIfNeeded(manager, 3000L)
                    delay(200L)
                    Adb.runShell(manager, "am start -n ${context.packageName}/.MainActivity", 5000L)
                    Log.i(TAG, "Folded blind-start completed on display $id")
                }
            } catch (e: Exception) {
                resetDeviceStateIfNeeded(this@ScrcpySession.manager, 2000L)
                Log.w(TAG, "Could not configure display $id", e)
            }
        }

        val current = _state.value
        if (current is State.Running) {
            _state.value = current.copy(displayId = id)
        }
    }

    private suspend fun resetDeviceStateIfNeeded(mgr: AbsAdbConnectionManager?, timeoutMs: Long) {
        if (!deviceStateOverridden || mgr == null) return
        withContext(NonCancellable) {
            try {
                Adb.runShell(mgr, "cmd device_state state reset", timeoutMs)
                deviceStateOverridden = false
                Log.i(TAG, "DeviceState reset succeeded")
            } catch (e: Exception) {
                Log.w(TAG, "DeviceState reset failed; keeping override flag for retry", e)
            }
        }
    }

    private fun serverLogTail(): String = synchronized(serverLog) {
        serverLog.toString().trim().takeLast(500).ifEmpty { "(no output)" }
    }

    private fun errorForUser(e: Exception): String {
        return e.message ?: e.javaClass.simpleName
    }

    fun stop(error: String? = null) {
        if (!stopped.compareAndSet(false, true)) return

        scope.launch {
            rawMouseActive = false
            controller?.stop()
            SurfaceBridge.surface = null

            resetDeviceStateIfNeeded(manager, 2000L)

            try {
                mouseStream?.close()
            } catch (_: Exception) {
            }

            try {
                shellStream?.close()
            } catch (_: Exception) {
            }

            try {
                manager?.close()
            } catch (_: Exception) {
            }

            _state.value = State.Stopped(error)
            if (current === this@ScrcpySession) current = null
            scope.cancel()
        }
    }
}
