package com.tntmux.feature.desktop

import android.view.KeyEvent
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.isModifierKey
import com.tntmux.core.ui.shortcutModifiers
import com.tntmux.core.workspace.FORWARD_ACTIONS
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.navigationRequest
import com.tntmux.core.workspace.nextTile
import com.tntmux.core.workspace.nextWindow
import com.tntmux.core.workspace.shortcutAction
import kotlinx.coroutines.Deferred

/** Runs hardware shortcuts, prefix chords, and actions bound to the extra-keys row or palette. */
internal class DesktopBindings(
    private val owner: WorkspaceCommands,
    private val holder: DesktopStateHolder,
    private val menus: DesktopMenus,
    private val drawer: DesktopDrawerHost,
    private val layout: () -> DesktopLayout?,
    private val paste: (String, TerminalController) -> Unit,
    private val endComposition: () -> Unit,
    private val schedule: () -> Unit,
) {
    private val popups
        get() = menus.popups

    private var windowStep: Deferred<Boolean>? = null

    /**
     * Handles a hardware keyboard's shortcut, which the activity passes on before any view takes
     * the key. The press runs its bound action once, and its repeats and release go nowhere. A key
     * that isn't a shortcut may be part of a prefix chord ([prefixChord]). Shortcuts work only
     * while the desktop shows and no panel covers it. Returns whether the desktop took the key.
     */
    fun shortcut(event: KeyEvent, shown: Boolean): Boolean {
        if (!shown || popups.covering) return disarmPrefix()
        val modifiers = shortcutModifiers(event.metaState)
        val action =
            owner.settings.state.value.preferences.shortcutAction(event.keyCode, modifiers)
                ?: return prefixChord(event, modifiers)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) runAction(action)
        return true
    }

    private fun disarmPrefix(): Boolean {
        holder.disarmPrefix()
        return false
    }

    /**
     * Handles tmux's prefix chords on a hardware keyboard. Ctrl+B arms the prefix, and the next
     * press runs the app's version of tmux's default binding for its character ([prefixCommand]).
     * Any other key, or one with Ctrl, Alt, or Meta, is dropped, as tmux drops an unbound key.
     * Ctrl+B again reaches the terminal, as tmux's send-prefix sends it. Modifiers and system keys
     * such as Back and volume keep the prefix armed, and releases pass through. The prefix works
     * only on the tile it was armed on, while that tile takes keys: focus moving, any bound action,
     * a covering panel, or the desktop hiding disarms it.
     */
    private fun prefixChord(event: KeyEvent, modifiers: Int): Boolean {
        if (event.isSystem || event.action != KeyEvent.ACTION_DOWN || isModifierKey(event.keyCode))
            return false
        return when (holder.prefixKey(isPrefix(event.keyCode, modifiers))) {
            PrefixKey.PASS -> false
            PrefixKey.ARM -> true
            PrefixKey.COMMAND -> {
                prefixCommand(event.unicodeChar, modifiers)?.let(paletteCommand(owner, popups))
                true
            }
        }
    }

    /**
     * Runs a bound action, from an extra key, a hardware shortcut, the palette, or a prefix chord,
     * on the focused tile, its session, or the desktop. tmux's actions are the next and previous
     * window (or focusing the tile that shows it), split, zoom, and a new window in a new tile. The
     * app's are the next and previous tile (fullscreen's swipe while fullscreen), fullscreen, the
     * soft keyboard, the command palette, clipboard paste, and clearing tile focus.
     */
    fun runAction(action: BindingAction) {
        // Any action, whether a shortcut's, an extra key's, the palette's, or a chord's own, ends a
        // pending prefix
        // chord and the keyboard's composition (Keyboard suggestions).
        holder.disarmPrefix()
        endComposition()
        val saved = owner.state.value.takeUnless { it.exiting }?.saved ?: return
        menus.clearError()
        val tile = saved.tiles.firstOrNull { it.id == saved.focusedTileId }
        val controller = tile?.let { owner.controller(it.id) }
        val direction = if (action in FORWARD_ACTIONS) 1 else -1
        when (action) {
            BindingAction.NEXT_WINDOW,
            BindingAction.PREVIOUS_WINDOW ->
                controller
                    ?.takeIf { windowSwitchable(tile.id, it) }
                    ?.let { c ->
                        nextWindow(
                                c.windows.value.map { it.id },
                                c.binding.value?.windowId,
                                direction,
                            )
                            ?.let { windowStep = owner.switchWindow(tile.id, it) }
                    }
            BindingAction.SPLIT_BESIDE,
            BindingAction.SPLIT_BELOW -> controller?.splitPane(action == BindingAction.SPLIT_BESIDE)
            BindingAction.ZOOM_PANE -> controller?.zoomPane()
            BindingAction.NEW_WINDOW -> tile?.let(menus::newWindow)
            // A tile off the desktop comes into view as Locate brings it, and focus raises a
            // covered one.
            BindingAction.NEXT_TILE,
            BindingAction.PREVIOUS_TILE ->
                if (saved.fullscreenTileId != null)
                    saved.navigationRequest(NavigationKind.TILE, direction)?.let {
                        drawer.navigate(it)
                    }
                else
                    saved.nextTile(direction)?.let { id ->
                        if (onDesktop(id)) owner.focus(id) else drawer.locate(id)
                    }
            BindingAction.FULLSCREEN ->
                tile?.let {
                    owner.fullscreen(it.id.takeUnless { id -> id == saved.fullscreenTileId })
                }
            BindingAction.KEYBOARD -> drawer.toggleKeyboard()
            BindingAction.PALETTE -> popups.palette = true
            BindingAction.PASTE -> controller?.let { paste(tile.id, it) }
            BindingAction.CLEAR_FOCUS -> tile?.let { owner.clearFocus() }
        }
        schedule()
    }

    /**
     * Whether a bound window step may switch [tileId]'s window now: its controller would take one
     * (live and shown, with no switch, edit, or update under way), no earlier step is still going,
     * and the tile takes keys, so nothing covers it. Unlike the row's key, a shortcut can come at
     * any time, and a refused step would show an error.
     */
    private fun windowSwitchable(tileId: String, controller: TerminalController) =
        controller.canSelectWindow() &&
            windowStep?.isActive != true &&
            holder.keyboardTarget == tileId

    /** Whether [tileId] shows at least partly on the desktop as last laid out, covered or not. */
    private fun onDesktop(tileId: String) =
        layout()?.let { shown ->
            shown.tiles.any {
                it.tile.id == tileId &&
                    intersect(it.rect, PixelRect(0, 0, shown.width, shown.height)) != null
            }
        } == true
}
