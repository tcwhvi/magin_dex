package com.magicdex.desktop

import android.content.Context
import android.graphics.Rect
import android.util.Log
import com.magicdex.scrcpy.ScrcpySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** One task (an app window) living on the DeX display. */
data class DexTask(
    val taskId: Int,
    val packageName: String,
    val activity: String,
    val bounds: Rect,
    val visible: Boolean,
    val minimized: Boolean,
    val freeform: Boolean,
    /** The display's home task (One UI Home): never a window, never in the taskbar. */
    val home: Boolean = false,
)

/** What is on the DeX display right now. */
data class DexSnapshot(
    val tasks: List<DexTask> = emptyList(),
    val width: Int = 1920,
    val height: Int = 1080,
)

/**
 * Window-manager bridge for the desktop shell.
 *
 * Fast path: queries task snapshots and resizes freeform tasks directly over
 * `tf.Helper`'s in-process `IActivityTaskManager` Binder calls (< 1 ms, zero process
 * forks).
 * Fallback path: seamlessly degrades to `dumpsys activity` + Latest-Wins coalesced
 * `am task resize` if a vendor ROM rejects any hidden Binder signature.
 */
class DexShell(
    private val context: Context,
    private val session: ScrcpySession,
) {
    companion object {
        private const val TAG = "DexShell"

        /** Poll interval while windows are actively changing (Binder path costs <1 ms). */
        private const val POLL_BINDER_MS = 450L
        private const val POLL_SHELL_MS = 800L
        private const val POLL_IDLE_MS = 2500L

        private const val VERBOSE = false

        private val DISPLAY_RE = Regex("^Display #(\\d+)")
        private val TASK_RE =
            Regex("^\\s+[*] Task\\{\\w+ #(\\d+) type=(\\w+).*?visible=(\\w+).*?mode=(\\w+)")
        private val BOUNDS_RE =
            Regex("^ {4}mBounds=Rect\\((-?\\d+), (-?\\d+) - (-?\\d+), (-?\\d+)\\)")
        private val MIN_RE = Regex("^ {4}isMinimized=(\\w+)")
        private val HIST_RE = Regex("ActivityRecord\\{\\w+ u\\d+ ([^/\\s]+)/(\\S+) t(\\d+)\\}")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private var pollJob: Job? = null

    /** Latest-wins coalescing map for fallback shell resize commands: never queues stale frames. */
    private val pendingShellResizes = ConcurrentHashMap<Int, Rect>()
    private val resizeDrainerRunning = AtomicBoolean(false)

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var snapshot = DexSnapshot()
        private set

    private var targetDisplay = -1
    private val sizedTasks = HashSet<Int>()
    private val boundsFixed = HashSet<Int>()
    private var cascade = 0

    init {
        session.onBinderFallbackResize = { taskId, rect ->
            enqueueCoalescedShellResize(taskId, rect)
        }
    }

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun start(displayId: Int) {
        targetDisplay = displayId
        if (pollJob != null) return
        pollJob = scope.launch {
            var last: DexSnapshot? = null
            var stable = 0
            while (isActive) {
                val next = readSnapshot()
                if (next != null) {
                    if (next == last) {
                        stable++
                    } else {
                        stable = 0
                        last = next
                        publish(next)
                    }
                } else {
                    stable = 0
                }
                val activeDelay = if (session.binderTasksSupported) POLL_BINDER_MS else POLL_SHELL_MS
                delay(if (stable >= 4) POLL_IDLE_MS else activeDelay)
            }
        }
    }

    fun stop() {
        if (session.onBinderFallbackResize != null) {
            session.onBinderFallbackResize = null
        }
        pendingShellResizes.clear()
        pollJob?.cancel()
        pollJob = null
        scope.cancel()
    }

    // -- Reading the window manager -------------------------------------------------

    private suspend fun readSnapshot(): DexSnapshot? {
        val display = targetDisplay
        if (display < 0 || session.displayId < 0) return null

        // 1. Try zero-fork Binder fast path via tf.Helper first.
        if (session.binderTasksSupported) {
            val binderSnap = session.queryTasksViaBinder(
                display, session.videoWidth, session.videoHeight
            )
            if (binderSnap != null) return binderSnap
        }

        // 2. Fallback: filtered dumpsys over ADB shell.
        val raw = try {
            session.shell(
                "dumpsys activity activities | grep -E " +
                    "'^(Display #|  [*] Task\\{|    mBounds=|    isMinimized=|[[:space:]]+[*] Hist)'",
                6000L
            )
        } catch (e: Exception) {
            Log.w(TAG, "task snapshot failed", e)
            return null
        }
        return parse(raw, session.videoWidth, session.videoHeight)
    }

    private fun parse(raw: String, videoW: Int, videoH: Int): DexSnapshot {
        val tasks = ArrayList<DexTask>()

        var inTarget = false
        var id = -1
        var pkg = ""
        var act = ""
        var visible = false
        var minimized = false
        var freeform = false
        var home = false
        var bounds: Rect? = null

        fun flush() {
            val b = bounds ?: Rect(0, 0, videoW, videoH)
            if (inTarget && id >= 0 && pkg.isNotEmpty()) {
                tasks.add(DexTask(id, pkg, act, Rect(b), visible, minimized, freeform, home))
            }
            id = -1
            bounds = null
        }

        for (line in raw.lineSequence()) {
            val d = DISPLAY_RE.find(line)
            if (d != null) {
                flush()
                inTarget = d.groupValues[1].toIntOrNull() == targetDisplay
                continue
            }
            if (!inTarget) continue

            val t = TASK_RE.find(line)
            if (t != null) {
                flush()
                id = t.groupValues[1].toIntOrNull() ?: -1
                home = t.groupValues[2] == "home"
                visible = t.groupValues[3] == "true"
                freeform = t.groupValues[4] == "freeform"
                pkg = ""
                act = ""
                minimized = false
                continue
            }

            if (id < 0) continue

            val h = HIST_RE.find(line)
            if (h != null) {
                if (pkg.isEmpty()) {
                    pkg = h.groupValues[1]
                    act = h.groupValues[2]
                }
                continue
            }

            if (bounds == null) {
                val b = BOUNDS_RE.find(line)
                if (b != null) {
                    bounds = Rect(
                        b.groupValues[1].toInt(),
                        b.groupValues[2].toInt(),
                        b.groupValues[3].toInt(),
                        b.groupValues[4].toInt()
                    )
                    continue
                }
            }

            val m = MIN_RE.find(line)
            if (m != null) minimized = m.groupValues[1] == "true"
        }
        flush()

        val w = if (videoW > 0) videoW else 1920
        val h = if (videoH > 0) videoH else 1080
        return DexSnapshot(tasks, w, h)
    }

    private fun publish(next: DexSnapshot) {
        val currentIds = next.tasks.map { it.taskId }.toHashSet()
        sizedTasks.retainAll(currentIds)
        boundsFixed.retainAll(currentIds)

        var resized: DexTask? = null
        for (task in next.tasks) {
            if (!sizedTasks.add(task.taskId)) continue
            if (task.packageName == context.packageName) continue
            if (!task.freeform || !task.visible) continue
            if (task.bounds.width() >= next.width * 97 / 100 &&
                task.bounds.height() >= next.height * 97 / 100
            ) {
                resized = task
            } else if (task.bounds.width() < next.width * 45 / 100) {
                resized = task
            }
        }

        snapshot = next
        if (VERBOSE) {
            Log.d(
                TAG,
                "snapshot ${next.tasks.size}: " + next.tasks.joinToString(" | ") {
                    "#${it.taskId} ${it.packageName} ${it.bounds} " +
                        "vis=${it.visible} ff=${it.freeform} home=${it.home}"
                }
            )
        }
        listeners.forEach { it.invoke() }

        val home = next.tasks.firstOrNull { it.packageName == context.packageName }
        if (home != null && home.freeform) {
            val full = Rect(0, 0, next.width, next.height)
            val b = home.bounds
            if (abs(b.left) > 2 || abs(b.top) > 2 ||
                abs(b.right - next.width) > 2 ||
                abs(b.bottom - next.height) > 2
            ) {
                resize(home.taskId, full)
            }
        }

        val barPx = (next.height * 42f / 1080f).toInt().coerceAtLeast(1)
        val bottomPx = next.height - (next.height * 68f / 1080f).toInt()
        for (task in next.tasks) {
            if (!task.freeform || !task.visible) continue
            if (task.packageName == context.packageName) continue
            if (!boundsFixed.add(task.taskId)) continue
            val b = task.bounds
            var fixed: Rect? = null
            if (b.top < barPx - 2 && b.height() > barPx + 80) {
                fixed = Rect(b.left, barPx, b.right, minOf(b.bottom, bottomPx))
            } else if (b.bottom > bottomPx + 2 && b.height() > 80) {
                fixed = Rect(b.left, b.top, b.right, bottomPx)
            }
            if (fixed != null) {
                resize(task.taskId, fixed)
            }
        }

        if (resized != null) {
            val task = resized
            val step = (next.height * 0.035f).toInt()
            val w = (next.width * 0.66f).toInt()
            val h = (next.height * 0.72f).toInt()
            val x = ((next.width - w) / 2 + (cascade % 3 - 1) * step).coerceIn(0, next.width - w)
            val y = ((next.height - h) / 2 - (cascade % 2) * step).coerceIn(0, next.height - h)
            cascade++
            scope.launch {
                delay(220)
                resize(task.taskId, Rect(x, y, x + w, y + h))
            }
        }
    }

    // -- Window operations ----------------------------------------------------------

    private fun exec(command: String) {
        scope.launch {
            try {
                opMutex.withLock { session.shell(command, 8000L) }
                Log.i(TAG, "op $command")
            } catch (e: Exception) {
                Log.w(TAG, "shell op failed: $command", e)
            }
        }
    }

    /**
     * Resizes/moves [taskId] to [rect].
     * Uses tf.Helper's zero-fork Binder resize when available; otherwise coalesces
     * pending rects per taskId (latest-wins) so dragging never queues stale shell calls.
     */
    fun resize(taskId: Int, rect: Rect) {
        val ctrl = session.controller
        if (session.binderResizeSupported && ctrl != null) {
            ctrl.sendTaskResize(taskId, rect.left, rect.top, rect.right, rect.bottom)
            return
        }
        enqueueCoalescedShellResize(taskId, rect)
    }

    private fun enqueueCoalescedShellResize(taskId: Int, rect: Rect) {
        pendingShellResizes[taskId] = Rect(rect)
        if (!resizeDrainerRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive) {
                    val keys = pendingShellResizes.keys.toList()
                    if (keys.isEmpty()) break
                    val sb = StringBuilder()
                    for (tid in keys) {
                        val r = pendingShellResizes.remove(tid) ?: continue
                        if (sb.isNotEmpty()) sb.append("; ")
                        sb.append("am task resize ").append(tid).append(' ')
                            .append(r.left).append(' ').append(r.top).append(' ')
                            .append(r.right).append(' ').append(r.bottom)
                    }
                    if (sb.isNotEmpty()) {
                        try {
                            opMutex.withLock { session.shell(sb.toString(), 8000L) }
                        } catch (e: Exception) {
                            Log.w(TAG, "coalesced resize failed", e)
                        }
                    }
                }
            } finally {
                resizeDrainerRunning.set(false)
                if (pendingShellResizes.isNotEmpty() && resizeDrainerRunning.compareAndSet(false, true)) {
                    // Race guard: another rect arrived just as the loop exited.
                    pendingShellResizes.entries.firstOrNull()?.let { (tid, r) ->
                        resizeDrainerRunning.set(false)
                        enqueueCoalescedShellResize(tid, r)
                    }
                }
            }
        }
    }

    /** Raises a task to the front. Uses WMShell desktopmode entry point (verified on One UI 9). */
    fun toFront(taskId: Int) {
        exec("wm shell desktopmode moveTaskToFront $taskId")
    }

    /** DeX-style close: stops the app process so the task and its window disappear. */
    fun close(packageName: String) {
        exec("am stop-app $packageName")
    }

    private fun inFullscreenMode(): Boolean = snapshot.tasks.any {
        !it.freeform && !it.home && it.packageName != context.packageName && it.visible
    }

    fun launch(packageName: String) {
        val display = targetDisplay
        if (display < 0) return
        val mode = if (inFullscreenMode()) 1 else 5
        scope.launch {
            try {
                val component = launchComponent(packageName) ?: return@launch
                opMutex.withLock {
                    session.shell(
                        "am start --display $display --windowingMode $mode -n $component",
                        8000L
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "launch $packageName failed", e)
            }
        }
    }

    private suspend fun launchComponent(packageName: String): String? {
        val resolved = opMutex.withLock {
            session.shell(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER $packageName",
                8000L
            )
        }
        return resolved.lineSequence().map { it.trim() }
            .lastOrNull { it.contains('/') }
    }

    fun enterTrueFullscreen(taskId: Int) {
        val home = homeTask()
        val snap = snapshot
        val others = snap.tasks.filter {
            it.visible && !it.home && it.freeform && it.taskId != taskId &&
                it.packageName != context.packageName
        }
        val sb = StringBuilder()
        if (home != null) sb.append("wm shell desktopmode moveTaskOutOfDesk ${home.taskId}; ")
        for (o in others) sb.append("wm shell desktopmode moveTaskOutOfDesk ${o.taskId}; ")
        sb.append("wm shell desktopmode moveTaskOutOfDesk $taskId; ")
        sb.append("wm shell desktopmode moveTaskToFront $taskId")
        exec(sb.toString())
    }

    private data class HandOff(val component: String, val scheme: String)

    private val handOffs = mapOf(
        "tv.danmaku.bilibilihd" to
            HandOff("tv.danmaku.bili.ui.intent.IntentHandlerActivity", "bilibili"),
        "tv.danmaku.bili" to
            HandOff("tv.danmaku.bili.ui.intent.IntentHandlerActivity", "bilibili"),
    )

    fun exitFullscreen(taskId: Int, packageName: String, rect: Rect) {
        val display = targetDisplay
        if (display < 0) return
        scope.launch {
            try {
                val handOff = handOffs[packageName]
                val start = if (handOff != null) {
                    "am start --display $display --windowingMode 5 " +
                        "-a android.intent.action.VIEW -d \"${handOff.scheme}://x\" " +
                        "-n $packageName/${handOff.component}"
                } else {
                    val component = launchComponent(packageName) ?: run {
                        resize(taskId, rect)
                        return@launch
                    }
                    "am start --display $display --windowingMode 5 -n $component"
                }
                opMutex.withLock {
                    session.shell(
                        "$start; sleep 0.4; " +
                            "am task resize $taskId ${rect.left} ${rect.top} " +
                            "${rect.right} ${rect.bottom}; " +
                            "am start --display $display --windowingMode 5 -n " +
                            "${context.packageName}/.LauncherActivity; " +
                            "wm shell desktopmode moveTaskToFront $taskId",
                        12000L
                    )
                }
                Log.i(TAG, "op exit fullscreen $taskId -> $rect")
            } catch (e: Exception) {
                Log.w(TAG, "exit fullscreen $taskId failed", e)
            }
        }
    }

    fun homeTask(): DexTask? =
        snapshot.tasks.firstOrNull { it.packageName == context.packageName }

    fun showHome() {
        val home = homeTask()
        if (home != null) {
            toFront(home.taskId)
            return
        }
        val display = targetDisplay
        if (display < 0) return
        exec(
            "am start --display $display --windowingMode 5 -n " +
                "${context.packageName}/.LauncherActivity"
        )
    }

    fun minimizeTask(taskId: Int, others: List<Int>) {
        val home = homeTask() ?: run { showHome(); return }
        val cmd = StringBuilder("wm shell desktopmode moveTaskToFront ${home.taskId}")
        for (id in others) {
            if (id != home.taskId) cmd.append("; wm shell desktopmode moveTaskToFront $id")
        }
        exec(cmd.toString())
    }
}
