package com.tntmux.diagnostics

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyStoreTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("energy").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun savesAtomicallyAndLoadsTheSameBoundedRecord() = withDir { dir ->
        val file = File(dir, "diagnostics/energy.json")
        val store = EnergyStore(file)
        assertNull("nothing saved yet", store.load())
        val ledger =
            EnergyLedger(
                salt = "0a0b",
                sinceUnixMs = 5,
                totals = mapOf("h/x/opened" to 2L),
                periods =
                    List(MAX_PERIODS + 2) {
                        BackgroundPeriod(startUnixMs = it.toLong(), endUnixMs = it + 1L)
                    },
            )
        assertTrue(store.save(ledger))
        assertFalse("no temporary file is left", File(file.path + ".tmp").exists())
        val loaded = store.load()!!
        assertEquals(ledger.copy(periods = ledger.periods.takeLast(MAX_PERIODS)), loaded)
        // Unknown fields from a newer build are ignored.
        file.writeText(file.readText().replaceFirst("{", "{\"future\":1,"))
        assertEquals(loaded, store.load())
    }

    @Test
    fun unreadableRecordsAreSetAsideAndFailedWritesReportFalse() = withDir { dir ->
        val file = File(dir, "energy.json")
        file.writeText("{not json")
        assertNull(EnergyStore(file).load())
        assertEquals("{not json", File(dir, "energy.json.corrupt").readText())
        file.writeText("{\"schema\":9,\"salt\":\"00\"}")
        assertNull("an unknown schema starts over", EnergyStore(file).load())
        // The parent is a regular file, so the directory can never be created.
        val blocked = File(File(dir, "blocker").apply { writeText("x") }, "energy.json")
        assertFalse(EnergyStore(blocked).save(EnergyLedger(salt = "00")))
    }
}
