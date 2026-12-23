package com.magicdex

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.magicdex.desktop.DesktopController
import com.magicdex.desktop.DesktopOverlayView
import com.magicdex.scrcpy.ScrcpySession

/**
 * Manages the external monitor / AR glasses [Presentation], video [SurfaceView],
 * desktop chrome [DesktopOverlayView], and zero-layout hardware-translated cursor view.
 *
 * Preserves Flip5 fold/unfold display transition resilience (250 ms retry when an
 * external display momentarily drops `STATE_ON` during inner/cover switching).
 */
class ExternalPresentationController(
    private val activity: AppCompatActivity,
    private val rootProvider: () -> FrameLayout?,
    private val sessionProvider: () -> ScrcpySession?,
    private val desktopProvider: () -> DesktopController?,
    private val coverDisplayId: Int,
    private val onTargetActivated: () -> Unit,
    private val onFallbackToPhone: () -> Unit,
    private val onModeRailSync: () -> Unit,
    private val onOfferSurface: () -> Unit,
) {
    private var displayManager: DisplayManager? = null
    private var presentation: Presentation? = null
    private var surfaceView: SurfaceView? = null
    private var overlayView: DesktopOverlayView? = null
    private var cursorView: View? = null

    private var presentationDisplayId = -1
    private var cursorMaskShown = -1
    private var cursorSizePx = 17

    var onPresentationChanged: (() -> Unit)? = null

    var surfaceReady = false
        private set
    var surfaceGiven = false

    val isPresenting: Boolean
        get() = presentation != null

    val surface: Surface?
        get() = surfaceView?.holder?.surface

    private val retryRunnable = Runnable { refresh() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            refresh()
        }

        override fun onDisplayChanged(displayId: Int) {
            val myId = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
            if (displayId != Display.DEFAULT_DISPLAY &&
                displayId != coverDisplayId &&
                displayId != myId
            ) {
                refresh()
            }
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == presentationDisplayId) {
                refresh()
            }
        }
    }

    fun start() {
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        dm.registerDisplayListener(displayListener, null)
        refresh()
    }

    fun stop() {
        cancelRetry()
        displayManager?.unregisterDisplayListener(displayListener)
        close()
    }

    fun invalidateOverlay() {
        overlayView?.postInvalidate()
    }

    fun setFixedVideoSize(videoW: Int, videoH: Int) {
        if (videoW > 0 && videoH > 0 && surfaceReady) {
            surfaceView?.holder?.setFixedSize(videoW, videoH)
        }
    }

    /** Subtle scale-pop on the cursor arrow when waking from a blacked-out touchpad. */
    fun pulseCursor() {
        val cv = cursorView ?: return
        cv.animate().cancel()
        cv.scaleX = 1.55f
        cv.scaleY = 1.55f
        cv.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .start()
    }

    fun showCursorAt(videoX: Int, videoY: Int, resizeMask: Int) {
        val cv = cursorView ?: return
        val sv = surfaceView ?: return
        val s = sessionProvider() ?: return
        if (s.videoWidth == 0 || sv.width == 0 || sv.height == 0) return
        val px = videoX.toFloat() * sv.width / s.videoWidth
        val py = videoY.toFloat() * sv.height / s.videoHeight
        if (resizeMask == 0) {
            val d = activity.resources.displayMetrics.density
            cv.translationX = px - 2f * d
            cv.translationY = py - 2f * d
        } else {
            cv.translationX = px - cursorSizePx / 2f
            cv.translationY = py - cursorSizePx / 2f
        }
        if (resizeMask != cursorMaskShown) {
            cursorMaskShown = resizeMask
            if (resizeMask == 0) {
                cv.setBackgroundResource(R.drawable.cursor_arrow)
                cv.rotation = 0f
            } else {
                cv.setBackgroundResource(R.drawable.cursor_resize)
                val left = resizeMask and 1 != 0
                val top = resizeMask and 2 != 0
                val right = resizeMask and 4 != 0
                val bottom = resizeMask and 8 != 0
                cv.rotation = when {
                    (left || right) && (top || bottom) ->
                        if ((left && top) || (right && bottom)) 45f else -45f
                    left || right -> 0f
                    else -> 90f
                }
            }
        }
        if (cv.visibility != View.VISIBLE) cv.visibility = View.VISIBLE
    }

    private fun scheduleRetry() {
        if (activity.isFinishing || activity.isDestroyed) return
        val root = rootProvider() ?: return
        root.removeCallbacks(retryRunnable)
        root.postDelayed(retryRunnable, 250L)
    }

    fun cancelRetry() {
        rootProvider()?.removeCallbacks(retryRunnable)
    }

    private fun externalCandidates(): List<Display> {
        val dm = displayManager ?: return emptyList()
        val myDisplayId = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        val virtualId = sessionProvider()?.displayId ?: -1
        return dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filter { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
                d.displayId != myDisplayId &&
                d.displayId != coverDisplayId &&
                d.displayId != virtualId &&
                !d.name.equals("scrcpy", ignoreCase = true) &&
                !d.name.equals("magicdex", ignoreCase = true)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun refresh() {
        if (displayManager == null) return
        val candidates = externalCandidates()
        val target: Display? = candidates
            .filter { it.isValid && it.state == Display.STATE_ON }
            .maxByOrNull { it.width.toLong() * it.height }

        Log.i(
            "ViewerActivity",
            "presentation target -> ${target?.displayId ?: "none"} cand=${candidates.size}"
        )

        if (target == null) {
            if (candidates.isNotEmpty()) {
                scheduleRetry()
                onModeRailSync()
                return
            }
            cancelRetry()
            close()
            onFallbackToPhone()
            onModeRailSync()
            return
        }

        cancelRetry()
        if (presentation != null && presentationDisplayId == target.displayId) {
            onModeRailSync()
            return
        }

        close()
        presentationDisplayId = target.displayId
        surfaceReady = false
        surfaceGiven = false
        onTargetActivated()

        val pres = Presentation(activity, target)
        val container = FrameLayout(pres.context).apply {
            setBackgroundColor(Color.BLACK)
        }
        val sv = SurfaceView(pres.context)
        container.addView(
            sv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        desktopProvider()?.let { shellController ->
            val overlay = DesktopOverlayView(pres.context).apply {
                controller = shellController
                cursorProvider = { sessionProvider()?.controller?.cursorPair() }
                drawSoftwareCursor = false
            }
            container.addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            overlayView = overlay
        }

        val cursor = View(pres.context)
        val cursorSize = (44 * pres.context.resources.displayMetrics.density).toInt()
        cursorSizePx = cursorSize
        cursor.layoutParams = FrameLayout.LayoutParams(cursorSize, cursorSize)
        cursor.setBackgroundResource(R.drawable.cursor_arrow)
        cursor.visibility = View.GONE
        container.addView(cursor)

        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (presentation !== pres) return
                val s0 = sessionProvider()
                if (s0 != null && s0.videoWidth > 0) {
                    holder.setFixedSize(s0.videoWidth, s0.videoHeight)
                }
                surfaceReady = true
                surfaceGiven = false
                onOfferSurface()
                // The new SurfaceView has been laid out by now, so forceCursorRefresh()
                // can actually position/show the freshly-created (GONE) cursor view.
                onPresentationChanged?.invoke()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (presentation === pres) {
                    surfaceReady = false
                    surfaceGiven = false
                }
                sessionProvider()?.clearOutputSurface(holder.surface)
            }
        })

        sv.setOnTouchListener { v, event ->
            val s = sessionProvider() ?: return@setOnTouchListener false
            s.controller?.forwardMotionEvent(event, v.width, v.height, s.videoWidth, s.videoHeight)
            true
        }

        pres.setOnDismissListener {
            if (presentation !== pres) return@setOnDismissListener
            overlayView = null
            presentation = null
            surfaceView = null
            cursorView = null
            surfaceReady = false
            surfaceGiven = false
            presentationDisplayId = -1
            if (externalCandidates().isNotEmpty()) {
                Log.i("ViewerActivity", "presentation dismissed while external display present, retrying")
                scheduleRetry()
            } else {
                onFallbackToPhone()
            }
            onModeRailSync()
        }

        presentation = pres
        surfaceView = sv
        cursorView = cursor
        cursorMaskShown = -1
        pres.setContentView(container)
        try {
            pres.show()
        } catch (e: Exception) {
            Log.w("ViewerPres", "Presentation show failed", e)
            presentation = null
            overlayView = null
            surfaceView = null
            cursorView = null
            surfaceReady = false
            surfaceGiven = false
            presentationDisplayId = -1
            if (externalCandidates().isNotEmpty()) {
                scheduleRetry()
            } else {
                onFallbackToPhone()
            }
            onModeRailSync()
            return
        }
        onPresentationChanged?.invoke()
        onModeRailSync()
    }

    fun close() {
        overlayView = null
        val pres = presentation ?: return
        presentation = null
        surfaceView = null
        cursorView = null
        surfaceReady = false
        surfaceGiven = false
        presentationDisplayId = -1
        try {
            pres.dismiss()
        } catch (_: Exception) {
        }
    }
}
