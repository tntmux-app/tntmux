// TntmuxCoreTest.kt: the JVM FFI proof's Kotlin half. It crosses the FFI
// boundary both ways (calls in, callbacks out) through the GENERATED
// bindings against a real sshd+tmux (the harness container that
// scripts/jvm/run-jvm-test.py starts).
//
// Plain main() on purpose: no JUnit dependency to vet/pin for one
// test. Any uncaught exception fails the run; the final OK line is
// what the harness script asserts.

import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.CoreConfig
import com.tntmux.ffi.CredentialFailure
import com.tntmux.ffi.CredentialSource
import com.tntmux.ffi.EventListener
import com.tntmux.ffi.HostConfig
import com.tntmux.ffi.KeyHolding
import com.tntmux.ffi.PaneMetadata
import com.tntmux.ffi.RawPaneOutput
import com.tntmux.ffi.SavedKey
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.ffi.ed25519PublicKeyLine
import com.tntmux.ffi.generateEd25519Key
import com.tntmux.ffi.publicKeyFingerprint
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed interface Observed {
    data class Delta(val paneId: ULong, val sequence: ULong, val bytes: ByteArray) : Observed

    data class Structure(val sequence: ULong, val event: StructureEvent) : Observed

    data class Metadata(val sequence: ULong, val value: PaneMetadata) : Observed

    data class Resync(val latestSequence: ULong) : Observed

    data class Closed(val reason: CloseReason) : Observed
}

class Recorder(private val throwOnFirstDelta: Boolean = false) : EventListener {
    val events = LinkedBlockingQueue<Observed>()
    val threw = AtomicBoolean(false)
    val throwLatch = CountDownLatch(1)

    override fun onPaneDelta(
        paneId: ULong,
        sequence: ULong,
        bytes: ByteArray,
        previousSequence: ULong,
    ) {
        if (throwOnFirstDelta && threw.compareAndSet(false, true)) {
            throwLatch.countDown()
            // Deliberate: a broken app listener must not stop the core's
            // dispatcher or the session actor (the Rust side contains this).
            throw RuntimeException("deliberate listener failure (containment test)")
        }
        events.offer(Observed.Delta(paneId, sequence, bytes))
    }

    override fun onStructure(sequence: ULong, event: StructureEvent, previousSequence: ULong) {
        events.offer(Observed.Structure(sequence, event))
    }

    override fun onPaneMetadata(sequence: ULong, metadata: PaneMetadata, previousSequence: ULong) {
        events.offer(Observed.Metadata(sequence, metadata))
    }

    override fun onResyncRequired(latestSequence: ULong) {
        events.offer(Observed.Resync(latestSequence))
    }

    override fun onClosed(reason: CloseReason) {
        events.offer(Observed.Closed(reason))
    }
}

private fun Recorder.awaitEvent(what: String, match: (Observed) -> Boolean): Observed {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (true) {
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "timed out waiting for $what" }
        val event =
            events.poll(remaining, TimeUnit.NANOSECONDS) ?: error("timed out waiting for $what")
        if (event is Observed.Resync) {
            error("unexpected listener lag at ${event.latestSequence}")
        }
        if (match(event)) return event
    }
}

private fun Recorder.awaitText(paneId: ULong, after: ULong, marker: String): ULong {
    val output = ByteArrayOutputStream()
    var previous = after
    while (true) {
        val event =
            awaitEvent("pane output containing $marker") { it is Observed.Delta } as Observed.Delta
        // Registration precedes the first snapshot, so callbacks at or below
        // its watermark are valid buffered events and must be discarded.
        if (event.sequence <= after) continue
        check(event.sequence > previous) {
            "non-monotonic deltas: $previous then ${event.sequence}"
        }
        previous = event.sequence
        if (event.paneId == paneId) output.write(event.bytes)
        if (output.toString("UTF-8").contains(marker)) return previous
    }
}

