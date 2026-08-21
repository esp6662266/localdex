package com.localdex

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * Tiny IME target used by the fullscreen DeX viewer.
 *
 * Android IMEs compose Hangul locally. Text is forwarded only after the composing
 * span is committed, so intermediate forms such as ㅎ -> 하 -> 한 are not injected
 * three times into the remote DeX field.
 */
class DexInputEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatEditText(context, attrs) {

    var onCommittedText: ((CharSequence) -> Unit)? = null
    var onRemoteKey: ((action: Int, keyCode: Int, repeat: Int, metaState: Int) -> Unit)? = null

    private var clearing = false

    init {
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        isSingleLine = false
        setTextColor(android.graphics.Color.TRANSPARENT)
        setHintTextColor(android.graphics.Color.TRANSPARENT)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        isCursorVisible = false

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(value: Editable) {
                if (clearing || BaseInputConnection.getComposingSpanStart(value) >= 0) return
                if (value.isEmpty()) return

                onCommittedText?.invoke(value.toString())
                clearing = true
                value.clear()
                clearing = false
            }
        })
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, false) {
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (text.isNullOrEmpty()) {
                    repeat(beforeLength.coerceAtLeast(1)) {
                        sendRemotePress(KeyEvent.KEYCODE_DEL)
                    }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                onRemoteKey?.invoke(
                    event.action,
                    event.keyCode,
                    event.repeatCount,
                    event.metaState
                )
                return true
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                sendRemotePress(KeyEvent.KEYCODE_ENTER)
                return true
            }
        }
    }

    private fun sendRemotePress(keyCode: Int) {
        onRemoteKey?.invoke(KeyEvent.ACTION_DOWN, keyCode, 0, 0)
        onRemoteKey?.invoke(KeyEvent.ACTION_UP, keyCode, 0, 0)
    }
}
