package com.tntmux.terminal.gl

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Magnifier
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.tntmux.terminal.api.KeyboardModel
import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.ProgramReader
import com.tntmux.terminal.api.SnapshotScreen
import com.tntmux.terminal.api.TerminalKeyboard
import com.tntmux.terminal.api.isMaskedEcho
import com.tntmux.terminal.api.isPasswordMaskChar
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_HIDE
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_SHOW
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_TEARDOWN
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import com.tntmux.terminal.termlib.TerminalCursorContext
import com.tntmux.terminal.termlib.TerminalCursorWords
import com.tntmux.terminal.termlib.TerminalDiagnostics
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import com.tntmux.terminal.termlib.TerminalOutputPacing
import com.tntmux.terminal.termlib.TerminalRenderTotals
import com.tntmux.terminal.termlib.layoutIfShaped
import com.tntmux.terminal.termlib.publishAt
import com.tntmux.terminal.termlib.updateKeyboardHandler
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.connectbot.terminal.ImeInputView
import org.connectbot.terminal.ImeShortcutInputMode
import org.connectbot.terminal.KeyboardHandler
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.QueuedTerminal
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint
import org.connectbot.terminal.buildSemanticAnnotatedString
import org.connectbot.terminal.getLastCommandOutput
import org.connectbot.terminal.magnifierOffset

/**
 * A desktop on one GL surface (docs/rendering.md, "The GL desktop"): a background and chrome
 * ([setChrome]) and terminals ([terminal]), drawn by a GL thread on a surface below the window, so
 * the window must leave this view's area clear. The surface fills the view (give it no padding),
 * and its pixels are the view's. Nothing here composes: output frames run nothing on the main
 * thread. Main thread; [release] it when done.
 */
class TerminalGlDesktopView(context: Context) : FrameLayout(context) {
    private val renderer = TerminalGlRenderer.desktop(this) { releaseMagnifier() }
    // ast-grep-ignore: kotlin-test-hook -- the private renderer, whose hooks tests read
    internal val rendererForTesting: TerminalGlRenderer
        get() = renderer

    private val terminals = LinkedHashSet<TerminalGlDesktopTerminal>()
    // How many terminals each emulator has here, and how many of them are active. Each emulator's
    // place in its
    // history stays while it has a terminal here, so a new text size's terminal keeps it.
    private val terminalsOf = java.util.IdentityHashMap<TerminalEmulatorImpl, Int>()
    private val active = java.util.IdentityHashMap<TerminalEmulatorImpl, Int>()
    private val histories = java.util.IdentityHashMap<TerminalEmulatorImpl, TerminalGlHistory>()
    // Each emulator's text selection, kept as its history is.
    private val selections = java.util.IdentityHashMap<TerminalEmulatorImpl, TerminalGlSelection>()
    // Each emulator's key handler and the modifiers it serves, while it has a terminal here. A new
    // text size's terminal
    // keeps the IME's state, and each emulator keeps its pending dead key.
    private val handlers =
        java.util.IdentityHashMap<TerminalEmulatorImpl, Pair<ModifierManager?, KeyboardHandler>>()
    private var lifecycle: Lifecycle? = null
    private val lifecycleObserver = LifecycleEventObserver { _, _ -> lifecycleChanged() }
    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = displayChanged()

            override fun onDisplayChanged(displayId: Int) = displayChanged()

