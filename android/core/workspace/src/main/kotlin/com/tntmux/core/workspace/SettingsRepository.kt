package com.tntmux.core.workspace

import com.tntmux.core.model.SavedPreferences
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's preferences, which Settings edits and the desktop reads. Writes pass the workspace's
 * own gate: each waits behind the workspace's other writes, fails until the workspace has loaded
 * and during Exit, and reports its error as the workspace's.
 */
interface SettingsRepository {
    val state: StateFlow<SettingsState>

    /**
     * Saves [transform] of the newest saved preferences, with their frame rates kept in range, and
     * completes with whether it saved before any Exit began. A write that fails shows its error in
     * [SettingsState.error].
     */
    fun update(transform: (SavedPreferences) -> SavedPreferences): Deferred<Boolean>
}

data class SettingsState(
    /** The saved preferences once the workspace has loaded them, and the defaults until then. */
    val preferences: SavedPreferences = SavedPreferences(),
    /** Whether the workspace has loaded, and with it the saved preferences. */
    val loaded: Boolean = false,
    /** Whether a write can save now: the workspace has loaded and isn't exiting. */
    val editable: Boolean = false,
    /** The workspace's error, which a failed write reports too. */
    val error: String? = null,
)
