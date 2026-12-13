package com.magicdex

import android.content.Context

object Prefs {
    private const val PREFS_NAME = "magicdex_prefs"
    private const val KEY_HAS_PAIRED = "has_paired_before"
    private const val KEY_DISPLAY_SPEC = "display_spec"
    private const val KEY_MOUSE_SENS = "mouse_sensitivity"
    private const val KEY_MAX_FPS = "max_fps"
    private const val KEY_WINDOWED = "windowed_desktop"

    const val DEFAULT_DISPLAY_SPEC = "3840x2160/221"

    /**
     * DeX 风窗口模式：App 以可拖动/缩放的窗口打开。
     * 默认开启：虚拟屏没有系统标题栏，标题栏、任务栏和窗口拖动/贴边都由
     * MagicDex 自己的桌面外壳（见 com.magicdex.desktop）画在视频之上。
     */
    fun getWindowed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WINDOWED, true)

    fun setWindowed(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WINDOWED, value).apply()
    }

    fun getMaxFps(context: Context): Int = prefs(context).getInt(KEY_MAX_FPS, 60)

    fun setMaxFps(context: Context, fps: Int) {
        prefs(context).edit().putInt(KEY_MAX_FPS, fps).apply()
    }

    fun getMouseSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_MOUSE_SENS, 0.5f)

    fun setMouseSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_MOUSE_SENS, value).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasPairedBefore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAS_PAIRED, false)

    fun setHasPairedBefore(context: Context) {
        prefs(context).edit().putBoolean(KEY_HAS_PAIRED, true).apply()
    }

    fun getDisplaySpec(context: Context): String {
        val p = prefs(context)
        // One-time migration to the 4K default (older builds stored 1080p).
        if (!p.getBoolean("spec_4k_migrated", false)) {
            p.edit()
                .putBoolean("spec_4k_migrated", true)
                .putString(KEY_DISPLAY_SPEC, DEFAULT_DISPLAY_SPEC)
                .apply()
            return DEFAULT_DISPLAY_SPEC
        }
        return p.getString(KEY_DISPLAY_SPEC, DEFAULT_DISPLAY_SPEC) ?: DEFAULT_DISPLAY_SPEC
    }

    fun setDisplaySpec(context: Context, spec: String) {
        prefs(context).edit().putString(KEY_DISPLAY_SPEC, spec).apply()
    }
}
