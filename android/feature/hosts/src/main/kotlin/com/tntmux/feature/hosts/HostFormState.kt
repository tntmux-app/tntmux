package com.tntmux.feature.hosts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.HostValidator
import com.tntmux.core.ui.UiMessage

/**
 * A host draft as the host list keeps it while another route covers it or the activity is
 * recreated: every field but the password, which never leaves the password store. A restored draft
 * asks for it again. No draft (the editor closed) saves as an empty list, never null:
 * `rememberSaveable` saves nothing for a null, and the closed editor would open again.
 */
internal val HostDraftSaver: Saver<HostDraft?, Any> =
    Saver(
        save = { draft ->
            draft?.run {
                arrayListOf(
                    id,
                    displayName,
                    address,
                    port,
                    user,
                    authFlavor.name,
                    favorite,
                    passwordSaved,
                    barColor,
                    keyId,
                )
            } ?: arrayListOf<Any?>()
        },
        restore = { saved ->
            (saved as? List<*>)
                ?.takeIf { it.size == 10 }
                ?.let { fields ->
                    // A sign-in this build doesn't have closes the editor, as a draft of another
                    // shape does, or with
                    // fields of other types (an earlier build's draft had its identity file where
                    // this one's favorite is).
                    AuthFlavor.entries
                        .firstOrNull { it.name == fields[5] }
                        ?.let { flavor ->
                            try {
                                HostDraft(
                                    id = fields[0] as String?,
                                    displayName = fields[1] as String,
                                    address = fields[2] as String,
                                    port = fields[3] as String,
                                    user = fields[4] as String,
                                    authFlavor = flavor,
                                    favorite = fields[6] as Boolean,
                                    passwordSaved = fields[7] as Boolean,
                                    barColor = fields[8] as String,
                                    keyId = fields[9] as String?,
                                )
                            } catch (_: ClassCastException) {
                                null
                            }
                        }
                }
        },
    )

/** An open editor's form, saved as its draft is (no password); errors and progress start afresh. */
internal val HostFormStateSaver: Saver<HostFormState, Any> =
    Saver(
        save = { form -> with(HostDraftSaver) { save(form.draft) } },
        restore = { saved -> HostDraftSaver.restore(saved)?.let(::HostFormState) },
    )

/** A fresh form for [initial], built outside composition so it adds no memoized lambda there. */
internal fun newHostForm(initial: HostDraft): () -> HostFormState = { HostFormState(initial) }

/** Form decisions are independent of Android windows, IME, and frame scheduling. */
internal class HostFormState(initial: HostDraft) {
    var draft by mutableStateOf(initial)
    var errors by mutableStateOf<Map<HostField, String>>(emptyMap())
        private set

    var saveError by mutableStateOf<UiMessage?>(null)
        private set

    var saving by mutableStateOf(false)
        private set

    var confirmingDelete by mutableStateOf(false)
    /**
     * Whether the SSH password shows what was typed: the form's own, so it masks again for each
     * host it opens.
     */
    val passwordShown = mutableStateOf(false)

    /** Saves the draft unless it's invalid, or an SSH-key host without one of [importedKeys]. */
    suspend fun save(
        onSave: suspend (HostDraft) -> SaveResult,
        onDismiss: () -> Unit,
        importedKeys: Set<String> = emptySet(),
    ) {
        if (saving) return
        val validation = HostValidator.validate(draft)
        val keyProblem = HostValidator.keyProblem(draft, importedKeys)
        if (!validation.isValid || keyProblem != null) {
            errors = validation.errors + listOfNotNull(keyProblem?.let { HostField.SSH_KEY to it })
            saveError = null
            return
        }
        saving = true
        saveError = null
        try {
            when (val result = onSave(draft)) {
                SaveResult.Saved -> onDismiss()
                is SaveResult.Failed -> {
                    errors = result.fieldErrors
                    saveError = result.message
                }
            }
        } finally {
            saving = false
        }
    }

    suspend fun delete(onDelete: suspend () -> SaveResult, onDismiss: () -> Unit) {
        if (saving || !confirmingDelete) return
        saving = true
        saveError = null
        try {
            when (val result = onDelete()) {
                SaveResult.Saved -> onDismiss()
                is SaveResult.Failed -> saveError = result.message
            }
        } finally {
            confirmingDelete = false
            saving = false
        }
    }
}

internal class TokenFormState {
    var token by mutableStateOf("")
    var saveError by mutableStateOf<UiMessage?>(null)
        private set

    var saving by mutableStateOf(false)
        private set

    val canSave: Boolean
        get() = token.isNotBlank() && !saving

    suspend fun save(onSave: suspend (String) -> SaveResult, onDismiss: () -> Unit) {
        if (!canSave) return
        update({ onSave(token) }, onDismiss)
    }

    suspend fun clear(onClear: suspend () -> SaveResult, onDismiss: () -> Unit) {
        if (saving) return
        update(onClear, onDismiss)
    }

    private suspend fun update(action: suspend () -> SaveResult, onDismiss: () -> Unit) {
        saving = true
        saveError = null
        try {
            when (val result = action()) {
                SaveResult.Saved -> onDismiss()
                is SaveResult.Failed -> saveError = result.message
            }
        } finally {
            saving = false
        }
    }
}
