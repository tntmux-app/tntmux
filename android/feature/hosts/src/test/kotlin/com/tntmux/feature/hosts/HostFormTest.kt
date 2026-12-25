package com.tntmux.feature.hosts

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.HostValidator
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.barHex
import com.tntmux.core.model.connectionOnly
import com.tntmux.core.model.hasSameConnectionSettings
import com.tntmux.core.model.toDraft
import com.tntmux.core.testing.host
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostFormTest {
    private val draft = HostDraft(displayName = "Alpha", address = "alpha.tail", user = "tim")

    @Test
    fun validationKeepsTheExactDraftAndNeverWritesOrDismisses() = runTest {
        val invalid = draft.copy(address = "", port = "0", user = "")
        val form = HostFormState(invalid)
        form.save({ error("Invalid form was submitted") }, { error("Invalid form was dismissed") })
        assertEquals(HostValidator.validate(invalid).errors, form.errors)
        assertTrue(
            form.errors.keys.containsAll(listOf(HostField.ADDRESS, HostField.PORT, HostField.USER)),
        )
        assertEquals(invalid, form.draft)
        assertFalse(form.saving)
        assertNull(form.saveError)
        // An SSH-key host is saved only with one of the app's keys, and that problem joins the
        // draft's own.
        val keyHost = draft.copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-1")
        val keyForm = HostFormState(keyHost)
        keyForm.save(
            { error("A host whose key is gone was submitted") },
            { error("A host whose key is gone was dismissed") },
        )
        assertEquals(
            mapOf(HostField.SSH_KEY to "This host's key is gone. Choose or import another."),
            keyForm.errors,
        )
        keyForm.draft = keyHost.copy(user = "", keyId = null)
        keyForm.save(
            { error("An invalid keyless host was submitted") },
            { error("An invalid keyless host was dismissed") },
            setOf("key-1"),
        )
        assertEquals(
            HostValidator.validate(keyForm.draft).errors +
                (HostField.SSH_KEY to "Choose or import an SSH key"),
            keyForm.errors,
        )
        keyForm.draft = keyHost
        val writes = mutableListOf<HostDraft>()
        var dismissals = 0
        keyForm.save(
            {
                writes += it
                SaveResult.Saved
            },
            { dismissals++ },
            setOf("key-1"),
        )
        assertEquals(listOf(keyHost), writes)
        assertEquals(1, dismissals)
    }

    @Test
    fun saveFailureRetainsExactFieldErrorsAndOnlySuccessDismisses() = runTest {
        val form = HostFormState(draft)
        val fields = mapOf(HostField.USER to "User unavailable")
        val writes = mutableListOf<HostDraft>()
        var dismissals = 0
        form.save(
            {
                writes += it
                SaveResult.Failed(UiMessage.Literal("Disk full"), fields)
            },
            { dismissals++ },
        )
        assertEquals(listOf(draft), writes)
        assertEquals(fields, form.errors)
        assertEquals(UiMessage.Literal("Disk full"), form.saveError)
        assertEquals(draft, form.draft)
        assertFalse(form.saving)
        assertEquals(0, dismissals)
        form.draft = draft.copy(port = "invalid")
        form.save({ error("Invalid retry submitted") }, { error("Invalid retry dismissed") })
        assertEquals(HostValidator.validate(form.draft).errors, form.errors)
        assertNull(form.saveError)
        form.draft = draft.copy(user = "replacement")
        form.save(
            {
                writes += it
                SaveResult.Saved
            },
            {
                assertTrue(form.saving)
                dismissals++
            },
        )
        assertEquals(listOf(draft, draft.copy(user = "replacement")), writes)
        assertEquals(1, dismissals)
        assertFalse(form.saving)
        assertNull(form.saveError)
    }

    @Test
    fun editingPreservesEveryHostFieldAndNeverPrefillsTheSavedPassword() = runTest {
        val host =
            SavedHost(
                "id",
                "Alpha",
                "alpha.tail",
                2222,
                "tim",
                AuthFlavor.PASSWORD,
                favorite = true,
                passwordSaved = true,
            )
        val form = HostFormState(host.toDraft())
        assertEquals("", form.draft.password)
        assertTrue(form.draft.passwordSaved)
        for (password in listOf("", "replacement secret")) {
            form.draft = host.toDraft().copy(password = password)
            val writes = mutableListOf<HostDraft>()
            var dismissed = false
            form.save(
                {
                    writes += it
                    SaveResult.Saved
                },
                { dismissed = true },
            )
            assertEquals(listOf(host.toDraft().copy(password = password)), writes)
            assertTrue(dismissed)
        }
    }

    @Test
    fun pendingHostSaveBlocksDuplicateSaveAndDeleteThenJoinsTheExactResult() = runTest {
        val form = HostFormState(draft)
        val gate = CompletableDeferred<SaveResult>()
        var writes = 0
        var dismissals = 0
        val pending = launch {
            form.save(
                {
                    assertEquals(draft, it)
                    writes++
                    gate.await()
                },
                { dismissals++ },
            )
        }
        runCurrent()
        assertTrue(form.saving)
        assertEquals(1, writes)
        form.confirmingDelete = true
        form.save({ error("Duplicate save") }, { error("Duplicate dismissal") })
        form.delete({ error("Delete during save") }, { error("Delete dismissal") })
        gate.complete(SaveResult.Failed(UiMessage.Literal("Write failed")))
        pending.join()
        assertFalse(form.saving)
        assertEquals(UiMessage.Literal("Write failed"), form.saveError)
        assertEquals(0, dismissals)
        form.save(
            {
                writes++
                SaveResult.Saved
            },
            { dismissals++ },
        )
        assertEquals(2, writes)
        assertEquals(1, dismissals)
    }

    @Test
    fun hostSaveExceptionsAndRealCancellationReleaseTheBusyState() = runTest {
        val form = HostFormState(draft)
        for (failure in listOf(IllegalStateException("write"), CancellationException("cancel"))) {
            expectSame(failure) { form.save({ throw failure }, { error("Failed save dismissed") }) }
            assertFalse(form.saving)
            assertEquals(draft, form.draft)
        }
        val pending = launch {
            form.save(
                { CompletableDeferred<SaveResult>().await() },
                { error("Cancelled save dismissed") },
            )
        }
        runCurrent()
        assertTrue(form.saving)
        pending.cancelAndJoin()
        assertFalse(form.saving)
    }

    @Test
    fun deletionNeedsExplicitConfirmationAndFailureLeavesTheHostEditable() = runTest {
        val form = HostFormState(draft)
        var deletions = 0
        var dismissals = 0
        form.delete({ error("Unconfirmed delete") }, { error("Unconfirmed dismissal") })
        form.confirmingDelete = true
        form.confirmingDelete = false // Keep host / outside dismissal.
        form.delete({ error("Cancelled delete") }, { error("Cancelled dismissal") })
        form.confirmingDelete = true
        form.delete(
            {
                deletions++
                SaveResult.Failed(UiMessage.Literal("Deletion failed"))
            },
            { dismissals++ },
        )
        assertEquals(1, deletions)
        assertEquals(0, dismissals)
        assertEquals(UiMessage.Literal("Deletion failed"), form.saveError)
        assertEquals(draft, form.draft)
        assertFalse(form.confirmingDelete)
        assertFalse(form.saving)
        form.confirmingDelete = true
        form.delete(
            {
                assertNull(form.saveError)
                deletions++
                SaveResult.Saved
            },
            { dismissals++ },
        )
        assertEquals(2, deletions)
        assertEquals(1, dismissals)
        assertNull(form.saveError)
        assertFalse(form.confirmingDelete)
        assertFalse(form.saving)
    }

    @Test
    fun pendingDeleteBlocksOtherWritesAndCancellationClearsConfirmation() = runTest {
        val form = HostFormState(draft)
        form.confirmingDelete = true
        val pending = launch {
            form.delete(
                { CompletableDeferred<SaveResult>().await() },
                { error("Cancelled deletion dismissed") },
            )
        }
        runCurrent()
        assertTrue(form.saving)
        form.delete({ error("Duplicate deletion") }, { error("Duplicate dismissal") })
        form.save({ error("Save during deletion") }, { error("Save dismissal") })
        pending.cancelAndJoin()
        assertFalse(form.confirmingDelete)
        assertFalse(form.saving)
        for (failure in listOf(IllegalStateException("delete"), CancellationException("cancel"))) {
            form.confirmingDelete = true
            expectSame(failure) {
                form.delete({ throw failure }, { error("Failed delete dismissed") })
            }
            assertFalse(form.confirmingDelete)
            assertFalse(form.saving)
        }
    }

    @Test
    fun tokenBlankSavesAreRejectedAndRawReplacementSurvivesFailureUntilSuccess() = runTest {
        val form = TokenFormState()
        for (blank in listOf("", " \t\n")) {
            form.token = blank
            assertFalse(form.canSave)
            form.save({ error("Blank token submitted") }, { error("Blank token dismissed") })
        }
        val writes = mutableListOf<String>()
        var dismissals = 0
        form.token = " token-value "
        assertTrue(form.canSave)
        form.save(
            {
                writes += it
                SaveResult.Failed(UiMessage.Literal("Token storage failed"))
            },
            { dismissals++ },
        )
        assertEquals(listOf(" token-value "), writes)
        assertEquals(" token-value ", form.token)
        assertEquals(UiMessage.Literal("Token storage failed"), form.saveError)
        assertFalse(form.saving)
        assertTrue(form.canSave)
        assertEquals(0, dismissals)
        form.save(
            {
                assertNull(form.saveError)
                writes += it
                SaveResult.Saved
            },
            { dismissals++ },
        )
        assertEquals(listOf(" token-value ", " token-value "), writes)
        assertEquals(1, dismissals)
        assertFalse(form.saving)
    }

    @Test
    fun pendingTokenWritesCannotOverlapAndClearingFailureRemainsVisible() = runTest {
        val form = TokenFormState()
        form.token = "replacement"
        val gate = CompletableDeferred<SaveResult>()
        var clears = 0
        var dismissals = 0
        val pending = launch {
            form.save(
                {
                    assertEquals("replacement", it)
                    gate.await()
                },
                { dismissals++ },
            )
        }
        runCurrent()
        assertTrue(form.saving)
        assertFalse(form.canSave)
        form.save({ error("Duplicate token save") }, { error("Duplicate dismissal") })
        form.clear({ error("Token clear during save") }, { error("Clear dismissal") })
        gate.complete(SaveResult.Failed(UiMessage.Literal("Save failed")))
        pending.join()
        form.clear(
            {
                assertNull(form.saveError)
                clears++
                SaveResult.Failed(UiMessage.Literal("Clear failed"))
            },
            { dismissals++ },
        )
        assertEquals(UiMessage.Literal("Clear failed"), form.saveError)
        assertEquals(0, dismissals)
        assertFalse(form.saving)
        form.clear(
            {
                clears++
                SaveResult.Saved
            },
            { dismissals++ },
        )
        assertEquals(2, clears)
        assertEquals(1, dismissals)
        assertNull(form.saveError)
    }

    @Test
    fun tokenSaveAndClearPropagateFailuresAndCancellationWithoutStickingBusy() = runTest {
        val form = TokenFormState()
        form.token = "replacement"
        for (failure in listOf(IllegalStateException("storage"), CancellationException("cancel"))) {
            expectSame(failure) { form.save({ throw failure }, { error("Failed save dismissed") }) }
            assertFalse(form.saving)
            expectSame(failure) {
                form.clear({ throw failure }, { error("Failed clear dismissed") })
            }
            assertFalse(form.saving)
        }
        val pending = launch {
            form.clear(
                { CompletableDeferred<SaveResult>().await() },
                { error("Cancelled clear dismissed") },
            )
        }
        runCurrent()
        assertTrue(form.saving)
        form.save({ error("Save during clear") }, { error("Save dismissal") })
        form.clear({ error("Duplicate clear") }, { error("Duplicate dismissal") })
        pending.cancelAndJoin()
        assertFalse(form.saving)
        assertTrue(form.canSave)
        assertEquals("replacement", form.token)
    }

    private suspend fun expectSame(failure: Throwable, action: suspend () -> Unit) {
        try {
            action()
            fail("Expected failure")
        } catch (caught: Throwable) {
            assertSame(failure, caught)
        }
    }

    @Test
    fun aTitleBarColorIsNormalizedKeptOnEditPresentationOnlyAndAnInvalidOneIsAProblem() {
        // Either way it's typed, it's stored as #RRGGBB; blank is none.
        assertEquals(
            "#5D86CF",
            HostValidator.validate(draft.copy(barColor = " 5d86cf ")).value!!.barColor,
        )
        assertEquals(
            "#1E9E8A",
            HostValidator.validate(draft.copy(barColor = "#1e9E8a")).value!!.barColor,
        )
        assertNull(HostValidator.validate(draft.copy(barColor = "  ")).value!!.barColor)
        // Every character just outside 0-9, a-f and A-F.
        for (typed in
            listOf(
                "teal",
                "#12345",
                "#1234567",
                "#GG0000",
                "#12/456",
                "#12:456",
                "#12@456",
                "#12`456",
                "#12g456",
            )) {
            val invalid = HostValidator.validate(draft.copy(barColor = typed))
            assertNull(typed, invalid.value)
            assertEquals(
                typed,
                mapOf(HostField.BAR_COLOR to "Use a color like #5D86CF"),
                invalid.errors,
            )
        }
        assertNull(barHex(null))
        // An edit keeps it, exactly as the stored catalog's canonical check needs.
        val host =
            SavedHost(
                "id",
                "Alpha",
                "alpha.tail",
                user = "tim",
                favorite = true,
                barColor = "#EF5A3A",
            )
        assertEquals("#EF5A3A", host.toDraft().barColor)
        assertEquals(host, HostValidator.validate(host.toDraft()).value)
        // A color is presentation: it never invalidates a binding, and tiles and recovery buckets
        // never keep it.
        assertTrue(host.hasSameConnectionSettings(host.copy(barColor = null)))
        assertEquals(SavedHost("id", "", "alpha.tail", user = "tim"), host.connectionOnly())
    }
}