private fun Recorder.awaitResync(): ULong {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (true) {
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "timed out waiting for resync" }
        when (
            val event =
                events.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: error("timed out waiting for resync")
        ) {
            is Observed.Resync -> return event.latestSequence
            is Observed.Closed -> error("session closed while waiting for resync: ${event.reason}")
            else -> Unit
        }
    }
}

private fun Recorder.awaitClosed(reason: CloseReason) {
    val event = awaitEvent("onClosed($reason)") { it is Observed.Closed } as Observed.Closed
    check(event.reason == reason) { "closed with ${event.reason}, expected $reason" }
}

private fun snapshotText(snapshot: SessionSnapshot): String =
    snapshot.windows
        .flatMap { it.panes }
        .flatMap { pane -> pane.seedRows + listOf(pane.deltas) }
        .fold(ByteArrayOutputStream()) { out, bytes -> out.apply { write(bytes) } }
        .toString("UTF-8")

/**
 * The harness's unencrypted OpenSSH Ed25519 key: its bytes and public line, and the JDK private key
 * a Keystore would hold.
 */
private class DeviceKeyFixture(path: String) {
    val openssh: ByteArray = File(path).readBytes()
    val publicLine: String = File("$path.pub").readText().trim()
    val publicHalf: ByteArray
    val jdkKey: PrivateKey

    init {
        val body = String(openssh).lines().filterNot { it.startsWith("-----") }.joinToString("")
        val key = ByteBuffer.wrap(Base64.getDecoder().decode(body))
        val magic = "openssh-key-v1\u0000".toByteArray()
        check(ByteArray(magic.size).also { key.get(it) }.contentEquals(magic))
        fun ByteBuffer.field(): ByteArray = ByteArray(int).also { get(it) }
        check(String(key.field()) == "none") { "the fixture key is encrypted" }
        key.field() // KDF name
        key.field() // KDF options
        check(key.int == 1)
        key.field() // public key blob
        val private = ByteBuffer.wrap(key.field())
        check(private.int == private.int)
        check(String(private.field()) == "ssh-ed25519")
        publicHalf = private.field()
        val seed = private.field().copyOf(32)
        jdkKey =
            KeyFactory.getInstance("Ed25519")
                .generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed))
    }
}

