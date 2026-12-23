package com.magicdex

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.view.Surface

/**
 * Holds the output Surface the shell helper (tf.Helper) renders the virtual display
 * into directly (no video encoder/decoder in between).
 *
 * The helper reaches [SurfaceBridgeProvider] through ContentProviderExternal and
 * calls "getSurface" to pull the current surface; whenever the app swaps or clears
 * the surface it sends TYPE_SURFACE_REFRESH on the helper's stdin so it re-reads it.
 */
object SurfaceBridge {
    @Volatile
    var surface: Surface? = null

    const val AUTHORITY = "com.magicdex.surfacebridge"
}

class SurfaceBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (callingUid != Process.SHELL_UID &&
            callingUid != Process.ROOT_UID &&
            callingUid != Process.myUid()
        ) {
            throw SecurityException("SurfaceBridge: unauthorized caller uid=$callingUid")
        }
        val out = Bundle()
        if (method == "getSurface") {
            val s = SurfaceBridge.surface
            if (s != null && s.isValid) {
                out.putBoolean("ok", true)
                out.putParcelable("surface", s)
            } else {
                out.putBoolean("ok", false)
            }
        }
        return out
    }
}
