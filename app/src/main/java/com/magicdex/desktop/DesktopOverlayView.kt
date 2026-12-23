package com.magicdex.desktop

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Draws the desktop shell ([DesktopController]) on top of the DeX video.
 *
 * Deliberately passive: touches are resolved by the viewer against the *pointer*
 * position (the phone is a trackpad), so this view never consumes input — anything
 * it swallowed would never reach the touchpad underneath.
 */
class DesktopOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var controller: DesktopController? = null

    /** Supplies live pointer coordinates in video space so hover highlights & wake pulses render accurately. */
    var cursorProvider: (() -> Pair<Float, Float>?)? = null

    /** Hardware cursor views handle the arrow glyph by default; enable only if a software glyph is desired. */
    var drawSoftwareCursor: Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = controller ?: return
        if (width == 0 || height == 0) return
        c.draw(canvas, width, height, cursorProvider?.invoke(), drawSoftwareCursor)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false
}
