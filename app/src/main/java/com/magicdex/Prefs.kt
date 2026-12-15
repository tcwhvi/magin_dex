package com.magicdex

import android.content.Context

object Prefs {
    private const val PREFS_NAME = "magicdex_prefs"
    private const val KEY_HAS_PAIRED = "has_paired_before"
    private const val KEY_DISPLAY_SPEC = "display_spec"
    private const val KEY_MOUSE_SENS = "mouse_sensitivity"
    private const val KEY_MOUSE_SPEED = "mouse_speed"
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

    fun getMouseSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_MOUSE_SENS, 0.5f)

    fun setMouseSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_MOUSE_SENS, value).apply()
    }

    /**
     * 外置鼠标（指针捕获模式）的指针增益：1.0 = 1 屏幕像素鼠标位移
     * 对应 1 视频像素指针位移。与触摸板速度互不影响。
     */
    fun getMouseSpeed(context: Context): Float =
        prefs(context).getFloat(KEY_MOUSE_SPEED, 0.8f)

    fun setMouseSpeed(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_MOUSE_SPEED, value).apply()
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