fun main() {
    val knownHosts =
        System.getenv("TNTMUX_JVM_KNOWN_HOSTS") ?: error("TNTMUX_JVM_KNOWN_HOSTS unset")
    val identity =
        System.getenv("TNTMUX_JVM_IDENTITY_FILE") ?: error("TNTMUX_JVM_IDENTITY_FILE unset")
    val port = (System.getenv("TNTMUX_JVM_PORT") ?: error("TNTMUX_JVM_PORT unset")).toUShort()
    val session = System.getenv("TNTMUX_JVM_SESSION") ?: "jvm"
    val socket = System.getenv("TNTMUX_JVM_SOCKET") ?: "jvm"
    // The harness as an SSH-key host: its own key, the app's `harness`, is the harness key, sealed.
    val host =
        HostConfig(
            "127.0.0.1",
            port,
            "tntmux",
            allowDeviceKey = false,
            passwordId = null,
            keyId = "harness",
        )

    val core =
        TntmuxCore(
            CoreConfig(
                knownHostsFiles = listOf(knownHosts),
                hostPinsFile = null,
            ),
        )

    // The device key and saved passwords cross from the app's source only when the sign-in reaches
    // them. The
    // harness's key stands in for the device key too: held, the JDK signs with it as the Keystore
    // would; sealed, its
    // OpenSSH bytes go to the core to sign with.
    val device = DeviceKeyFixture(identity)
    check(
        ed25519PublicKeyLine(device.publicHalf, "x") ==
            device.publicLine.split(" ").take(2).joinToString(" ") + " x",
    )
    check(publicKeyFingerprint(device.publicLine).startsWith("SHA256:"))
    check(generateEd25519Key("tntmux-android").publicKey.endsWith(" tntmux-android"))
    val exactPassword = " café exact "
    val fetched = mutableListOf<String>()
    val used = mutableListOf<String>()
    var holding = KeyHolding.HELD
    val credentials =
        object : CredentialSource {
            override fun password(passwordId: String): String? {
                fetched += passwordId
                return when (passwordId) {
                    "pw-exact" -> exactPassword
                    "pw-trimmed" -> exactPassword.trim()
                    "pw-lost" -> throw CredentialFailure.Lost()
                    "pw-busy" -> throw IllegalStateException("an unexpected failure reads as busy")
                    else -> null
                }
            }

            override fun key(keyId: String): SavedKey? {
                if (keyId == "harness") return SavedKey(device.publicLine, KeyHolding.SEALED)
                check(keyId == "device") { keyId }
                return SavedKey(device.publicLine, holding)
            }

            override fun sign(keyId: String, algorithm: String, data: ByteArray): ByteArray {
                check(keyId == "device" && algorithm == "ssh-ed25519") { "$keyId $algorithm" }
                used += "signed"
                return Signature.getInstance("Ed25519").run {
                    initSign(device.jdkKey)
                    update(data)
                    sign()
                }
            }

            override fun unseal(keyId: String): ByteArray {
                if (keyId == "harness") return device.openssh
                check(keyId == "device") { keyId }
                used += "unsealed"
                return device.openssh
            }
        }
    core.setCredentialSource(credentials)
    // Held and sealed, each on its own connection: the password's id is part of the connection's
    // key.
    val keyedHost = host.copy(keyId = null, allowDeviceKey = true)
    for ((how, id) in listOf(KeyHolding.HELD to "held", KeyHolding.SEALED to "sealed")) {
        holding = how
        check(core.exec(keyedHost.copy(passwordId = id), listOf("true")).exitCode == 0)
    }
    check(used == listOf("signed", "unsealed")) { "the device key signed $used" }
    holding = KeyHolding.HELD
    try {
        core.exec(keyedHost.copy(allowDeviceKey = false), listOf("true"))
        error("device key was offered or its connection reused without permission")
    } catch (_: TntmuxException.Auth) {}
    // A host with the device key installed signs in by it and never reads its password.
    check(core.exec(keyedHost.copy(passwordId = "pw-exact"), listOf("true")).exitCode == 0)
    check(fetched.isEmpty()) {
        "a host with the device key installed fetched its password: $fetched"
    }
    // A host without it installed refuses the offer, so the key never signs, and the password signs
    // in.
    val passwordHost =
        HostConfig("127.0.0.1", port, "tntmuxpw", allowDeviceKey = true, passwordId = "pw-exact")
    check(core.exec(passwordHost, listOf("true")).exitCode == 0)
    check(used == listOf("signed", "unsealed", "signed")) { "the device key signed $used" }
    try {
        core.exec(passwordHost.copy(passwordId = "pw-trimmed"), listOf("true"))
        error("trimmed password unexpectedly accepted")
    } catch (_: TntmuxException.Auth) {}
    for ((id, lost) in listOf("pw-lost" to true, "pw-busy" to false)) {
        try {
            core.exec(passwordHost.copy(passwordId = id, allowDeviceKey = false), listOf("true"))
            error("a password the app couldn't read signed in")
        } catch (e: TntmuxException.CredentialUnavailable) {
            check(e.lost == lost) { "$id: lost=${e.lost}" }
        }
    }
    check(fetched == listOf("pw-exact", "pw-trimmed", "pw-lost", "pw-busy")) { "fetched $fetched" }

    check(core.listSessions(host, socket).isEmpty()) { "fresh harness unexpectedly has sessions" }
    val create =
        core.exec(
            host,
            listOf(
                "tmux",
                "-u",
                "-L",
                socket,
                "new-session",
                "-d",
                "-x",
                "120",
                "-y",
                "30",
                "-s",
                session,
                "printf 'KOTLIN_SEED\\n'; exec sh",
            ),
        )
    check(create.exitCode == 0) {
        "session create failed: ${create.stderr.toString(Charsets.UTF_8)}"
    }
    val listed = core.listSessions(host, socket)
    check(listed.size == 1 && listed.single().name == session) {
        "unexpected sessions: $listed"
    }
    println("ok: exec + typed session list")

    // Typed error crosses the boundary as the right exception subclass.
    try {
        core.openSession(host, "definitely-no-such-session", socket, null, Recorder())
        error("expected TntmuxException.SessionNotFound")
    } catch (e: TntmuxException.SessionNotFound) {
        println("ok: SessionNotFound (${e.name})")
    }

    // Happy path, with the listener deliberately throwing on its first
    // delta: the callback exception must not end the session.
    val rec = Recorder(throwOnFirstDelta = true)
    val handle = core.openSession(host, session, socket, null, rec)
    val snapshot = handle.snapshot()
    check(snapshot.sessionName == session && snapshot.windows.isNotEmpty()) {
        "bad snapshot: $snapshot"
    }
    check(snapshotText(snapshot).contains("KOTLIN_SEED")) { "seed missing from snapshot" }
    val paneId = snapshot.windows.first { it.active }.panes.first().id
    println("ok: attach + atomic seed snapshot at watermark ${snapshot.watermark}")

    val activeWindowId = snapshot.windows.first { it.active }.id
    handle.claimWindow(activeWindowId)
    val sized = handle.sizeWindow(activeWindowId, WindowGrid(100u, 40u), true)
    check(sized.columns.toInt() == 100 && sized.rows.toInt() == 40) { "window sized to $sized" }
    handle.sendBytes(paneId, "printf 'KOTLIN_%d\\n' 7\n".toByteArray())
    check(rec.throwLatch.await(30, TimeUnit.SECONDS)) { "listener did not receive first delta" }
    // The first delta was sacrificed to the throw; a second round trip
    // proves the pump survived it.
    handle.sendBytes(paneId, "printf 'KOTLIN_%d\\n' 8\n".toByteArray())
    var watermark = rec.awaitText(paneId, snapshot.watermark, "KOTLIN_8")
    println("ok: sequenced byte deltas flow after listener exception")

    handle.sendPaste(paneId, "printf 'KOTLIN_PASTE\\n'\n".toByteArray(), false)
    watermark = rec.awaitText(paneId, watermark, "KOTLIN_PASTE")
    handle.enableFlowControl(1u)
    val refreshedPaused = handle.refreshPausedPane(paneId)
    check(refreshedPaused.watermark >= watermark) {
        "refreshPausedPane watermark ${refreshedPaused.watermark} precedes $watermark"
    }
    handle.continuePane(paneId)
    val resyncAt = rec.awaitResync()
    val resumed = handle.snapshot()
    check(resumed.watermark >= resyncAt) {
        "resnapshot watermark ${resumed.watermark} precedes resync $resyncAt"
    }
    watermark = resumed.watermark

    // Each pane's title is subscribed from the seed: another client's retitle arrives as a
    // subscription event.
    val retitle =
        core.exec(
            host,
            listOf("tmux", "-u", "-L", socket, "select-pane", "-t", session, "-T", "KOTLIN_TITLE"),
        )
    check(retitle.exitCode == 0) {
        "select-pane failed: ${retitle.stderr.toString(Charsets.UTF_8)}"
    }
    val subscription =
        rec.awaitEvent("pane title subscription") {
            it is Observed.Metadata &&
                it.sequence > watermark &&
                (it.value as? PaneMetadata.Title)?.title == "KOTLIN_TITLE"
        } as Observed.Metadata
    watermark = subscription.sequence

    val addWindow =
        core.exec(
            host,
            listOf("tmux", "-u", "-L", socket, "new-window", "-d", "-t", session, "-n", "added"),
        )
    check(addWindow.exitCode == 0) {
        "new-window failed: ${addWindow.stderr.toString(Charsets.UTF_8)}"
    }
    val structure =
        rec.awaitEvent("typed window-add event") {
            it is Observed.Structure &&
                it.sequence > watermark &&
                it.event.kind == StructureKind.WINDOW_ADD
        } as Observed.Structure
    watermark = structure.sequence
    check(structure.event.windowId != null) { "window-add omitted window id" }
    println("ok: paste + flow control + subscription + typed structure event")

    // A second lease on the same identity shares the actor. Releasing the first
    // listener must not detach the surviving lease.
    val rec2 = Recorder()
    val handle2 = core.openSession(host, "\$${snapshot.sessionId}", socket, null, rec2)
    val snapshot2 = handle2.snapshot()
    check(snapshot2.sessionId == snapshot.sessionId) { "stable-id attach selected another session" }
    val clients =
        core.exec(
            host,
            listOf(
                "tmux",
                "-u",
                "-L",
                socket,
                "list-clients",
                "-t",
                session,
                "-F",
                "#{client_control_mode}",
            ),
        )
    check(clients.exitCode == 0 && clients.stdout.toString(Charsets.UTF_8).trim() == "1") {
        "same-session handles opened multiple control clients: ${clients.stdout.toString(Charsets.UTF_8)}"
    }

    handle.detach()
    handle.detach() // idempotent
    rec.awaitClosed(CloseReason.DETACHED)
    handle2.sendBytes(paneId, "printf 'SECOND_LEASE_OK\\n'\n".toByteArray())
    rec2.awaitText(paneId, snapshot2.watermark, "SECOND_LEASE_OK")
    val duplicateDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
    while (System.nanoTime() < duplicateDeadline) {
        val event = rec.events.poll(duplicateDeadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        check(event !is Observed.Closed) { "onClosed fired more than once" }
    }
    println("ok: on_closed(DETACHED) exactly once")

    try {
        handle.sendBytes(0u, "late\n".toByteArray())
        error("expected TntmuxException.Closed after detach")
    } catch (e: TntmuxException.Closed) {
        println("ok: Closed after detach")
    }

    // Reopen immediately after the final live lease detaches while handle2
    // still owns its Rust object. The draining actor must not leak Closed.
    handle2.detach()
    val rec3 = Recorder()
    val handle3 = core.openSession(host, "\$${snapshot.sessionId}", socket, null, rec3)
    rec2.awaitClosed(CloseReason.DETACHED)
    val snapshot3 = handle3.snapshot()
    check(snapshot3.sessionId == snapshot.sessionId) { "reopen selected another session" }
    handle3.sendBytes(paneId, "printf 'REOPEN_AFTER_DETACH_OK\\n'\n".toByteArray())
    rec3.awaitText(paneId, snapshot3.watermark, "REOPEN_AFTER_DETACH_OK")
    println("ok: immediate reopen after final detach starts a fresh actor")

    core.`suspend`()
    rec3.awaitClosed(CloseReason.DETACHED)
    try {
        handle3.snapshot()
        error("expected old handle to close across suspend")
    } catch (e: TntmuxException.Closed) {
        println("ok: suspend closes old handles")
    }
    core.`suspend`() // idempotent while already drained
    val resumedRec = Recorder()
    val resumedHandle = core.openSession(host, "\$${snapshot.sessionId}", socket, null, resumedRec)
    check(snapshotText(resumedHandle.snapshot()).contains("KOTLIN_SEED")) {
        "suspend resume did not run a fresh seed"
    }
    resumedHandle.detach()
    resumedRec.awaitClosed(CloseReason.DETACHED)
    println("ok: suspend keeps core reusable for fresh attach + seed")

    // Raw pane output (docs/rendering.md, "Output across the FFI"): a registered core sends a
    // leased session's deltas through the C callback, in sequence with its uniffi events.
    val rawCore =
        TntmuxCore(
            CoreConfig(
                knownHostsFiles = listOf(knownHosts),
                hostPinsFile = null,
            ),
        )
    rawCore.setCredentialSource(credentials)
    RawPaneOutput.register(rawCore)
    try {
        RawPaneOutput.register(rawCore)
        error("expected a second raw output registration to be refused")
    } catch (e: TntmuxException.Internal) {
        println("ok: one raw output registration per core")
    }
    val rawRec = Recorder(throwOnFirstDelta = true)
    val lease = RawPaneOutput.bind(rawCore, rawRec)
    check(lease != 0uL) { "a registered core gave no lease" }
    check(RawPaneOutput.bind(core, Recorder()) == 0uL) { "an unregistered core gave a lease" }
    val other = RawPaneOutput.bind(rawCore, Recorder())
    check(other != lease && other != 0uL) { "lease tokens repeat: $lease, $other" }
    RawPaneOutput.release(other)
    println("ok: each lease gets its own token")
    val rawHandle =
        rawCore.openSession(host, "\$${snapshot.sessionId}", socket, null, rawRec, lease)
    rawHandle.snapshot()
    rawHandle.sendBytes(paneId, "printf 'RAW_%d\\n' 1\n".toByteArray())
    // The listener throws on the first raw delta: that becomes a resync, not a lost delta.
    check(rawRec.throwLatch.await(30, TimeUnit.SECONDS)) { "no raw delta reached the listener" }
    rawRec.awaitResync()
    val reseeded = rawHandle.snapshot()
    rawHandle.sendBytes(paneId, "printf 'RAW_%d\\n' 2\n".toByteArray())
    var rawWatermark = rawRec.awaitText(paneId, reseeded.watermark, "RAW_2")
    val rawWindow =
        core.exec(
            host,
            listOf("tmux", "-u", "-L", socket, "new-window", "-d", "-t", session, "-n", "raw"),
        )
    check(rawWindow.exitCode == 0) {
        "new-window failed: ${rawWindow.stderr.toString(Charsets.UTF_8)}"
    }
    val rawStructure =
        rawRec.awaitEvent("typed window-add event after raw deltas") {
            it is Observed.Structure && it.event.kind == StructureKind.WINDOW_ADD
        } as Observed.Structure
    check(rawStructure.sequence > rawWatermark) {
        "structure ${rawStructure.sequence} not after raw deltas at $rawWatermark"
    }
    println("ok: raw deltas in sequence with uniffi events; a throwing listener gets a resync")
    // A released lease drops later deliveries; the session still closes through uniffi.
    // Only output of the command sent after the release can hold its marker.
    RawPaneOutput.release(lease)
    rawHandle.sendBytes(paneId, "printf 'AFTER_RELEASE\\n'\n".toByteArray())
    val quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
    while (System.nanoTime() < quiet) {
        val event = rawRec.events.poll(quiet - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
        check(
            event !is Observed.Delta ||
                !event.bytes.toString(Charsets.UTF_8).contains("AFTER_RELEASE"),
        ) {
            "a delta reached a released lease"
        }
    }
    rawHandle.detach()
    rawRec.awaitClosed(CloseReason.DETACHED)
    rawCore.shutdown()
    println("ok: a released lease drops its deliveries; the session closes")

    core.shutdown()
    core.shutdown() // idempotent
    try {
        core.`suspend`()
        error("expected TntmuxException.Closed from suspend after shutdown")
    } catch (e: TntmuxException.Closed) {
        println("ok: suspend propagates native runtime closure")
    }
    try {
        core.openSession(host, session, socket, null, Recorder())
        error("expected TntmuxException.Closed after shutdown")
    } catch (e: TntmuxException.Closed) {
        println("ok: Closed after shutdown")
    }

    println("JVM-FFI-TEST-OK")
}