            override fun onDisplayRemoved(displayId: Int) = displayChanged()
        }

    /**
     * The display's refresh rate, which output follows ([TerminalOutputPacing]). Its terminals
     * follow it, and their output limits, through snapshotFlow, which sees a write once Compose's
     * global snapshot manager applies it. The app's Compose views start that manager. Without one,
     * nothing applies the writes, and the terminals miss rate changes.
     */
    internal val displayRate = mutableFloatStateOf(60f)

    /**
     * The desktop's boost while someone touches or types: its terminals' output runs past the
     * battery cap, and its surface asks for 120 Hz. The boost lapses
     * [TerminalFrameRateBoost.HOLD_MS] after the last touch, key, or fling step, which
     * [TerminalFrameRateBoost.markInteraction] marks. It runs while the desktop is attached.
     */
    internal val boost = TerminalFrameRateBoost()
    private var boostScope: CoroutineScope? = null

    // The selection's loupe over the surface, once shown, and whether it shows (refreshed each
    // frame while it does: the
    // platform's copies only as its point moves, and the GL frames land after).
    private var magnifier: Magnifier? = null
    private var magnifying = false
    private val refreshLoupe =
        object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                // magnify shows the loupe only from API 29.
                if (!magnifying || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
                val loupe = magnifier
                if (loupe == null || magnifierSurface() == null) {
                    releaseMagnifier()
                    return
                }
                if (runCatching { loupe.update() }.isFailure) {
                    releaseMagnifier()
                    return
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

    private fun magnifierSurface(): SurfaceView? {
        if (released || !isAttachedToWindow || width <= 0 || height <= 0) return null
        val surface = getChildAt(0) as? SurfaceView ?: return null
        if (
            !surface.isAttachedToWindow ||
                surface.windowToken == null ||
                surface.width <= 0 ||
                surface.height <= 0 ||
                surface.holder.surface?.isValid != true
        ) {
            return null
        }
        return surface
    }

    private fun releaseMagnifier() {
        if (magnifying) {
            magnifying = false
            Choreographer.getInstance().removeFrameCallback(refreshLoupe)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { magnifier?.dismiss() }
        }
        magnifier = null
    }

    /**
     * Shows the selection's loupe over the cell at ([x], [y]) on the surface, placed by the finger
     * at ([fingerX], [fingerY]) as upstream termlib's Compose terminal places its MagnifyingGlass.
     * The loupe is 100 dp across, at 2.5×, 40 dp above the finger, or below it without room, and
     * above [bottom], where views over the surface's bottom begin. The platform's magnifier copies
     * the surface itself (API 29+, with a valid attached surface).
     */
    fun magnify(x: Float, y: Float, fingerX: Float, fingerY: Float, bottom: Int = height) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!x.isFinite() || !y.isFinite() || !fingerX.isFinite() || !fingerY.isFinite()) return
        val surface =
            magnifierSurface()
                ?: run {
                    releaseMagnifier()
                    return
                }
        val px = resources.displayMetrics.density
        val size = MAGNIFIER_DP * px
        val sizePx = size.toInt()
        if (sizePx <= 0) {
            releaseMagnifier()
            return
        }
        val loupe =
            magnifier
                ?: runCatching {
                    Magnifier.Builder(surface)
                        .setSize(sizePx, sizePx)
                        .setInitialZoom(MAGNIFIER_ZOOM)
                        .setCornerRadius(magnifierCornerRadiusPx(px))
                        .build()
                }
                    .getOrElse {
                        releaseMagnifier()
                        return
                    }
                    .also { magnifier = it }
        val at =
            magnifierOffset(
                Offset(fingerX, fingerY),
                size,
                MAGNIFIER_ABOVE_DP * px,
                FINGER_DP * px,
                width,
                bottom,
            )
        if (runCatching { loupe.show(x, y, at.x + size / 2f, at.y + size / 2f) }.isFailure) {
            releaseMagnifier()
            return
        }
        if (!magnifying) {
            magnifying = true
            Choreographer.getInstance().postFrameCallback(refreshLoupe)
        }
    }

    /** Hides the selection's loupe. */
    fun endMagnify() {
        if (!magnifying) return
        magnifying = false
        Choreographer.getInstance().removeFrameCallback(refreshLoupe)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { magnifier?.dismiss() }.onFailure { magnifier = null }
        }
    }

    /** Whether the window's lifecycle is started: terminals publish snapshots only then. */
    internal var started = false
        private set

    internal var windowFocused = false
        private set

    private var released = false
    private val main = Handler(Looper.getMainLooper())
    // The editor that takes keys, hardware and the IME's, for the terminal given them: one 1-pixel
    // ImeInputView for the desktop, focused while a terminal takes keys.
    private var input: ImeInputView? = null
    // Its full editor's connection, the app's keyboard model's (Keyboard suggestions), when the app
    // gives one.
    private var keyboard: TerminalKeyboard? = null
    private var inputTerminal: TerminalGlDesktopTerminal? = null
    // Its program's plugin, which reads its line (docs/program-plugins.md, "Where it plugs in").
    private var inputProgram: ProgramReader? = null
    // The logical pane and backing emulator taking keys, and the handler the editor serves.
    private var inputTarget: Any? = null
    private var inputEmulator: TerminalEmulatorImpl? = null
    private var inputHandler: KeyboardHandler? = null
    // Inside an update the editor settles once at its end, so keys pass between terminals without
    // letting go.
    private var updating = false
    // What the editor last settled for: the logical input target taking keys and whether the
    // keyboard was requested.
    private var applied: Pair<Any?, Boolean>? = null
    // Explicit focus loss (such as a popup menu taking window focus) defers input restarts until
    // focus returns.
    private var windowFocusLost = false
    private var pendingRestart = false
    // Active dynamic no-echo / masked-echo anchor: keeps the editor plain without looping restarts
    // until the cursor row, alternate screen, or line text diverges.
    private var noEcho: NoEchoAnchor? = null
    // Anchored wait deadline across continuous typing on an unchanged or mask-only screen.
    private var unsettled: UnsettledAnchor? = null

    /** The keyboard's own Paste, from its menu; none refuses it. Main thread. */
    var onPasteRequest: (() -> Unit)? = null
        set(value) {
            field = value
            input?.onPasteRequest = keyboardPaste()
        }

    /**
     * The keyboard's own Paste ends its composition first, as other input that bypasses it does;
     * none refuses it.
     */
    private fun keyboardPaste(): (() -> Unit)? = onPasteRequest?.let { paste ->
        {
            endComposition()
            paste()
        }
    }

    /**
     * The keyboard's multi-line or oversized text as a paste, so lines aren't each submitted and
     * large pastes aren't dropped: returns the paste thunk to send, or null when bracketed paste is
     * required (`requireBracketed == true`) and the terminal turned bracketed paste off (so line
     * breaks fall back to Enters). Main thread.
     */
    var onPasteText: ((String, Boolean) -> (() -> Unit)?)? = null

    // The keyboard's paste goes once the keys before it have (termlib sends them from the
    // emulator's queue through the
    // main thread, in order), and returns its view of history to live, as typing does.
    private fun pasteText(text: String, requireBracketed: Boolean): Boolean {
        val emulator = inputEmulator ?: return false
        val paste = onPasteText?.invoke(text, requireBracketed) ?: return false
        // (Its history now, as the key handler's: by the post, a closed tile's may be gone, and
        // isn't to be made again.)
        val history = history(emulator)
        emulator.enqueueCommand {
            main.post {
                paste()
                history.controller.scrollToBottom()
            }
        }
        return true
    }

    // How often the soft keyboard was asked to show.
    // ast-grep-ignore: kotlin-test-hook -- termlib shows only with window focus, which tests lack
    internal var showRequestsForTesting = 0
        private set

    /**
     * After the editor's keys or text reached the terminal taking keys (its own replies aside).
     * Main thread.
     */
    var onTyped: () -> Unit = {}

    // How many key handlers were made.
    // ast-grep-ignore: kotlin-test-hook -- keys show a remade handler only while one holds state
    internal var keyHandlersForTesting = 0
        private set

    // The command its watch of the line last took (for tests, which wait for it rather than for
    // time).
    // ast-grep-ignore: kotlin-test-hook -- the line it reads shows only in the keyboard's editor
    internal var watchedLineForTesting: String? = null
        private set

    // Whether its editor is the full one (for tests, which read it without making a connection).
    // ast-grep-ignore: kotlin-test-hook -- a connection would give the model a fresh editor
    internal val fullEditorForTesting: Boolean
        get() = input?.isComposeModeActive == true

    /**
     * The IME's swipe typing, autocorrect, and suggestions (the app's Keyboard suggestions): the
     * editor is a full editor, whose connection a model from [keyboardModel] drives, sending the
     * IME's composition to the terminal, as Backspaces and text, as it changes. The IME keeps the
     * words it may still replace only while the terminal shows them before its cursor once its
     * output settles. Off, the editor is a password field's. Main thread.
     */
    var imeSuggestions = false
        set(value) {
            if (field == value) return
            field = value
            TerminalDiagnostics.breadcrumb(
                TerminalBreadcrumb.IME_SUGGESTIONS,
                arg0 = if (value) 1 else 0,
            )
            if (!value) clearNoEchoState()
            setComposeMode(fullEditor())
            watchCursorContext()
        }

    // The terminal taking keys, watched for the text before its cursor while the IME composes.
    private var cursorContext: Job? = null

    /**
     * Makes the keyboard model of the full editor (docs/keyboard.md, "Where the code lives"), one
     * for each editor view, whose state goes with it; none leaves termlib's. Before any input.
     */
    var keyboardModel: (() -> KeyboardModel)? = null

    /**
     * Whether the app requests the soft keyboard for the terminal taking keys. The keyboard shows
     * while requested and the terminal takes keys, and hides otherwise. Hardware keys reach the
     * terminal either way.
     */
    var softKeyboard = false
        set(value) {
            if (field == value) return
            field = value
            applySoftKeyboard()
        }

    /**
     * Whether a user-initiated dismissal grace is pending for the soft keyboard. While true,
     * [applySoftKeyboard] suppresses showing the IME so a pane switch or reseed during the grace
     * cannot reopen the keyboard.
     */
    var softKeyboardDismissing = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                suppressedSoftKeyboard = null
                if (softKeyboard) applySoftKeyboard()
            }
        }

    // Tracks the last suppressed-show target so repeated scene updates while dismissing do not
    // flood the breadcrumb ring.
    private var suppressedSoftKeyboard: Pair<Any?, Boolean>? = null

    init {
        // Nothing of the window shows here: the surface below draws it all.
        setWillNotDraw(true)
    }

    /**
     * A new terminal on the desktop showing [emulator]'s output in linear text at [fontPixels].
     * Nothing draws until it is placed.
     */
    fun terminal(emulator: TerminalEmulator, fontPixels: Float): TerminalGlDesktopTerminal {
        check(!released) { "released" }
        val impl = emulator as TerminalEmulatorImpl
        terminalsOf[impl] = (terminalsOf[impl] ?: 0) + 1
        val terminal = TerminalGlDesktopTerminal(this, renderer, impl, fontPixels)
        terminals += terminal
        handlers[impl]?.second?.let { terminal.deadKey(it.pendingDeadChar) }
        if (isAttachedToWindow) terminal.activate(true)
        return terminal
    }

    /** The IME's visibility, as the window's insets report it. */
    fun imeVisible(visible: Boolean) {
        input?.observeImeVisibility(visible)
    }

    /** The desktop's background and chrome from its next frame. */
    fun setChrome(chrome: TerminalGlChrome) = renderer.setChrome(chrome)

    /**
     * Draws everything placed moved and scaled by [preview] (a camera move in progress), from the
     * next frame, until the app places the settled camera and sets [TerminalGlPreview.NONE] in one
     * [update].
     */
    fun setPreview(preview: TerminalGlPreview) = renderer.setPreview(preview)

    /**
     * Runs [block], whose chrome, preview, terminals' places and releases reach the screen in the
     * same frame, so no frame shows a tile's chrome moved without its terminals.
     */
    fun update(block: () -> Unit) {
        if (updating) return block()
        updating = true
        try {
            renderer.batch(block)
            if (isAttachedToWindow && width > 0 && height > 0) renderer.resumePresentation()
        } finally {
            updating = false
            applySoftKeyboard()
        }
    }

    /**
     * Retains the last complete frame while the owner tears down its scene for detach or release.
     */
    fun suspendPresentation() = renderer.suspendPresentation()

    /** Releases every terminal and the surface. */
    fun release() {
        if (released) return
        releaseMagnifier()
        suspendPresentation()
        for (terminal in terminals.toList()) terminal.release()
        released = true
        cursorContext?.cancel()
        endBoost()
        renderer.release()
    }

    /** Its boost goes: no longer marked, no longer counted, and its expiry stops. */
    private fun endBoost() {
        boostScope?.cancel()
        boostScope = null
        TerminalFrameRateBoost.disposed(boost)
    }

    internal fun released(terminal: TerminalGlDesktopTerminal, emulator: TerminalEmulatorImpl) {
        terminals -= terminal
        val left = (terminalsOf[emulator] ?: 1) - 1
        if (left > 0) {
            terminalsOf[emulator] = left
        } else {
            terminalsOf.remove(emulator)
            histories.remove(emulator)
            selections.remove(emulator)
            handlers.remove(emulator)
        }
    }

    /**
     * [terminal] (showing [emulator]) takes keys: the editor's keys and text reach the emulator,
     * with [modifiers] (the app's sticky ones), and typing returns its view of history to live. Its
     * [program] reads its line (a new one reads it again).
     */
    internal fun takeInput(
        terminal: TerminalGlDesktopTerminal,
        emulator: TerminalEmulatorImpl,
        modifiers: ModifierManager?,
        program: ProgramReader?,
        target: Any = emulator,
    ) {
        inputTerminal = terminal
        val sameTarget = target == inputTarget
        if (!sameTarget) clearNoEchoState()
        inputTarget = target
        val reread = program !== inputProgram
        inputProgram = program
        val handler =
            handlers[emulator]?.takeIf { it.first === modifiers }?.second
                ?: handler(emulator, modifiers)
        if (input == null || inputHandler !== handler) {
            val view =
                input
                    ?: ImeInputView(context, handler, onRestartInput = ::restartImeInput).also {
                        view ->
                        view.setOnKeyListener { _, _, event ->
                            // Hardware keys typed while this view holds focus hold the 120 Hz
                            // request.
                            TerminalFrameRateBoost.markInteraction()
                            view.handleRawKeyEvent(event).also {
                                // A hardware key may change the line, and clears the editor
                                // unless
                                // it keeps the key: its line again
                                // once settled.
                                if (event.action == KeyEvent.ACTION_DOWN && imeSuggestions)
                                    keyboard?.awaitLine()
                            }
                        }
                        view.onPasteRequest = keyboardPaste()
                        view.isComposeModeActive = fullEditor(emulator.snapshot.value)
                        keyboard = keyboardModel?.let { makeModel ->
                            // With Keyboard suggestions, a fresh editor holds the command
                            // before
                            // the cursor of the terminal taking keys; input that may change the
                            // line (a shortcut's key, say) has it checked again, even if it
                            // didn't
                            // change.
                            TerminalKeyboard(
                                view,
                                makeModel(),
                                {
                                    inputEmulator
                                        ?.snapshot
                                        ?.value
                                        ?.let { line(it)?.second }
                                        .orEmpty()
                                },
                                { watchCursorContext(afterInput = true) },
                                ::pasteText,
                                ::enterNoEchoMode,
                            )
                        }
                        view.editor = keyboard
                        // An editor needs a size to take the IME; the surface below shows
                        // nothing
                        // of it.
                        addView(view, LayoutParams(1, 1))
                        input = view
                    }
            // (Its emulator first: a new handler restarts the editor, which reads that emulator's
            // line, and is the kind its program needs; a same-pane reseed swaps handlers quietly.)
            if (inputEmulator !== emulator) unsettled = null
            inputEmulator = emulator
            view.updateKeyboardHandler(handler, fullEditor(), sameTarget = sameTarget)
            inputHandler = handler
            watchCursorContext()
        } else if (reread) {
            watchCursorContext()
        }
        applySoftKeyboard()
    }

    /**
     * With [imeSuggestions], a sticky Ctrl or Alt (the extra keys') makes the editor a plain one
     * until its key, so the IME sends that key rather than composing it, as termlib's shortcut
     * input does; then it is a text field's again. Main thread.
     */
    fun syncShortcutInput() {
        input?.syncShortcutInputMode(ImeShortcutInputMode.TYPE_NULL)
    }

    /**
     * With [imeSuggestions], ends the IME's composition after input that bypassed it (an extra key,
     * a macro, a paste, a bound action, the program's mouse), which may have moved the cursor or
     * changed the line: what was composed stays as typed, and the IME starts afresh rather than
     * correcting text no longer there. Its editor takes the line again once the output settles,
     * whether or not the input changed it (empty until then, not the line before the input's echo).
     * An IME holding nothing of its own (at most the terminal's line) isn't restarted, so a held
     * key doesn't restart it at each repeat. Main thread.
     */
    fun endComposition() {
        val view = input?.takeIf { imeSuggestions } ?: return
        val restart = keyboard?.holdsText == true
        view.resetImeBuffer()
        keyboard?.awaitLine()
        if (restart) {
            TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.IME_END_COMPOSITION, arg0 = 1)
            view.onRestartInput(view)
        }
    }

    private fun setComposeMode(fullEditor: Boolean) {
        val view = input ?: return
        if (view.isComposeModeActive == fullEditor) return
        view.isComposeModeActive = fullEditor
        TerminalDiagnostics.breadcrumb(
            TerminalBreadcrumb.IME_EDITOR_MODE,
            arg0 = if (fullEditor) 1 else 0,
        )
    }

    private fun restartImeInput(view: View) {
        if (windowFocusLost) {
            pendingRestart = true
        } else {
            context.getSystemService(InputMethodManager::class.java)?.restartInput(view)
        }
    }

    private fun clearNoEchoState() {
        noEcho = null
        unsettled = null
    }

    private fun enterNoEchoMode() {
        val snapshot = inputEmulator?.snapshot?.value ?: return
        val before = snapshot.beforeCursor()
        val base =
            unsettled?.baseText?.takeIf { isMaskedEcho(before, it) }
                ?: before.trimEnd(::isPasswordMaskChar)
        val fromPluginLine = inputProgram?.input(SnapshotScreen(snapshot)) is ProgramInput.Line
        noEcho = NoEchoAnchor(snapshot.cursorRow, base, snapshot.alternateScreen, fromPluginLine)
        unsettled = null
        setComposeMode(false)
        watchCursorContext()
    }

    private fun isNoEchoActive(snapshot: TerminalSnapshot): Boolean {
        val anchor = noEcho ?: return false
        if (
            snapshot.alternateScreen == anchor.alternateScreen &&
                snapshot.cursorRow == anchor.cursorRow &&
                isMaskedEcho(snapshot.beforeCursor(), anchor.promptBeforeCursor)
        ) {
            return true
        }
        noEcho = null
        return false
    }

    private fun matchesUnsettled(
        anchor: UnsettledAnchor,
        emulator: TerminalEmulatorImpl,
        snapshot: TerminalSnapshot,
    ): Boolean =
        anchor.emulator === emulator &&
            snapshot.cursorRow == anchor.cursorRow &&
            snapshot.alternateScreen == anchor.alternateScreen &&
            (snapshot.sequenceNumber == anchor.seq ||
                isMaskedEcho(snapshot.beforeCursor(), anchor.baseText))

    /**
     * With [imeSuggestions], the text before the cursor of the terminal taking keys, once its
     * output settles: the IME's words are checked against it, and an editor holding only the
     * terminal's line takes its command as it now stands. After input that may change the line
     * ([afterInput], the IME's own included), or while the keyboard still awaits it, checks wait
     * until the line has been unchanged a second, time for a slow link's echo to begin, since a
     * change may show the screen before the input's echo; on a line that keeps changing, until it
     * is quiet after [IME_LINE_LIMIT_MILLIS]. While the screen stays unchanged (or appends only
     * mask characters) on the same row, continuous typing keeps the original one-second deadline so
     * no-echo prompts settle instead of postponing indefinitely.
     */
    private fun watchCursorContext(afterInput: Boolean = false) {
        cursorContext?.cancel()
        cursorContext = null
        val keyboard = keyboard?.takeIf { imeSuggestions } ?: return
        val emulator = inputEmulator ?: return
        val current = emulator.snapshot.value
        val now = SystemClock.uptimeMillis()
        if (afterInput) {
            val anchor = unsettled
            val keepDeadline =
                keyboard.hasUnconfirmedText &&
                    anchor != null &&
                    matchesUnsettled(anchor, emulator, current)
            if (!keepDeadline) {
                unsettled =
                    UnsettledAnchor(
                        emulator = emulator,
                        seq = current.sequenceNumber,
                        cursorRow = current.cursorRow,
                        alternateScreen = current.alternateScreen,
                        baseText = current.beforeCursor().trimEnd(::isPasswordMaskChar),
                        deadlineAt = now + IME_LINE_UNCHANGED_MILLIS,
                    )
            }
        } else if (keyboard.lineSettled) {
            unsettled = null
        }
        cursorContext =
            CoroutineScope(Dispatchers.Main.immediate).launch {
                var settling = afterInput || !keyboard.lineSettled
                val limit = SystemClock.uptimeMillis() + IME_LINE_LIMIT_MILLIS
                emulator.snapshot.map(::line).distinctUntilChanged().collectLatest { line ->
                    setComposeMode(line != null)
                    val (text, command) = line ?: return@collectLatest
                    watchedLineForTesting = command
                    if (settling) {
                        val snapshotNow = emulator.snapshot.value
                        val anchor = unsettled
                        val anchored =
                            anchor != null && matchesUnsettled(anchor, emulator, snapshotNow)
                        val wait =
                            if (anchored) {
                                // Always suspend at least 1 ms so holdSettledLine never re-enters
                                // TerminalLineEditor synchronously from inside awaitLine().
                                (anchor.deadlineAt - SystemClock.uptimeMillis()).coerceAtLeast(1L)
                            } else {
                                unsettled = null
                                minOf(
                                    IME_LINE_UNCHANGED_MILLIS,
                                    maxOf(
                                        IME_CONTEXT_SETTLE_MILLIS,
                                        limit - SystemClock.uptimeMillis(),
                                    ),
                                )
                            }
                        delay(wait)
                        val afterDelay = emulator.snapshot.value
                        val unchangedDuringWait =
                            unsettled?.let { matchesUnsettled(it, emulator, afterDelay) } == true
                        settling = false
                        keyboard.holdSettledLine(text, command, unchangedDuringWait)
                        unsettled = null
                    } else {
                        delay(IME_CONTEXT_SETTLE_MILLIS)
                        keyboard.validate(text, command)
                    }
                }
            }
    }

    // Whether the editor is the full one: with Keyboard suggestions, unless the program of the
    // terminal taking keys, as
    // [snapshot] shows it, edits no text. A change restarts the keyboard, so it restarts only as
    // that changes.
    private fun fullEditor(snapshot: TerminalSnapshot? = inputEmulator?.snapshot?.value) =
        imeSuggestions && (snapshot == null || line(snapshot) != null)

    // Whether [terminal] is the active input terminal and its program plugin confirms structured
    // line input on [snapshot].
    internal fun hasConfirmedInputBox(
        terminal: TerminalGlDesktopTerminal,
        snapshot: TerminalSnapshot,
    ): Boolean =
        inputTerminal === terminal &&
            inputProgram?.input(SnapshotScreen(snapshot)) is ProgramInput.Line

    // The text before [snapshot]'s cursor and the input it ends with: a program plugin's line, else
    // termlib's own reading;
    // none where the plugin says no text is being edited ([ProgramInput.Keys]) or password/no-echo
    // input is active.
    private fun line(snapshot: TerminalSnapshot): Pair<String, String>? {
        val read = inputProgram?.input(SnapshotScreen(snapshot))
        if (read is ProgramInput.Line && noEcho?.fromPluginLine == false) noEcho = null
        if (isNoEchoActive(snapshot)) return null
        return when (read) {
            is ProgramInput.Line -> read.beforeCursor to read.beforeCursor
            ProgramInput.Keys -> null
            else ->
                snapshot.beforeCursor().let { before ->
                    if (snapshot.looksLikePasswordPrompt(before)) null
                    else before to snapshot.inputBeforeCursor(before)
                }
        }
    }

    /**
     * [emulator]'s key handler: its keys and text reach the emulator with [modifiers], typing
     * returns its view of history to live, and its pending dead key shows on each of its terminals.
     */
    private fun handler(
        emulator: TerminalEmulatorImpl,
        modifiers: ModifierManager?,
    ): KeyboardHandler {
        val history = history(emulator)
        val handler =
            KeyboardHandler(
                QueuedTerminal(emulator),
                modifiers,
                onInputProcessed = {
                    history.controller.scrollToBottom()
                    TerminalFrameRateBoost.markInteraction()
                    onTyped()
                },
            )
        // While a selection shows, the arrows, Enter, and Esc act on it.
        handler.selectionController = selection(emulator)
        handler.onPendingDeadCharChanged = { codePoint ->
            for (t in terminals) if (t.emulator === emulator) t.deadKey(codePoint)
        }
        keyHandlersForTesting++
        handlers[emulator] = modifiers to handler
        return handler
    }

    /** [terminal] no longer takes keys. */
    internal fun releaseInput(terminal: TerminalGlDesktopTerminal) {
        if (inputTerminal !== terminal) return
        inputTerminal = null
        applySoftKeyboard()
    }

    /**
     * Hides the soft keyboard now (the desktop is about to be covered or hidden); the request is
     * the app's to end.
     */
    fun hideSoftKeyboard() {
        input?.hideIme()
        applied = null
    }

    /**
     * Gives the editor focus while a terminal takes keys, so hardware keys reach it, with the soft
     * keyboard shown while requested and hidden otherwise. Inside an [update], it runs at the
     * update's end. It acts only when the terminal taking keys or the request changed, so the
     * user's own hide stands until the app ends the request.
     */
    private fun applySoftKeyboard() {
        if (updating) return
        val view = input ?: return
        val taking = inputTerminal != null && !released
        view.imeAllowed = taking && softKeyboard
        val now = inputTarget.takeIf { taking } to softKeyboard
        if (now == applied) {
            // Hardware keys still need the editor focused (after the desktop was hidden and shown
            // again).
            if (taking && !view.hasFocus()) view.requestFocus()
            return
        }
        when {
            taking -> {
                view.requestFocus()
                if (softKeyboard) {
                    if (softKeyboardDismissing) {
                        if (suppressedSoftKeyboard != now) {
                            suppressedSoftKeyboard = now
                            TerminalDiagnostics.breadcrumb(
                                TerminalBreadcrumb.IME_SOFT_KEYBOARD,
                                arg0 = SOFT_KEYBOARD_SHOW,
                                arg1 = 1,
                            )
                        }
                        return
                    }
                    suppressedSoftKeyboard = null
                    applied = now
                    showRequestsForTesting++
                    TerminalDiagnostics.breadcrumb(
                        TerminalBreadcrumb.IME_SOFT_KEYBOARD,
                        arg0 = SOFT_KEYBOARD_SHOW,
                        arg1 = 0,
                    )
                    view.showIme()
                } else {
                    suppressedSoftKeyboard = null
                    applied = now
                    TerminalDiagnostics.breadcrumb(
                        TerminalBreadcrumb.IME_SOFT_KEYBOARD,
                        arg0 = SOFT_KEYBOARD_HIDE,
                        arg1 = if (softKeyboardDismissing) 1 else 0,
                    )
                    view.hideIme()
                }
            }
            else -> {
                suppressedSoftKeyboard = null
                TerminalDiagnostics.breadcrumb(
                    TerminalBreadcrumb.IME_SOFT_KEYBOARD,
                    arg0 = SOFT_KEYBOARD_TEARDOWN,
                )
                // Nobody takes keys, so the editor goes. Its text goes first, so a plain editor's
                // composition isn't
                // flushed as keys when it closes, into a terminal that may be gone (a closed
                // emulator throws).
                view.resetImeBuffer()
                view.hideIme()
                view.clearFocus()
                removeView(view)
                input = null
                keyboard = null
                inputProgram = null
                inputTarget = null
                inputEmulator = null
                inputHandler = null
                applied = null
                pendingRestart = false
                clearNoEchoState()
                watchCursorContext()
            }
        }
    }

    internal fun history(terminal: TerminalEmulatorImpl): TerminalGlHistory =
        histories.getOrPut(terminal) { TerminalGlHistory(terminal.snapshot.value) }

    internal fun selection(terminal: TerminalEmulatorImpl): TerminalGlSelection =
        selections.getOrPut(terminal) { TerminalGlSelection(history(terminal)) }

    /**
     * One more (or one fewer) of [terminal]'s terminals is active; true when it is its first (or
     * last).
     */
    internal fun activated(terminal: TerminalEmulatorImpl, on: Boolean): Boolean {
        val count = (active[terminal] ?: 0) + if (on) 1 else -1
        if (count <= 0) active.remove(terminal) else active[terminal] = count
        return if (on) count == 1 else count <= 0
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycle =
            findViewTreeLifecycleOwner()?.lifecycle?.also { it.addObserver(lifecycleObserver) }
        (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .registerDisplayListener(displayListener, main)
        windowFocused = hasWindowFocus()
        displayChanged()
        lifecycleChanged()
        if (!released) {
            TerminalFrameRateBoost.composed(boost)
            boost.onChanged = renderer::askHighRate
            boostScope =
                CoroutineScope(SupervisorJob() + Dispatchers.Main).also {
                    it.launch { boost.expire() }
                }
        }
        for (terminal in terminals) terminal.activate(true)
    }

    override fun onDetachedFromWindow() {
        releaseMagnifier()
        suspendPresentation()
        for (terminal in terminals) terminal.activate(false)
        endBoost()
        lifecycle?.removeObserver(lifecycleObserver)
        lifecycle = null
        windowFocusLost = false
        pendingRestart = false
        (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .unregisterDisplayListener(displayListener)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        val wasPendingRestart = pendingRestart
        windowFocused = hasWindowFocus
        windowFocusLost = !hasWindowFocus
        if (hasWindowFocus && pendingRestart) {
            pendingRestart = false
            input?.takeIf { it.windowToken != null }?.let { it.onRestartInput(it) }
        }
        TerminalDiagnostics.breadcrumb(
            TerminalBreadcrumb.WINDOW_FOCUS,
            arg0 = if (hasWindowFocus) 1 else 0,
            arg1 = if (wasPendingRestart) 1 else 0,
        )
        for (terminal in terminals) terminal.focusChanged()
    }

    private fun lifecycleChanged() {
        // A window without a lifecycle owner counts as started while attached.
        started = lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) ?: isAttachedToWindow
        for (terminal in terminals) terminal.lifecycleChanged()
    }

    private fun displayChanged() {
        val rate = display?.refreshRate ?: 60f
        displayRate.floatValue = rate
        TerminalRenderTotals.displayRateListener?.invoke(rate)
    }
}

