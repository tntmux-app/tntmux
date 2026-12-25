package com.tntmux.feature.desktop

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.input.TerminalKeyboardModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground-only grace window for an in-flight OSC 52 copy from the previously focused pane after
 * focus switches to another tile (for example, copying from Codex and immediately tapping Claude).
 */
private const val REMOTE_COPY_GRACE_MILLIS = 1_500L

/** Routes the desktop editor and the clipboard to the pane that takes keys. */
internal class DesktopKeyboard(
    private val gl: TerminalGlDesktopView,
    private val clipboard: TerminalClipboard,
    private val holder: DesktopStateHolder,
    private val typed: () -> Unit,
    private val schedule: () -> Unit,
) {
    private var target: TerminalController? = null
    private var copies: Pair<TerminalEngine, Job>? = null
    private var graceCopies: Pair<TerminalEngine, Job>? = null
    private var dismissal: Job? = null
    private var imeRestore: Job? = null
    private var unaskedRecheck: Job? = null

    var requested: Boolean
        get() = holder.keyboardRequested
        set(value) {
            holder.keyboardRequested = value
            schedule()
        }

    init {
        gl.onPasteRequest = {
            target?.let {
                showPasteResult(gl.context, it.pasteFromClipboard(clipboard::literalText))
            }
        }
        // An IME clipboard chip can send multi-line or oversized (> 4 KiB) text as a single paste.
        gl.onPasteText = { text, requireBracketed ->
            val controller = target
            when {
                controller == null -> null
                requireBracketed ->
                    controller.bracketedPaste(text)?.let { paste ->
                        { showPasteResult(gl.context, paste()) }
                    }
                else -> ({ showPasteResult(gl.context, controller.paste(text)) })
            }
        }
        gl.keyboardModel = ::TerminalKeyboardModel
        gl.onTyped = typed
    }

    /** Applies the editor preference before a terminal takes keys and creates its editor. */
    fun applyPreferences(preferences: SavedPreferences) {
        gl.imeSuggestions = preferences.keyboardSuggestions
    }

    fun target(engine: TerminalEngine?, tile: TerminalController?, scope: CoroutineScope) {
        if (copies?.first !== engine) {
            val previous = copies
            copies = null
            previous?.second?.cancel()
            cancelGraceCopies()
            // Keep a short foreground-only grace collector when switching directly between two live
            // focused panes (never on backgrounding, clearing focus, exiting, or covering panels).
            if (previous != null && engine != null) {
                val prevEngine = previous.first
                val graceJob = scope.launch {
                    val collector = launch {
                        prevEngine.remoteCopies.collect { clipboard.copySelection(it) }
                    }
                    try {
                        delay(REMOTE_COPY_GRACE_MILLIS)
                    } finally {
                        collector.cancel()
                        if (graceCopies?.second === coroutineContext[Job]) graceCopies = null
                    }
                }
                graceCopies = prevEngine to graceJob
            }
            copies = engine?.let { e ->
                e to
                    scope.launch {
                        e.remoteCopies.collect {
                            cancelGraceCopies()
                            clipboard.copySelection(it)
                        }
                    }
            }
        }
        target = tile
    }

    fun clearTarget() {
        copies?.second?.cancel()
        copies = null
        cancelGraceCopies()
        target = null
    }

    private fun cancelGraceCopies() {
        graceCopies?.second?.cancel()
        graceCopies = null
    }

    fun pressExtraKey(controller: TerminalController, key: ExtraKey) {
        gl.endComposition()
        controller.pressExtraKey(key)
        typed()
    }

    fun typeMacro(controller: TerminalController, text: String) {
        gl.endComposition()
        showPasteResult(gl.context, controller.typeMacro(text))
    }

    fun ime(visible: Boolean) {
        holder.ime(visible)
        gl.imeVisible(visible)
    }

    fun windowFocus(focused: Boolean) {
        holder.windowFocus(focused)
        // A dialog can return its keyboard to the terminal's editor along with the focus.
        if (focused) schedule()
    }

    fun hide() {
        cancelGraceCopies()
        gl.hideSoftKeyboard()
        holder.desktopHidden()
    }

    fun serve(
        focused: String?,
        controller: TerminalController?,
        exiting: Boolean,
        covered: Boolean,
        suppressImeShow: Boolean,
        scope: CoroutineScope,
    ) {
        val frame =
            holder.serveKeyboard(
                focused != null,
                focused?.takeIf {
                    !exiting &&
                        controller != null &&
                        controller.state.value is TerminalUiState.Live &&
                        !controller.windowSwitch.value.pending &&
                        controller.paneEditMode.value == PaneEditMode.NONE &&
                        !covered
                },
            )
        frame.dismissal?.let { watched ->
            dismissal?.cancel()
            dismissal = scope.launch {
                delay(IME_DISMISS_GRACE_MILLIS)
                if (holder.dismissalLasted(watched)) schedule()
            }
        }
        frame.imeRestore?.let { token ->
            imeRestore?.cancel()
            imeRestore = scope.launch {
                delay(IME_DISMISS_GRACE_MILLIS)
                if (holder.imeRestoreExpired(token)) schedule()
            }
        }
        gl.softKeyboard = holder.showsKeyboard
        // Hold off showIme() while a dismissal grace is pending or a popup/dialog sits over the
        // desktop (so opening TileMenu or transitioning from it to a dialog never races IME open).
        gl.softKeyboardDismissing = holder.dismissingKeyboard || suppressImeShow
        if (frame.hidesUnasked) {
            gl.hideSoftKeyboard()
            unaskedRecheck?.cancel()
            unaskedRecheck = scope.launch {
                while (true) {
                    delay(UNASKED_KEYBOARD_RECHECK_MILLIS)
                    if (!holder.hideUnaskedAgain()) return@launch
                    gl.hideSoftKeyboard()
                }
            }
        }
    }

    fun release() {
        cancelGraceCopies()
        dismissal?.cancel()
        imeRestore?.cancel()
        unaskedRecheck?.cancel()
    }
}
