package com.magicdex

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * Invisible EditText used to summon the IME. Committed text (the final result of
 * pinyin/other IME composition) is forwarded instead of the raw key strokes, so
 * the viewer can inject the same text into the DeX display.
 */
class RawInputEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatEditText(context, attrs) {

    var onCommitText: ((String) -> Unit)? = null
    var onImeKey: ((Int) -> Unit)? = null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) onCommitText?.invoke(text.toString())
                return true
            }

            override fun sendKeyEvent(event: KeyEvent?): Boolean {
                if (event?.action == KeyEvent.ACTION_DOWN) {
                    onImeKey?.invoke(event.keyCode)
                }
                return true
            }
        }
    }
}