/**
 * A row a terminal shows, as it reads aloud. [text] names its prompt, command, and exit marks, as
 * termlib's AccessibilityOverlay reads them. [output] says whether it holds command output (OSC
 * 133). [stamp] is its line's lastModified, as the overlay keys its lines, and finds the row as
 * output moves it: lines alike can share one, and then the nearest is found.
 */
data class TerminalReadRow(
    val text: String,
    val output: Boolean,
    val stamp: Long,
    val links: List<String> = emptyList(),
)

/**
 * A terminal on a [TerminalGlDesktopView] until [release]: its emulator's output, placed by the
 * desktop ([place]) at the grid it is given ([size]). Main thread.
 */
class TerminalGlDesktopTerminal
internal constructor(
    private val desktop: TerminalGlDesktopView,
    private val renderer: TerminalGlRenderer,
    private val terminal: TerminalEmulatorImpl,
    fontPixels: Float,
) {
    internal val emulator: TerminalEmulatorImpl
        get() = terminal

    private val history = desktop.history(terminal)
    private val slot = TerminalGlRenderer.Slot(terminal, fontPixels, linear = true, history)
    private var scope: CoroutineScope? = null
    private var grid: LongArray? = null
    private var keyboardEnabled = false
    private var active = false

    /** Whether it was released. */
    var released = false
        private set

    /** A cell's width, in the desktop's pixels. */
    val cellWidth: Float
        get() = slot.metrics.cellWidth

    /** Its view of its history, as a termlib [ScrollController]. */
    val scrollController: ScrollController
        get() = history.controller

    /** Its emulator's text selection, captured once so access after release never re-registers. */
    val selection: TerminalGlSelection = desktop.selection(terminal)

    /** Whether a move in its history asks for a frame. */
    internal val historyWatched: Boolean
        get() = history.onMoved != null

    /** Each snapshot it shows: what reads aloud follows these. */
    val shown: Flow<*>
        get() = history.snapshots

    /**
     * Its cursor in its emulator's latest screen, (row, column), while its program shows it (or,
     * when [allowProgramInputBox] is true, while its program plugin confirms structured line
     * input); [published] emits each screen. Main thread.
     */
    fun cursor(allowProgramInputBox: Boolean = false): Pair<Int, Int>? =
        terminal.snapshot.value.let { snapshot ->
            val available =
                snapshot.cursorVisible ||
                    (allowProgramInputBox && desktop.hasConfirmedInputBox(this, snapshot))
            (snapshot.cursorRow to snapshot.cursorCol).takeIf { available }
        }

    val published: Flow<*>
        get() = terminal.snapshot

    private val cursorWords = TerminalCursorWords()
    private var heldCursorContext: Triple<java.util.Locale, Boolean, TerminalCursorContext>? = null
    private val cursorPaint by lazy {
        TerminalTextPaint(android.graphics.Typeface.MONOSPACE, slot.metrics.fontPixels).apply {
            isLinearText = true
            isSubpixelText = true
        }
    }

    /**
     * Latest live-screen word mapped exactly as the renderer shapes it. When [allowProgramInputBox]
     * is true, a hidden hardware cursor is still read if this terminal is taking keys and its
     * program plugin confirms structured line input (`ProgramInput.Line`). Main thread only.
     */
    fun cursorContext(
        locale: java.util.Locale,
        allowProgramInputBox: Boolean = false,
    ): TerminalCursorContext? {
        val snapshot = terminal.snapshot.value
        val requireVisible =
            snapshot.cursorVisible ||
                !allowProgramInputBox ||
                !desktop.hasConfirmedInputBox(this, snapshot)
        heldCursorContext?.let {
            if (
                it.first == locale &&
                    it.second == requireVisible &&
                    it.third.sequence == snapshot.sequenceNumber
            )
                return it.third
        }
        val state = TerminalScreenState(snapshot)
        return cursorWords
            .read(snapshot, locale, requireVisible = requireVisible) { row ->
                cursorPaint.layoutIfShaped(state, row, cellWidth)
            }
            .also {
                heldCursorContext = it?.let { context -> Triple(locale, requireVisible, context) }
            }
    }

    /**
     * Its rows as they read aloud, top to bottom (AccessibilityOverlay's lines; docs/rendering.md,
     * "UI-thread rules"): each one's text and whether it holds a prompt or command output (OSC
     * 133). Main thread.
     */
    fun readRows(): List<TerminalReadRow> =
        history
            .showing()
            .let { (snapshot, position) -> history.rows(snapshot, position) }
            .map {
                // (termlib's annotating can throw on a row of wide characters, whose text is
                // shorter than its cells: the text then.)
                val text =
                    if (it.semanticSegments.all { s -> s.semanticType == SemanticType.DEFAULT })
                        it.text
                    else runCatching { buildSemanticAnnotatedString(it).text }.getOrDefault(it.text)
                TerminalReadRow(
                    text.trimEnd('\u0000', ' '),
                    it.getSegmentsOfType(SemanticType.COMMAND_OUTPUT).isNotEmpty(),
                    it.lastModified,
                    it.links(),
                )
            }

    /** The URL of the link (OSC 8) at [column] of the [row] it shows, if any. Main thread. */
    fun linkAt(row: Int, column: Int): String? {
        val (snapshot, position) = history.showing()
        val line = history.rows(snapshot, position).getOrNull(row) ?: return null
        return line.semanticSegments
            .firstOrNull { it.semanticType == SemanticType.HYPERLINK && it.contains(column) }
            ?.metadata
    }

    /**
     * The text of the line stamped [stamp] that showed at [row] (Copy Line's, as the overlay copies
     * it), or null once gone.
     */
    fun lineText(row: Int, stamp: Long): String? {
        val (snapshot, position) = history.showing()
        return terminalLine(snapshot, position, row, stamp)?.let {
            snapshot.lineAt(it).text.trimEnd('\u0000', ' ')
        }
    }

    /**
     * The links (OSC 8) of the line stamped [stamp] that showed at [row], left to right, or none
     * once it's gone.
     */
    fun lineLinks(row: Int, stamp: Long): List<String> {
        val (snapshot, position) = history.showing()
        return terminalLine(snapshot, position, row, stamp)
            ?.let { snapshot.lineAt(it).links() }
            .orEmpty()
    }

    /**
     * The latest finished command's output in its history and screen (Read Last Output), if any.
     * Main thread.
     */
    fun lastOutput(): String? =
        history.showing().first.let { getLastCommandOutput(it.scrollback + it.lines) }

    /**
     * Brings the next ([forward]) or previous prompt, or command [output], from the line stamped
     * [stamp] that showed at [row] into view, moving its history when it lies outside
     * (AccessibilityOverlay's jumps): the row it shows on then and its line's stamp, or null with
     * none (or with that line gone). Main thread.
     */
    fun jump(row: Int, stamp: Long, forward: Boolean, output: Boolean = false): Pair<Int, Long>? {
        val (snapshot, position) = history.showing()
        val from = terminalLine(snapshot, position, row, stamp) ?: return null
        val (next, shown) =
            terminalJump(
                snapshot,
                position,
                from,
                forward,
                if (output) SemanticType.COMMAND_OUTPUT else SemanticType.PROMPT,
            ) ?: return null
        scrollController.scrollBy(next - position)
        return shown to history.rows(snapshot, next)[shown].lastModified
    }

    /**
     * Its screen's last [count] lines, which the focused terminal's live region announces. Main
     * thread.
     */
    fun lastLines(count: Int = 3): String =
        history.showing().first.lines.takeLast(count).joinToString("\n") {
            it.text.trimEnd('\u0000', ' ')
        }

    init {
        renderer.add(slot)
        val cellWidth = ceil(slot.metrics.cellWidth).toInt().coerceAtLeast(1)
        val cellHeight = slot.metrics.cellHeight.toInt().coerceAtLeast(1)
        terminal.commands.execute { terminal.setCellPixelSize(cellWidth, cellHeight) }
    }

    /**
     * Sizes its emulator to [rows] by [columns], as a pane's tmux grid, its pixels as many whole
     * cells.
     */
    fun size(rows: Int, columns: Int) {
        if (released) return
        val widthPixels = ceil(columns * slot.metrics.cellWidth).toInt().coerceAtLeast(1)
        val heightPixels = ceil(rows * slot.metrics.cellHeight).toInt().coerceAtLeast(1)
        val next =
            longArrayOf(
                rows.toLong(),
                columns.toLong(),
                widthPixels.toLong(),
                heightPixels.toLong(),
            )
        if (next.contentEquals(grid)) return
        grid = next
        terminal.commands.execute {
            val d = terminal.dimensions
            if (
                d.rows != rows ||
                    d.columns != columns ||
                    d.widthPixels != widthPixels ||
                    d.heightPixels != heightPixels
            ) {
                terminal.resize(rows, columns, widthPixels, heightPixels)
            }
        }
    }

    /**
     * Its grid's top-left corner at ([x], [y]) on the desktop, drawn only within ([left], [top],
     * [right], [bottom]), in [layer] on [background].
     */
    fun place(
        x: Float,
        y: Float,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        layer: Float,
        background: Int = BLACK,
    ) {
        if (released) return
        renderer.place(
            slot,
            x,
            y,
            1f,
            left.toFloat(),
            top.toFloat(),
            right.toFloat(),
            bottom.toFloat(),
            layer,
            background,
        )
    }

    /**
     * Whether it takes keys: hardware keys and the IME's text reach its emulator, with [modifiers]
     * (the app's sticky ones), and its cursor blinks while the window has focus. One terminal on a
     * desktop takes keys at a time; the latest given them.
     *
     * Its [program]'s plugin reads the input before its cursor while it takes keys, and arrives
     * with them, so no terminal is read with another's plugin (docs/program-plugins.md, "Where it
     * plugs in"). A [ProgramInput.Line] is what the keyboard's editor holds and is checked against.
     * [ProgramInput.Keys] gives the plain-keys editor with Keyboard suggestions while the program
     * edits no text, and the keyboard restarts only as that changes. None, or
     * [ProgramInput.Generic], leaves termlib's own reading. [target] identifies the logical pane
     * taking keys so a same-pane emulator reseed keeps the keyboard session instead of restarting
     * or reopening the IME.
     */
    fun keyboard(
        enabled: Boolean,
        modifiers: ModifierManager? = null,
        program: ProgramReader? = null,
        target: Any = terminal,
    ) {
        if (released) return
        if (enabled) desktop.takeInput(this, terminal, modifiers, program, target)
        else desktop.releaseInput(this)
        if (keyboardEnabled == enabled) return
        keyboardEnabled = enabled
        focusChanged()
    }

    /**
     * A dead key [codePoint] pending in its emulator's keys (0 for none), drawn over its cursor's
     * cell.
     */
    internal fun deadKey(codePoint: Int) {
        if (!released) renderer.deadKey(slot, codePoint)
    }

    /** Takes it off the desktop. */
    fun release() {
        if (released) return
        desktop.releaseInput(this)
        activate(false)
        released = true
        renderer.remove(slot)
        desktop.released(this, terminal)
    }

    /** While its desktop is in a window, it publishes snapshots at the display's pace. */
    internal fun activate(on: Boolean) {
        if (released || active == on) return
        active = on
        if (on) {
            if (desktop.activated(terminal, true)) {
                TerminalRenderTotals.composed(terminal)
                terminal.setDisplayActive(true)
            }
            lifecycleChanged()
            scope =
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
                    it.launch {
                        snapshotFlow {
                            val display = desktop.displayRate.floatValue
                            display to
                                TerminalOutputPacing.outputRate(
                                    display,
                                    desktop.boost.boosted,
                                    terminal.outputLimit.value,
                                )
                        }
                            .collect { (display, rate) -> terminal.publishAt(rate, display) }
                    }
                }
        } else {
            scope?.cancel()
            scope = null
            if (desktop.activated(terminal, false)) {
                TerminalRenderTotals.disposed(terminal)
                terminal.setDisplayActive(false)
            }
        }
    }

    internal fun lifecycleChanged() {
        if (!active) return
        terminal.setDisplayLifecycleActive(desktop.started)
        focusChanged()
    }

    internal fun focusChanged() {
        if (released) return
        renderer.cursorFocus(
            slot,
            keyboardEnabled,
            desktop.windowFocused,
            desktop.started && active,
        )
    }

    private companion object {
        const val BLACK = 0xFF000000.toInt()
    }
}

