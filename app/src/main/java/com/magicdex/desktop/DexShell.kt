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
import java.util.concurrent.CopyOnWriteArrayList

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
 * The virtual display is owned by the scrcpy server running as shell, so the only
 * way to know what is on it (and to move things around) is the same shell we use
 * for the session:
 *
 *  - `dumpsys activity activities | grep …` gives the task list, top to bottom,
 *    with each task's bounds — cheap enough to poll ~2×/s.
 *  - `am task resize` moves/resizes a freeform task (verified working), which is
 *    what makes drag / snap / maximise possible without a system-signed window
 *    manager.
 *
 * Everything is best-effort: a failed shell call must never take the viewer down.
 */
class DexShell(
    private val context: Context,
    private val session: ScrcpySession,
) {
    companion object {
        private const val TAG = "DexShell"

        /** Poll interval while something is changing. */
        private const val POLL_MS = 800L

        /** Poll interval once the task list has been stable for a few rounds. */
        private const val POLL_IDLE_MS = 3000L

        /** Set while chasing a window-manager problem: logs every polled snapshot. */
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

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Latest snapshot; read from the UI thread while the poller writes it. */
    @Volatile
    var snapshot = DexSnapshot()
        private set

    private var targetDisplay = -1

    /** Task ids already given a default window size, so we never fight the user. */
    private val sizedTasks = HashSet<Int>()

    /** Task ids whose bounds were already fitted below the bar / above the dock once. */
    private val boundsFixed = HashSet<Int>()
    private var cascade = 0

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
                        // Only repaint the desktop overlays when something actually
                        // changed (a full-screen redraw at 2K/4K costs real frames).
                        publish(next)
                    }
                } else {
                    stable = 0
                }
                // Each poll is a full `dumpsys activity` (~50 ms on the phone's CPU).
                // Keep it responsive while windows change, back off when nothing does.
                delay(if (stable >= 3) POLL_IDLE_MS else POLL_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        scope.cancel()
    }

    // -- Reading the window manager -------------------------------------------------

    private suspend fun readSnapshot(): DexSnapshot? {
        val display = targetDisplay
        if (display < 0 || session.displayId < 0) return null
        val raw = try {
            // Only the handful of lines that carry task identity / geometry: the full
            // dump is ~120 KB and this runs twice a second.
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
            // A task with no mBounds is filling the display: report the display rect so
            // the shell can still draw chrome for it (and window it if it is freeform).
            val b = bounds ?: Rect(0, 0, videoW, videoH)
            if (inTarget && id >= 0 && b != null && pkg.isNotEmpty()) {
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

        // A freshly launched app lands in the freeform default box (a small square in
        // the middle). Give it a desktop-sized window the first time we see it.
        var resized: DexTask? = null
        for (task in next.tasks) {
            if (!sizedTasks.add(task.taskId)) continue
            if (task.packageName == context.packageName) continue
            if (!task.freeform || !task.visible) continue
            if (task.bounds.width() >= next.width * 97 / 100 &&
                task.bounds.height() >= next.height * 97 / 100
            ) {
                // Came up full screen (a task carried over from a fullscreen display):
                // give it a window so it behaves like an app, not the wallpaper.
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

        // The desktop itself must cover the whole display: on a freeform display the
        // launcher comes up as a window, which would leave the system home showing
        // around it.
        val home = next.tasks.firstOrNull { it.packageName == context.packageName }
        if (home != null && home.freeform) {
            val full = Rect(0, 0, next.width, next.height)
            val b = home.bounds
            if (kotlin.math.abs(b.left) > 2 || kotlin.math.abs(b.top) > 2 ||
                kotlin.math.abs(b.right - next.width) > 2 ||
                kotlin.math.abs(b.bottom - next.height) > 2
            ) {
                scope.launch { resize(home.taskId, full) }
            }
        }

        // The title bar is painted above the window frame; a window whose top sits
        // under the bar strip would have the bar painted over the app's own top row
        // (the system's default freeform bounds start at y=27, the bar is 52 high).
        // Push such windows down below the strip.
        val barPx = (next.height * 42f / 1080f).toInt().coerceAtLeast(1)
        val bottomPx = next.height - (next.height * 68f / 1080f).toInt()
        for (task in next.tasks) {
            if (!task.freeform || !task.visible) continue
            if (task.packageName == context.packageName) continue
            // Only once per task, on first sight: afterwards the user may drag the
            // window partly off-screen / over the dock and must not be pulled back.
            if (!boundsFixed.add(task.taskId)) continue
            val b = task.bounds
            var fixed: Rect? = null
            if (b.top < barPx - 2 && b.height() > barPx + 80) {
                fixed = Rect(b.left, barPx, b.right, minOf(b.bottom, bottomPx))
            } else if (b.bottom > bottomPx + 2 && b.height() > 80) {
                fixed = Rect(b.left, b.top, b.right, bottomPx)
            }
            if (fixed != null) {
                scope.launch { resize(task.taskId, fixed) }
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

    fun resize(taskId: Int, rect: Rect) {
        exec("am task resize $taskId ${rect.left} ${rect.top} ${rect.right} ${rect.bottom}")
    }

    /** Raises a task to the front. Uses the desktop-mode shell entry point (rc=0 on One UI 9). */
    fun toFront(taskId: Int) {
        exec("wm shell desktopmode moveTaskToFront $taskId")
    }

    /** DeX-style close: the process is stopped, so the task and its window go away. */
    fun close(packageName: String) {
        exec("am stop-app $packageName")
    }

    /** True while the desktop is in "全屏档" (at least one fullscreen app task). */
    private fun inFullscreenMode(): Boolean = snapshot.tasks.any {
        !it.freeform && !it.home && it.packageName != context.packageName && it.visible
    }

    /** Starts an app on the DeX display as a freeform window (fullscreen in 全屏档). */
    fun launch(packageName: String) {
        val display = targetDisplay
        if (display < 0) return
        // A freeform window launched while an app is fullscreen would sit in the
        // always-on-top layer above the fullscreen app; start it fullscreen too.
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

    /**
     * The component the launcher starts for [packageName].
     *
     * It is the only activity of a third-party app that is guaranteed to be
     * exported, which is why the windowing-mode switches below go through it
     * instead of the (usually unexported) activity on top of the stack.
     */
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

    /**
     * True fullscreen windowing mode: the app then reports `isInMultiWindowMode=false`,
     * which is the *only* way its own fullscreen affordances (a video player's
     * bottom-right button) become usable. Verified working.
     *
     * It is a one-way door on this ROM — nothing puts the task back into freeform
     * (`am task resize`, `am task resizeable`, `moveTaskToDesk` and `createDesk` are
     * all no-ops or unimplemented for a fullscreen task). Exposed only behind the
     * touchpad's explicit "hold ⛶" gesture, which warns about that cost; never call
     * it for the normal fullscreen toggle.
     */
    fun enterTrueFullscreen(taskId: Int) {
        // A true-fullscreen task is NOT always-on-top on this ROM, while every freeform
        // task is (isAlwaysOnTopFreeform). Any freeform window (desktop included) would
        // paint over the fullscreen app and it would simply vanish. Put the desktop,
        // the app and every other visible window into the fullscreen layer as well —
        // then the whole desktop shares one layer and moveTaskToFront decides the
        // order, so the fullscreen app really is on top and the dock can still switch
        // to the other apps. `am start --windowingMode 1` does NOT do that; the
        // moveTaskOutOfDesk shell command works on any freeform task.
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

    /**
     * One app's "hand-off" activity: exported, shares the app's task affinity, and
     * finishes itself on an intent it cannot route. Starting it with
     * `--windowingMode 5` is the only way found to put a fullscreen task back into
     * freeform, *without* disturbing what the user was looking at.
     *
     * Why this works (verified on Bilibili): `am start --windowingMode 5` applies the
     * mode to the *target task*. Pointing it at the app's launcher activity would also
     * work but drags that activity to the top of the stack — the user sees "the app
     * restarted and my video is gone". Pointing it at a transient hand-off activity
     * changes the mode, pushes the hand-off on top, and the hand-off finishes at once,
     * so the stack returns to exactly what was on screen (same ActivityRecord).
     */
    private data class HandOff(val component: String, val scheme: String)

    private val handOffs = mapOf(
        "tv.danmaku.bilibilihd" to
            HandOff("tv.danmaku.bili.ui.intent.IntentHandlerActivity", "bilibili"),
        "tv.danmaku.bili" to
            HandOff("tv.danmaku.bili.ui.intent.IntentHandlerActivity", "bilibili"),
    )

    /**
     * Brings a true-fullscreen task back to a freeform window at [rect], leaving the
     * activity stack untouched whenever the app has a hand-off activity.
     *
     * `am task resize` is a no-op on a fullscreen task, so the windowing mode has to
     * be switched first and the resize lands after that.
     */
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
                    // No hand-off activity: fall back to the launcher entry point.
                    // This does reorder the stack (the app's root activity surfaces),
                    // so it is a last resort — see the class note above.
                    "am start --display $display --windowingMode 5 -n $component"
                }
                opMutex.withLock {
                    session.shell(
                        "$start; sleep 0.4; " +
                            "am task resize $taskId ${rect.left} ${rect.top} " +
                            "${rect.right} ${rect.bottom}; " +
                            // The desktop went fullscreen for the fullscreen app (see
                            // enterTrueFullscreen); put it back into a freeform window
                            // so it is always-on-top again, then raise the app above it.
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

    /** The task running our own desktop home, if it is on screen. */
    fun homeTask(): DexTask? =
        snapshot.tasks.firstOrNull { it.packageName == context.packageName }

    /** Brings the desktop (wallpaper + icons) forward, hiding the app windows behind it. */
    fun showHome() {
        val home = homeTask()
        if (home != null) {
            // Not `visible`: a desktop behind a fullscreen app is visible=false, and the
            // am-start fallback below would turn a fullscreen desktop back into a
            // freeform window (breaking the fullscreen layer).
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

    /**
     * Minimises one task only: the desktop (full-screen) goes to the front covering
     * everything, then every other window is raised back above it — only [taskId]
     * stays hidden behind the desktop.
     */
    fun minimizeTask(taskId: Int, others: List<Int>) {
        val home = homeTask() ?: run { showHome(); return }
        val cmd = StringBuilder("wm shell desktopmode moveTaskToFront ${home.taskId}")
        for (id in others) {
            if (id != home.taskId) cmd.append("; wm shell desktopmode moveTaskToFront $id")
        }
        exec(cmd.toString())
    }
}
