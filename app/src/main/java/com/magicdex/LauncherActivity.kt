package com.magicdex

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.magicdex.scrcpy.ScrcpySession
import kotlin.math.ceil
import kotlin.math.min

/**
 * The DeX desktop: wallpaper plus an icon grid, rendered full screen on the virtual
 * display. App windows open as freeform windows on top of it, and the taskbar is
 * painted over the video by the viewer's desktop shell, so this screen keeps its
 * bottom strip clear for it.
 *
 * Sizes come from the display's pixel size (not dp): the virtual display's density is
 * unrelated to the phone's, so dp sizing made icons tiny at 1080p/4K.
 */
class LauncherActivity : Activity() {

    private data class Entry(val label: String, val pkg: String, val icon: Drawable)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val apps = queryApps()

        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val padX = (w * 0.045f).toInt()
        val padTop = (h * 0.055f).toInt()
        // Leave room for the taskbar the viewer paints at the bottom of the video.
        val padBottom = (h * 0.115f).toInt()

        val cols = 6
        val cellW = (w - 2 * padX) / cols
        val cellH = (h * 0.175f).toInt()
        val iconPx = min(cellW * 0.52f, cellH * 0.54f).toInt().coerceAtLeast(24)
        val labelPx = h * 0.0155f
        val iconLabelGap = (cellH * 0.05f).toInt()

        val grid = LinearLayout(this)
        grid.orientation = LinearLayout.VERTICAL

        val rowCount = ceil(apps.size.toDouble() / cols).toInt().coerceAtLeast(1)
        for (r in 0 until rowCount) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for (c in 0 until cols) {
                val index = r * cols + c
                val cell = LinearLayout(this)
                cell.orientation = LinearLayout.VERTICAL
                cell.gravity = Gravity.CENTER_HORIZONTAL
                row.addView(
                    cell,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                )
                if (index >= apps.size) continue
                val entry = apps[index]
                val iv = ImageView(this)
                iv.setImageDrawable(entry.icon)
                val ivLp = LinearLayout.LayoutParams(iconPx, iconPx)
                ivLp.topMargin = (cellH * 0.16f).toInt()
                cell.addView(iv, ivLp)
                val tv = TextView(this)
                tv.text = entry.label
                tv.setTextColor(0xFFE9ECF1.toInt())
                tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, labelPx)
                tv.gravity = Gravity.CENTER_HORIZONTAL
                tv.maxLines = 1
                tv.ellipsize = TextUtils.TruncateAt.END
                val tvLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                tvLp.topMargin = iconLabelGap
                cell.addView(tv, tvLp)
                cell.setOnClickListener {
                    val s = ScrcpySession.current
                    if (s != null && s.displayId >= 0) {
                        // Ask for the virtual display directly; while the phone is folded
                        // an activity start gets rerouted to the cover display.
                        val intent = packageManager.getLaunchIntentForPackage(entry.pkg)
                        if (intent != null) {
                            val opts = android.app.ActivityOptions.makeBasic()
                                .setLaunchDisplayId(s.displayId)
                                .toBundle()
                            try {
                                startActivity(intent, opts)
                                return@setOnClickListener
                            } catch (e: Exception) {
                                android.util.Log.w("Launcher", "display launch failed", e)
                            }
                        }
                    }
                    startService(
                        Intent(this, DexService::class.java)
                            .setAction(DexService.ACTION_LAUNCH)
                            .putExtra(DexService.EXTRA_PACKAGE, entry.pkg)
                    )
                }
            }
            grid.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, cellH)
            )
        }

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.setPadding(padX, padTop, padX, padBottom)
        scroll.addView(
            grid,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val root = FrameLayout(this)
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF0D1017.toInt(), 0xFF16202E.toInt(), 0xFF1E2A3C.toInt())
        )
        root.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
    }

    private fun queryApps(): List<Entry> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { Entry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.loadIcon(pm)) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }
}