// The selection's loupe, as upstream termlib's Compose terminal sizes and places its
// MagnifyingGlass
// (MAGNIFIER_SIZE_DP, MAGNIFIER_SCALE, MAGNIFIER_VERTICAL_OFFSET in Terminal.kt).
private const val MAGNIFIER_DP = 100f
private const val MAGNIFIER_CORNER_RADIUS_DP = 16f
private const val MAGNIFIER_ZOOM = 2.5f
private const val MAGNIFIER_ABOVE_DP = 40f

/** Corner radius in pixels for the rounded-rectangle selection magnifier. */
internal fun magnifierCornerRadiusPx(density: Float): Float = MAGNIFIER_CORNER_RADIUS_DP * density

// A finger's height, below which the loupe goes without room above (FINGER_HEIGHT_DP).
private const val FINGER_DP = 50f
// How long a terminal's output settles before the IME's context is checked against it
// (IME_CONTEXT_SETTLE_DELAY_MS).
private const val IME_CONTEXT_SETTLE_MILLIS = 300L
// How long a line input may change waits for its echo before the IME's editor takes it again
// unchanged.
private const val IME_LINE_UNCHANGED_MILLIS = 1_000L
// After input, how long a line that keeps changing holds the IME's checks off: its echo has begun
// by then.
private const val IME_LINE_LIMIT_MILLIS = 3_000L

