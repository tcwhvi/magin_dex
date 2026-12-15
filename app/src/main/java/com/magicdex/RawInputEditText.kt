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

            // Backspace on a soft keyboard usually arrives as a surrounding-text
            // delete, not as a key event; forward it to the remote instead of the
            // (empty) field — otherwise the IME may treat the failed delete as Back.
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) onImeKey?.invoke(KeyEvent.KEYCODE_DEL)
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) onImeKey?.invoke(KeyEvent.KEYCODE_DEL)
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }
        }
    }
}
