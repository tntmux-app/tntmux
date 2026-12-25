package com.tntmux.core.workspace

import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.ExtraKeyItem
import com.tntmux.core.model.SavedPreferences

/** The saved row's keys, its macros among them. */
fun SavedPreferences.rowKeys(): List<ExtraKeyItem> =
    ExtraKeyCatalog.resolve(extraKeys, extraKeyMacros)