// A line's links' URLs (OSC 8), left to right, each once.
private fun TerminalLine.links(): List<String> =
    semanticSegments
        .filter { it.semanticType == SemanticType.HYPERLINK }
        .sortedBy { it.startCol }
        .mapNotNull { it.metadata }
        .distinct()

/**
 * The text of the cursor's soft-wrapped logical line before the cursor, as the IME's context is
 * checked against it (upstream termlib's textBeforeCursor, in Terminal.kt, a file this build leaves
 * out).
 */
internal fun TerminalSnapshot.beforeCursor(): String {
    val cursorLine = lines.getOrNull(cursorRow) ?: return ""
    val firstRow = lineStart()
    return buildString {
        for (row in firstRow until cursorRow) append(lines[row].text)
        append(cursorLine.cells.text(0, cursorCol.coerceIn(0, cursorLine.cells.size)))
    }
}

// The first row of the cursor's soft-wrapped logical line.
private fun TerminalSnapshot.lineStart(): Int {
    var firstRow = cursorRow
    while (firstRow > 0 && lines[firstRow - 1].softWrapped) firstRow--
    return firstRow
}

/**
 * The command in [text], the cursor's line before it ([beforeCursor]): what follows the shell's
 * prompt, as the IME's editor holds it, so the IME's cursor and its delete gesture never reach the
 * prompt (whose deletion the shell won't take, so edits there would come out garbled). The prompt
 * ends where OSC 133 marked the command's start on the line. Else a unique generic prompt marker on
 * the first soft-wrapped row identifies the input start. Ambiguous markers or a missing start keep
 * the cursor-row fallback: earlier rows may contain unterminated output or a prompt. Hard row
 * breaks are never joined, including program-controlled TUI wrapping.
 */
