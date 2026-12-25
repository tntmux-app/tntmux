package com.tntmux.diagnostics

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TombstoneParserTest {
    @Test
    fun parsesCrashingThreadSignalCausesAndDiscardsSensitiveFields() {
        val frame0 = protoMessage {
            varint(1, 0x4a1bcL) // rel_pc
            varint(2, 0x7f12345678L) // absolute pc (must be ignored)
            varint(3, 0x7fe0000000L) // sp (must be ignored)
            string(4, "tntmux_core::actor::poll") // function_name
            varint(5, 16L) // function_offset
            string(
                6,
                "/data/app/~~secretInstallHash==/com.tntmux-abc==/lib/arm64/libtntmux_ffi.so",
            )
            varint(7, 0x1000L) // file_map_offset (ignored)
            string(8, "deadbeef01234567") // build_id
        }
        val frame1 = protoMessage {
            varint(1, 0x900L)
            string(6, "/system/lib64/libc.so")
        }
        val crashingThread = protoMessage {
            varint(1, 4242L) // id
            string(2, "tntmux-core") // name
            bytes(
                3,
                protoMessage {
                    string(1, "x0")
                    varint(2, 0xdeadL)
                },
            ) // registers (discard)
            bytes(4, frame0)
            bytes(4, frame1)
            bytes(5, protoMessage { string(1, "SECRET_STACK_DUMP_BYTES") }) // memory_dump
            fixed64(6, 0x1122334455667788L) // tagged_addr_ctrl
            string(7, "SECRET_BACKTRACE_NOTE")
        }
        val otherThread = protoMessage {
            varint(1, 9999L)
            string(2, "unrelated-thread")
            bytes(
                4,
                protoMessage {
                    varint(1, 0x1234L)
                    string(6, "should_not_appear.so")
                },
            )
        }
        val tombstoneBytes = protoMessage {
            varint(1, 1L) // ARM64
            string(2, "google/redfin/redfin:16/secret-fingerprint") // skipped
            bytes(
                10,
                protoMessage {
                    varint(1, 11L) // SIGSEGV
                    string(2, "SIGSEGV")
                    varint(3, 1L)
                    string(4, "SEGV_MAPERR")
                    varint(8, 1L) // has_fault_address (skipped)
                    varint(9, 0xbadc0ffeeL) // fault_address (skipped)
                },
            )
            bytes(15, protoMessage { string(1, "null pointer dereference") })
            // Put threads map BEFORE tid (field 6) to verify field-order independence.
            bytes(
                16,
                protoMessage {
                    varint(1, 9999L)
                    bytes(2, otherThread)
                },
            )
            bytes(
                16,
                protoMessage {
                    varint(1, 4242L)
                    bytes(2, crashingThread)
                },
            )
            varint(6, 4242L) // tid
            bytes(17, protoMessage { string(1, "SECRET_MEMORY_MAPPING") })
            bytes(18, protoMessage { string(1, "SECRET_LOG_BUFFER_LINE") })
            bytes(19, protoMessage { string(1, "/data/data/com.tntmux/files/ssh/secret_fd") })
        }

        val parsed = parseTombstone(ByteArrayInputStream(tombstoneBytes))
        assertNotNull(parsed)
        val tombstone = parsed!!
        assertEquals("arm64", tombstone.abi)
        assertEquals("SIGSEGV (11) SEGV_MAPERR (1)", tombstone.signal)
        assertEquals(listOf("null pointer dereference"), tombstone.causes)
        assertEquals("tntmux-core", tombstone.threadName)
        assertEquals(2, tombstone.frames.size)
        assertEquals(0x4a1bcL, tombstone.frames[0].relPc)
        assertEquals("lib/arm64/libtntmux_ffi.so", tombstone.frames[0].fileName)
        assertEquals("tntmux_core::actor::poll", tombstone.frames[0].functionName)
        assertEquals(16L, tombstone.frames[0].functionOffset)
        assertEquals("deadbeef01234567", tombstone.frames[0].buildId)
        assertEquals("/system/lib64/libc.so", tombstone.frames[1].fileName)

        val formatted = formatTombstone(tombstone)
        assertTrue(formatted.contains("ABI: arm64"))
        assertTrue(formatted.contains("Signal: SIGSEGV (11) SEGV_MAPERR (1)"))
        assertTrue(formatted.contains("Cause: null pointer dereference"))
        assertTrue(formatted.contains("Thread: tntmux-core"))
        assertTrue(
            formatted.contains(
                "#00 pc 000000000004a1bc lib/arm64/libtntmux_ffi.so (tntmux_core::actor::poll+16) (BuildId: deadbeef01234567)",
            ),
        )
        assertFalse(formatted.contains("secretInstallHash"))
        assertFalse(formatted.contains("SECRET_STACK_DUMP_BYTES"))
        assertFalse(formatted.contains("SECRET_BACKTRACE_NOTE"))
        assertFalse(formatted.contains("SECRET_MEMORY_MAPPING"))
        assertFalse(formatted.contains("SECRET_LOG_BUFFER_LINE"))
        assertFalse(formatted.contains("secret_fd"))
        assertFalse(formatted.contains("should_not_appear.so"))
        assertFalse(formatted.contains("badc0ffee"))
        assertFalse(formatted.contains("7f12345678"))
    }

    @Test
    fun handlesEmptyCorruptTruncatedAndAllArchitecturesSafely() {
        assertNull(parseTombstone(ByteArrayInputStream(ByteArray(0))))
        // Wire type 3 (deprecated group) ends cleanly with null when nothing extracted.
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x0b))))

        val x86Bytes = protoMessage {
            varint(1, 3L) // x86_64
            varint(6, 100L) // crashing tid
            bytes(
                10,
                protoMessage {
                    varint(1, 6L)
                    varint(3, -1L)
                },
            ) // numeric-only signal
            fixed32(99, 0x12345678) // exercises 32-bit wire skip
            bytes(
                16,
                protoMessage {
                    varint(1, 100L)
                    bytes(
                        2,
                        protoMessage {
                            string(2, "main")
                            bytes(
                                4,
                                protoMessage {
                                    varint(1, 0x10L)
                                    string(6, "/data/user_de/0/" + "a".repeat(200) + "/foo.so")
                                },
                            )
                        },
                    )
                },
            )
        }
        val parsed = parseTombstone(ByteArrayInputStream(x86Bytes))!!
        assertEquals("x86_64", parsed.abi)
        assertEquals("SIG6 (6) code=-1", parsed.signal)
        assertEquals("foo.so", parsed.frames.single().fileName)

        // Missing or zero tid strictly never returns an arbitrary non-crashing thread.
        val missingTidBytes = protoMessage {
            varint(1, 1L)
            bytes(
                10,
                protoMessage {
                    varint(1, 11L)
                    string(2, "SIGSEGV")
                },
            )
            bytes(
                16,
                protoMessage {
                    varint(1, 777L)
                    bytes(
                        2,
                        protoMessage {
                            string(2, "unrelated-thread")
                            bytes(
                                4,
                                protoMessage {
                                    varint(1, 0x20L)
                                    string(6, "other.so")
                                },
                            )
                        },
                    )
                },
            )
        }
        val missingTidParsed = parseTombstone(ByteArrayInputStream(missingTidBytes))!!
        assertEquals("", missingTidParsed.threadName)
        assertTrue(missingTidParsed.frames.isEmpty())

        // Streams past over 256 KiB of non-crashing threads and memory dumps to reach the crashing
        // thread without truncating its backtrace.
        val largeStream = protoMessage {
            varint(1, 1L)
            varint(6, 5050L)
            bytes(
                10,
                protoMessage {
                    varint(1, 11L)
                    string(2, "SIGSEGV")
                },
            )
            repeat(10) { i -> bytes(17, ByteArray(32 * 1024) { (i + 1).toByte() }) }
            bytes(
                16,
                protoMessage {
                    varint(1, 1111L)
                    bytes(2, ByteArray(64 * 1024) { 0x42 })
                },
            )
            bytes(
                16,
                protoMessage {
                    varint(1, 5050L)
                    bytes(
                        2,
                        protoMessage {
                            string(2, "worker")
                            bytes(5, ByteArray(32 * 1024) { 0x55 })
                            bytes(
                                4,
                                protoMessage {
                                    varint(1, 0xbeefL)
                                    string(6, "/mnt/expand/vol1/lib/arm64/libtntmux_ffi.so")
                                },
                            )
                        },
                    )
                },
            )
        }
        assertTrue(largeStream.size > 384 * 1024)
        val largeParsed = parseTombstone(ByteArrayInputStream(largeStream))!!
        assertEquals("worker", largeParsed.threadName)
        assertEquals(1, largeParsed.frames.size)
        assertEquals("lib/arm64/libtntmux_ffi.so", largeParsed.frames[0].fileName)

        // Truncated stream capped at maxBytes still extracts earlier complete fields.
        val padded = x86Bytes + ByteArray(512) { 0x0a }
        val truncated = parseTombstone(ByteArrayInputStream(padded), maxBytes = x86Bytes.size + 4)
        assertNotNull(truncated)
        assertEquals("x86_64", truncated!!.abi)
        assertNull(parseTombstone(ByteArrayInputStream(x86Bytes), maxBytes = 0))

        // Unknown and remaining architecture values render gracefully, and unknown subfields skip.
        for ((archValue, expected) in
            listOf(0L to "arm32", 2L to "x86", 4L to "riscv64", 99L to "arch-99")) {
            val archMsg = protoMessage {
                varint(1, archValue)
                bytes(
                    15,
                    protoMessage {
                        varint(2, 1L)
                        string(1, "abort")
                    },
                )
            }
            assertEquals(expected, parseTombstone(ByteArrayInputStream(archMsg))!!.abi)
        }
        // Truncated varint, overlong varint, field-0 tag, 33-bit tag, truncated fixed64,
        // truncated submessage, and oversized/truncated string all end cleanly without throwing.
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x08, 0x80.toByte()))))
        assertNull(
            parseTombstone(
                ByteArrayInputStream(ByteArray(12) { 0x80.toByte() }),
            ),
        )
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x02, 0x00))))
        assertNull(
            parseTombstone(ByteArrayInputStream(byteArrayOf(0x09, 0x01, 0x02)), maxBytes = 3),
        )
        assertNull(
            parseTombstone(
                ByteArrayInputStream(byteArrayOf(0x52, 0x7f, 0x08, 0x01)),
                maxBytes = 4,
            ),
        ) // signal submessage claims 127 bytes with only 2 remaining in budget
        val oversizedStringCause = protoMessage {
            varint(6, 7L)
            bytes(15, protoMessage { string(1, "z".repeat(2500)) })
            bytes(
                16,
                protoMessage {
                    // value before key exercises out-of-order MapEntry rejection
                    bytes(2, protoMessage { string(2, "wrong") })
                    varint(1, 999L)
                },
            )
        }
        val oversizedParsed = parseTombstone(ByteArrayInputStream(oversizedStringCause))!!
        assertEquals(1, oversizedParsed.causes.size)
        assertTrue(oversizedParsed.causes[0].endsWith("…"))
        assertTrue(oversizedParsed.frames.isEmpty())

        // Truncated string length and mid-string EOF inside Cause submessage end cleanly.
        assertNull(
            parseTombstone(ByteArrayInputStream(byteArrayOf(0x7a, 0x04, 0x0a, 0x20, 0x41, 0x42))),
        )
        assertNull(
            parseTombstone(ByteArrayInputStream(byteArrayOf(0x7a, 0x06, 0x0a, 0x04, 0x41, 0x42))),
        )
        assertEquals("", sanitizeLibraryPath(""))
        assertEquals("libfoo.so", sanitizeLibraryPath("libfoo.so"))

        // Exercise empty signal, empty cause, map entry unknown field, frame without
        // filename/offset,
        // and cause/frame bounds.
        val edgeBytes = protoMessage {
            varint(6, 7L)
            bytes(
                10,
                protoMessage {
                    string(2, "SIGKILL")
                    string(4, "SI_USER")
                },
            )
            bytes(15, protoMessage { varint(2, 1L) }) // cause without human_readable -> null
            repeat(10) { i -> bytes(15, protoMessage { string(1, "cause $i") }) }
            bytes(
                16,
                protoMessage {
                    varint(9, 1L) // unknown field in MapEntry
                    varint(1, 5L)
                },
            ) // MapEntry missing Thread value
            bytes(
                16,
                protoMessage {
                    varint(1, 7L)
                    bytes(
                        2,
                        protoMessage {
                            repeat(70) { i ->
                                bytes(
                                    4,
                                    protoMessage {
                                        varint(1, i.toLong())
                                        string(4, "fn$i")
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
        val edge = parseTombstone(ByteArrayInputStream(edgeBytes))!!
        assertEquals("unknown", edge.abi)
        assertEquals("SIGKILL SI_USER", edge.signal)
        assertEquals(8, edge.causes.size)
        assertEquals(64, edge.frames.size)
        val formattedEdge = formatTombstone(edge)
        assertTrue(formattedEdge.contains("ABI: unknown"))
        assertTrue(formattedEdge.contains("  ${'#'}00 pc 0000000000000000 (fn0)"))

        // Deferred threads before tid (capped at 64), empty signal with causes-only, relative
        // filename, missing thread value, and invalid/truncated stream edge cases.
        val deferredBytes = protoMessage {
            varint(1, 1) // arm64
            // Thread map entry with missing value (key only) is ignored cleanly.
            bytes(16, protoMessage { varint(1, 500) })
            // Emit 70 deferred threads before tid appears (target tid = 50 is within the 64 cap).
            for (tid in 1..70) {
                bytes(
                    16,
                    protoMessage {
                        varint(1, tid.toLong())
                        bytes(
                            2,
                            protoMessage {
                                varint(1, tid.toLong())
                                string(2, "t-$tid")
                                bytes(
                                    4,
                                    protoMessage {
                                        varint(1, 0x10L)
                                        string(6, "relative_lib.so")
                                    },
                                )
                            },
                        )
                    },
                )
            }
            varint(6, 50) // tid appears after threads
            // Empty signal (name empty, number 0) produces empty signal string; cause carries info.
            bytes(10, protoMessage { string(2, "") })
            bytes(15, protoMessage { string(1, "cause-only crash") })
        }
        val deferred = parseTombstone(ByteArrayInputStream(deferredBytes))!!
        assertEquals("t-50", deferred.threadName)
        assertEquals("", deferred.signal)
        assertEquals(listOf("cause-only crash"), deferred.causes)
        assertEquals("relative_lib.so", deferred.frames.single().fileName)
        val formattedDeferred = formatTombstone(deferred)
        assertFalse(formattedDeferred.contains("Signal:"))
        assertTrue(formattedDeferred.contains("Cause: cause-only crash"))
        assertTrue(formattedDeferred.contains("relative_lib.so"))

        // Signal with name empty + number 0 and no causes/frames returns null.
        assertNull(
            parseTombstone(
                ByteArrayInputStream(
                    protoMessage {
                        varint(1, 1)
                        bytes(10, protoMessage { varint(1, 0) })
                    },
                ),
            ),
        )

        // Invalid tags (field number 0, tag > 32-bit), truncated submessages, and early EOF skip.
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x02, 0x00))))
        assertNull(
            parseTombstone(
                ByteArrayInputStream(
                    byteArrayOf(0x88.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10),
                ),
            ),
        )
        // Truncated varint mid-value and truncated length-delimited skip (claims 20 bytes, ends at
        // 2).
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x08, 0x80.toByte()))))
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x52, 0x14, 0x01, 0x02))))
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x7a, 0x14, 0x01))))
        assertNull(
            parseTombstone(ByteArrayInputStream(byteArrayOf(0x82.toByte(), 0x01, 0x14, 0x01))),
        )
        assertNull(parseTombstone(ByteArrayInputStream(byteArrayOf(0x2a, 0x14, 0x01, 0x02))))
        // Stream whose skip() returns 0 forces read fallback to hit EOF (-1).
        val noSkipTruncated =
            object : java.io.InputStream() {
                private val data = byteArrayOf(0x2a, 0x10, 0x01)
                private var index = 0

                override fun read(): Int =
                    if (index < data.size) data[index++].toInt() and 0xff else -1

                override fun skip(n: Long): Long = 0L
            }
        assertNull(parseTombstone(noSkipTruncated))
    }

    private fun protoMessage(block: ProtoWriter.() -> Unit): ByteArray =
        ProtoWriter().apply(block).toByteArray()

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long) {
            writeRawVarint((field.toLong() shl 3) or 0L)
            writeRawVarint(value)
        }

        fun fixed64(field: Int, value: Long) {
            writeRawVarint((field.toLong() shl 3) or 1L)
            for (shift in 0 until 64 step 8) out.write(((value ushr shift) and 0xffL).toInt())
        }

        fun fixed32(field: Int, value: Int) {
            writeRawVarint((field.toLong() shl 3) or 5L)
            for (shift in 0 until 32 step 8) out.write((value ushr shift) and 0xff)
        }

        fun bytes(field: Int, data: ByteArray) {
            writeRawVarint((field.toLong() shl 3) or 2L)
            writeRawVarint(data.size.toLong())
            out.write(data)
        }

        fun string(field: Int, text: String) = bytes(field, text.toByteArray(Charsets.UTF_8))

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeRawVarint(initial: Long) {
            var v = initial
            while (true) {
                if ((v and 0x7fL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v.toInt() and 0x7f) or 0x80))
                v = v ushr 7
            }
        }
    }
}
