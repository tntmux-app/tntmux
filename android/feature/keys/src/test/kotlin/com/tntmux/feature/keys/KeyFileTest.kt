package com.tntmux.feature.keys

import android.net.Uri
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
class KeyFileTest {
    @Test
    fun readsTheProvidersFileNameWhenAvailable() {
        Robolectric.buildContentProvider(KeyFileNames::class.java).create("keys.test")
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        for ((name, expected) in
            listOf("named" to "work.pem", "unnamed" to null, "broken" to null, "none" to null)) {
            val named = Uri.parse("content://keys.test/$name")
            shadowOf(resolver).registerInputStream(named, ByteArrayInputStream(byteArrayOf(1)))
            assertEquals(expected, readKeyFile(resolver, named).name)
        }
    }

    @Test
    fun acceptsTheLargestAllowedFileAndRejectsOneByteMore() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val large = Uri.parse("content://keys.test/large")
        shadowOf(resolver)
            .registerInputStream(large, ByteArrayInputStream(ByteArray(MAX_KEY_FILE + 1)))
        assertThrows(KeyFileTooLarge::class.java) { readKeyFile(resolver, large) }
        // The largest allowed file is read whole.
        val largest = Uri.parse("content://keys.test/largest")
        shadowOf(resolver)
            .registerInputStream(largest, ByteArrayInputStream(ByteArray(MAX_KEY_FILE) { 7 }))
        assertEquals(MAX_KEY_FILE, readKeyFile(resolver, largest).bytes.count { it == 7.toByte() })
    }
}

/** File names as a document provider gives them: one, none, a failure, or no answer. */
class KeyFileNames : android.content.ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): android.database.Cursor? {
        val names =
            android.database.MatrixCursor(arrayOf(android.provider.OpenableColumns.DISPLAY_NAME))
        return when (uri.lastPathSegment) {
            "named" -> names.apply { addRow(arrayOf("work.pem")) }
            "unnamed" -> names
            "broken" -> throw SecurityException("no names")
            else -> null
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: android.content.ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