internal fun TerminalSnapshot.inputBeforeCursor(text: String): String {
    val cursorLine = lines.getOrNull(cursorRow) ?: return text
    val firstRow = lineStart()
    for (row in cursorRow downTo firstRow) {
        val cells = lines[row].cells
        val start =
            lines[row].semanticSegments.lastOrNull {
                it.semanticType == SemanticType.COMMAND_INPUT &&
                    it.startCol <= (if (row == cursorRow) cursorCol else cells.size)
            } ?: continue
        val offset =
            (firstRow until row).sumOf { lines[it].text.length } +
                cells.text(0, start.startCol.coerceAtMost(cells.size)).length
        return text.substring(offset.coerceAtMost(text.length))
    }
    // A soft wrap changes only presentation. Keep the input before the cursor intact when its start
    // is identifiable. Requiring a unique marker also rejects unterminated output followed by a
    // second prompt (`out% ...host% `).
    if (firstRow < cursorRow) {
        val starts = PROMPT_MARKERS.flatMap { marker ->
            text.indices.filter { text.startsWith(marker, it) }.map { it to marker.length }
        }
        val start = starts.singleOrNull()
        if (start != null && start.first < lines[firstRow].text.length)
            return text.substring(start.first + start.second)
    }
    val row =
        text.takeLast(cursorLine.cells.text(0, cursorCol.coerceIn(0, cursorLine.cells.size)).length)
    val marker =
        PROMPT_MARKERS.mapNotNull { marker ->
                row.indexOf(marker).takeIf { it >= 0 }?.plus(marker.length)
            }
            .minOrNull()
    return marker?.let(row::substring) ?: row
}

