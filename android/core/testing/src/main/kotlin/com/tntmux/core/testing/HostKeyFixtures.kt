package com.tntmux.core.testing

import com.tntmux.ffi.HostKeyFirstContact

fun firstContact(otherAlgorithms: List<String> = emptyList()): HostKeyFirstContact =
    HostKeyFirstContact(
        host = "host",
        port = 2222u,
        algorithm = "ssh-ed25519",
        fingerprintSha256 = "SHA256:test",
        publicKeyOpenssh = "ssh-ed25519 AAAA",
        knownOtherAlgorithms = otherAlgorithms,
    )
