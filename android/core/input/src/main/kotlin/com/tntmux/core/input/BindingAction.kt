package com.tntmux.core.input

/**
 * What a key can be bound to (`docs/behavior/extra-keys-and-commands.md#shortcuts-and-bindings`):
 * tmux's window, split, and zoom commands on the focused tile, and the app's tile, fullscreen,
 * keyboard, palette, paste, and focus controls. A key of the extra-keys row runs one, as can a
 * hardware shortcut. [id] is persisted and never changes once shipped.
 */
enum class BindingAction(
    override val id: String,
    override val label: String,
) : ExtraKeyItem {
    NEXT_WINDOW("next_window", "Win ›"),
    PREVIOUS_WINDOW("prev_window", "‹ Win"),
    SPLIT_BESIDE("split_beside", "Split │"),
    SPLIT_BELOW("split_below", "Split ─"),
    ZOOM_PANE("zoom_pane", "Zoom"),
    NEW_WINDOW("new_window", "+ Win"),
    NEXT_TILE("next_tile", "Tile ›"),
    PREVIOUS_TILE("prev_tile", "‹ Tile"),
    FULLSCREEN("fullscreen", "Full"),
    KEYBOARD("keyboard", "⌨"),
    PALETTE("palette", "Cmds"),
    PASTE("paste", "Paste"),
    CLEAR_FOCUS("clear_focus", "Unfocus");

    override val group: ExtraKeyGroup
        get() = ExtraKeyGroup.ACTIONS
}
