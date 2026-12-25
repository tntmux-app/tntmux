package com.tntmux.core.testing

import com.tntmux.ffi.EnergyConnectionEnd
import com.tntmux.ffi.EnergyFailureCount
import com.tntmux.ffi.EnergyHost
import com.tntmux.ffi.EnergyKindCounts
import com.tntmux.ffi.EnergyNotification
import com.tntmux.ffi.EnergySnapshot

fun energyHost(
    host: String = "a1b2c3d4",
    opened: ULong = 1u,
    live: UInt = 1u,
    dormantConnections: UInt = 1u,
    dormantMs: ULong = 0u,
    kinds: List<EnergyKindCounts> = emptyList(),
    wireInDormant: ULong = 0u,
    readsDormant: ULong = 0u,
    quietProbes: ULong = 0u,
    rtt: List<ULong> = List(7) { 0uL },
    failures: List<EnergyFailureCount> = emptyList(),
) =
    EnergyHost(
        host = host,
        connectionsOpened = opened,
        liveConnections = live,
        dormantConnections = dormantConnections,
        dormantMs = dormantMs,
        kinds = kinds,
        wireInActive = 10u,
        wireInDormant = wireInDormant,
        wireOutActive = 5u,
        wireOutDormant = 0u,
        readsActive = 1u,
        readsDormant = readsDormant,
        payloadInActive = 4u,
        payloadInDormant = 0u,
        windowAdjustIn = 0u,
        windowAdjustOut = 0u,
        keyExchanges = 1u,
        compressedKeyExchanges = 1u,
        quietProbes = quietProbes,
        resumeProbes = 0u,
        probesWhileInactive = 0u,
        quietProbeErrors = 0u,
        resumeProbeErrors = 0u,
        quietProbeTimeouts = 0u,
        resumeProbeTimeouts = 0u,
        probeRttBuckets = rtt,
        connectFailures = failures,
    )

fun energySnapshot(
    instance: ULong = 7u,
    hosts: List<EnergyHost> = listOf(energyHost()),
    hours: List<ULong> = List(24) { 0uL },
    notifications: List<EnergyNotification> = emptyList(),
    ends: List<EnergyConnectionEnd> = emptyList(),
) = EnergySnapshot(instance, 0u, hosts, hours, notifications, ends)

fun notification(seq: ULong, unixMs: ULong = 1u, kind: String = "sessions-changed") =
    EnergyNotification(unixMs, seq, "a1b2c3d4", kind, 1u, 18u)

fun connectionEnd(seq: ULong, unixMs: ULong = 1u, cause: String = "remote-eof") =
    EnergyConnectionEnd(unixMs, seq, "a1b2c3d4", 60_000u, 5_000u, true, null, 0u, cause, "")
