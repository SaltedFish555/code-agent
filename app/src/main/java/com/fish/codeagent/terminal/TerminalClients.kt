package com.fish.codeagent.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

internal fun readClipboardText(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val primary = cm.primaryClip ?: return null
    if (primary.itemCount <= 0) return null
    return primary.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() }
}

class TerminalSessionClientImpl(
    private val context: Context,
    private val onTitleChangedCallback: (TerminalSession, String) -> Unit,
    private val onSessionFinishedCallback: (TerminalSession) -> Unit,
) : TerminalSessionClient {
    @Volatile
    private var onTextChangedCallback: (() -> Unit)? = null

    @Volatile
    private var onBellCallback: (() -> Unit)? = null

    fun attachView(onTextChanged: () -> Unit, onBell: () -> Unit) {
        onTextChangedCallback = onTextChanged
        onBellCallback = onBell
    }

    fun detachView() {
        onTextChangedCallback = null
        onBellCallback = null
    }

    override fun onTextChanged(changedSession: TerminalSession) { onTextChangedCallback?.invoke() }
    override fun onTitleChanged(changedSession: TerminalSession) = onTitleChangedCallback(changedSession, changedSession.title.orEmpty())
    override fun onSessionFinished(finishedSession: TerminalSession) = onSessionFinishedCallback(finishedSession)

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (text.isNullOrEmpty()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        readClipboardText(context)?.let { session?.write(it) }
    }

    override fun onBell(session: TerminalSession) { onBellCallback?.invoke() }
    override fun onColorsChanged(session: TerminalSession) { onTextChangedCallback?.invoke() }
    override fun onTerminalCursorStateChange(state: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK

    override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
    override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
    override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
    override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message.orEmpty()) }
    override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message.orEmpty()) }
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message.orEmpty(), e) }
    override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "", e) }

    companion object {
        private const val TAG = "TermSessionClient"
    }
}

class TerminalViewClientImpl(
    private val getView: () -> TerminalView?,
    private val consumeCtrl: () -> Boolean,
    private val consumeAlt: () -> Boolean,
    private val onFontSizeChanged: (Int) -> Unit,
    initialFontSizePx: Int = 34,
) : TerminalViewClient {
    private var fontSizePx: Int = initialFontSizePx

    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            fontSizePx = (fontSizePx + if (scale > 1.0f) 2 else -2).coerceIn(22, 60)
            onFontSizeChanged(fontSizePx)
            return 1.0f
        }
        return scale
    }

    override fun onSingleTapUp(e: MotionEvent) {
        val view = getView() ?: return
        view.requestFocus()
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showSoftInput(view, 0)
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    override fun shouldEnforceCharBasedInput(): Boolean = true
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) = Unit
    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
    override fun onLongPress(event: MotionEvent): Boolean = false
    override fun readControlKey(): Boolean = consumeCtrl()
    override fun readAltKey(): Boolean = consumeAlt()
    override fun readShiftKey(): Boolean = false
    override fun readFnKey(): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean = false
    override fun onEmulatorSet() { getView()?.onScreenUpdated() }

    override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
    override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
    override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
    override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message.orEmpty()) }
    override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message.orEmpty()) }
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message.orEmpty(), e) }
    override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "", e) }

    companion object {
        private const val TAG = "TermViewClient"
    }
}
