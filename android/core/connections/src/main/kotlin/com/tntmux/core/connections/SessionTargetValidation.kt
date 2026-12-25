package com.tntmux.core.connections

import com.tntmux.core.model.MAX_SAVED_NAME
import com.tntmux.core.model.text.isDisplaySafe

/** Mirrors the core's checks with actionable text; tmux would rewrite ':'/'.' in session names. */
fun targetNameProblem(name: String, session: Boolean, existing: Collection<String>): String? =
    when {
        name.trim() != name -> "Remove leading or trailing spaces."
        session && name.isEmpty() -> "Enter a session name."
        name.length > MAX_SAVED_NAME -> "Use at most $MAX_SAVED_NAME characters."
        !name.isDisplaySafe() -> "Use printable characters only."
        name.endsWith(';') -> "Names cannot end with ;"
        session && (':' in name || '.' in name) -> "Session names cannot contain : or ."
        session && name in existing -> "A session with that name already exists."
        else -> null
    }