// The ends of common prompts: sh's and bash's, root's, zsh's, fish's, Python's and Claude Code's,
// and starship's.
private val PROMPT_MARKERS = listOf("$ ", "# ", "% ", "> ", "\u276f ")

private val PASSWORD_PROMPT_CUE =
    Regex("""\b(password|passphrase|passcode|pin)\b""", RegexOption.IGNORE_CASE)

private data class NoEchoAnchor(
    val cursorRow: Int,
    val promptBeforeCursor: String,
    val alternateScreen: Boolean,
    val fromPluginLine: Boolean,
)

private data class UnsettledAnchor(
    val emulator: TerminalEmulatorImpl,
    val seq: Long,
    val cursorRow: Int,
    val alternateScreen: Boolean,
    val baseText: String,
    val deadlineAt: Long,
)

/**
 * Whether [beforeCursor] on the primary screen looks like a generic password prompt (ending in `:`
 * plus optional whitespace or mask characters, containing a password cue word, having only blank
 * cells after the cursor, and carrying neither an OSC 133 `COMMAND_INPUT` segment nor a shell
 * prompt marker).
 */
internal fun TerminalSnapshot.looksLikePasswordPrompt(beforeCursor: String): Boolean {
    if (alternateScreen) return false
    val cursorLine = lines.getOrNull(cursorRow) ?: return false
    var end = beforeCursor.length
    while (end > 0) {
        val ch = beforeCursor[end - 1]
        if (ch == ' ' || ch == '\t' || isPasswordMaskChar(ch)) end-- else break
    }
    if (end == 0 || beforeCursor[end - 1] != ':') return false
    val afterCursor =
        cursorLine.cells.text(cursorCol.coerceIn(0, cursorLine.cells.size), cursorLine.cells.size)
    if (afterCursor.isNotBlank()) return false
    val firstRow = lineStart()
    for (row in cursorRow downTo firstRow) {
        val cells = lines[row].cells
        val limit = if (row == cursorRow) cursorCol else cells.size
        if (
            lines[row].semanticSegments.any {
                it.semanticType == SemanticType.COMMAND_INPUT && it.startCol <= limit
            }
        )
            return false
    }
    if (PROMPT_MARKERS.any { beforeCursor.contains(it) }) return false
    return PASSWORD_PROMPT_CUE.containsMatchIn(beforeCursor.subSequence(0, end))
}
