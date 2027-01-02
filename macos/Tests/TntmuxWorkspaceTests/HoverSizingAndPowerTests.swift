import Foundation
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import XCTest

final class HoverSizingAndPowerTests: XCTestCase {
    func testBackgroundHoverTopMostDebouncePinHoldAndGraceRelease() {
        var sm = HoverSizingStateMachine(
            policy: .hoverAndFocus,
            overrideMode: .followPolicy,
            hoverDebounceMillis: 200,
            releaseGraceSeconds: 10
        )

        // Covered background window never starts debounce or pins.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: false, isInteractionSuppressed: false), now: 0),
            []
        )
        XCTAssertEqual(sm.state, .following)

        // Active menu/sheet/drag suppresses background hover claim.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: true), now: 0.1),
            []
        )
        XCTAssertEqual(sm.state, .following)

        // Top-most hover arms 200 ms debounce; exiting at 100 ms cancels with ZERO tmux commands.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 1.0),
            [.scheduleTimer(delaySeconds: 0.2)]
        )
        XCTAssertEqual(sm.handle(.pointerExited, now: 1.1), [.cancelTimer])
        XCTAssertEqual(sm.state, .following)
        XCTAssertFalse(sm.isPinHeld)

        // Sustained top-most hover acquires pin at t = 2.2s without stealing keyboard focus.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 2.0),
            [.scheduleTimer(delaySeconds: 0.2)]
        )
        XCTAssertEqual(sm.handle(.timerFired, now: 2.2), [.acquirePin])
        XCTAssertEqual(sm.state, .pinnedByHover)
        XCTAssertTrue(sm.isPinHeld)
        XCTAssertFalse(sm.isKey)

        // Leaving hover starts 10s release grace.
        XCTAssertEqual(sm.handle(.pointerExited, now: 3.0), [.scheduleTimer(delaySeconds: 10.0)])
        XCTAssertEqual(sm.state, .releaseGrace(deadlineSeconds: 13.0))

        // Re-entering hover during grace cancels release with zero tmux commands.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 6.0),
            [.cancelTimer]
        )
        XCTAssertEqual(sm.state, .pinnedByHover)
        XCTAssertTrue(sm.isPinHeld)

        // Exiting and letting 10s grace expire releases the pin cleanly.
        XCTAssertEqual(sm.handle(.pointerExited, now: 7.0), [.scheduleTimer(delaySeconds: 10.0)])
        XCTAssertEqual(sm.handle(.timerFired, now: 17.0), [.releasePin])
        XCTAssertEqual(sm.state, .following)
        XCTAssertFalse(sm.isPinHeld)
    }

    func testHoverAndFocusHandoffPlusImmediateReleaseOnOcclusionSleepAndLock() {
        var sm = HoverSizingStateMachine(
            policy: .hoverAndFocus,
            overrideMode: .followPolicy,
            hoverDebounceMillis: 200,
            releaseGraceSeconds: 10
        )

        // Clicking window makes it key and pins immediately.
        XCTAssertEqual(sm.handle(.windowBecameKey, now: 0), [.acquirePin])
        XCTAssertEqual(sm.state, .pinnedByFocus)

        // Hover enters while key: stays pinnedByFocus with no extra commands.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 1),
            []
        )
        // Resigning key while pointer stays hovered hands off seamlessly to pinnedByHover.
        XCTAssertEqual(sm.handle(.windowResignedKey, now: 2), [])
        XCTAssertEqual(sm.state, .pinnedByHover)
        XCTAssertTrue(sm.isPinHeld)

        // Minimizing, occluding, display sleep, screen lock, system sleep, close, or quit
        // release immediately with zero grace delay.
        for immediateEvent in [
            HoverSizingEvent.windowMinimized,
            .windowOccluded,
            .displaySlept,
            .screenLocked,
            .systemWillSleep,
            .windowClosed,
            .appWillTerminate,
        ] {
            var local = HoverSizingStateMachine(policy: .hoverAndFocus)
            _ = local.handle(.windowBecameKey, now: 0)
            XCTAssertTrue(local.isPinHeld)
            let cmds = local.handle(immediateEvent, now: 1)
            XCTAssertEqual(cmds, [.releasePin], "Expected immediate release for \(immediateEvent)")
            XCTAssertEqual(local.state, .following)
            XCTAssertFalse(local.isPinHeld)
        }

        // Occlusion exposed while pointer is already inside top-most window starts hover debounce.
        var exposed = HoverSizingStateMachine(policy: .hoverAndFocus, hoverDebounceMillis: 200)
        _ = exposed.handle(.windowOccluded, now: 0)
        XCTAssertEqual(
            exposed.handle(
                .occlusionExposed(
                    pointerInside: true,
                    isTopMost: true,
                    isInteractionSuppressed: false
                ),
                now: 1.0
            ),
            [.scheduleTimer(delaySeconds: 0.2)]
        )
        XCTAssertEqual(exposed.handle(.timerFired, now: 1.2), [.acquirePin])
    }

    func testPolicyModesAndPerWindowOverrides() {
        // Focus-only ignores background hover completely.
        var focusOnly = HoverSizingStateMachine(policy: .focusOnly)
        XCTAssertEqual(
            focusOnly.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 0),
            []
        )
        XCTAssertEqual(focusOnly.state, .following)
        XCTAssertEqual(focusOnly.handle(.windowBecameKey, now: 1), [.acquirePin])
        XCTAssertEqual(focusOnly.state, .pinnedByFocus)

        // Always-pinned holds while visible, releases on occlusion, re-acquires when exposed.
        var always = HoverSizingStateMachine(policy: .alwaysPinned)
        XCTAssertEqual(
            always.handle(.policyChanged(.alwaysPinned), now: 0),
            [.acquirePin]
        )
        XCTAssertEqual(always.handle(.windowOccluded, now: 1), [.releasePin])
        XCTAssertEqual(
            always.handle(
                .occlusionExposed(
                    pointerInside: false,
                    isTopMost: false,
                    isInteractionSuppressed: false
                ),
                now: 2
            ),
            [.acquirePin]
        )

        // Per-window "Follow window size" override immediately releases and blocks key/hover pins.
        XCTAssertEqual(always.handle(.overrideChanged(.followWindowSize), now: 3), [.releasePin])
        XCTAssertEqual(always.handle(.windowBecameKey, now: 4), [])
        XCTAssertFalse(always.isPinHeld)

        // Per-window "Fit to window" override pins immediately even under Focus-only policy.
        XCTAssertEqual(focusOnly.handle(.windowResignedKey, now: 2), [.scheduleTimer(delaySeconds: 10)])
        XCTAssertEqual(focusOnly.handle(.timerFired, now: 12), [.releasePin])
        XCTAssertEqual(focusOnly.handle(.overrideChanged(.fitToWindow), now: 13), [.acquirePin])
        XCTAssertTrue(focusOnly.isPinHeld)
    }

    func testOcclusionPauseStateMachineFiveSecondGraceAndSleepWake() {
        var sm = OcclusionPauseStateMachine(pauseGraceSeconds: 5.0)
        XCTAssertEqual(sm.phase, .streaming)

        // Occluding arms 5s timer; returning within 5s cancels timer with zero SSH traffic.
        XCTAssertEqual(sm.handle(.becameOccluded, now: 10.0), [.schedulePauseTimer(delaySeconds: 5.0)])
        XCTAssertEqual(sm.handle(.becameVisible, now: 13.0), [.cancelPauseTimer])
        XCTAssertEqual(sm.phase, .streaming)

        // Occluding past 5s pauses output; becoming visible later resumes output.
        XCTAssertEqual(sm.handle(.becameOccluded, now: 20.0), [.schedulePauseTimer(delaySeconds: 5.0)])
        XCTAssertEqual(sm.handle(.timerFired, now: 25.0), [.pauseOutput])
        XCTAssertEqual(sm.phase, .pausedForOcclusion)
        XCTAssertEqual(sm.handle(.becameVisible, now: 40.0), [.resumeOutput])
        XCTAssertEqual(sm.phase, .streaming)

        // System sleep cancels pending grace timer. Early `.becameVisible` while still asleep or
        // awaiting `core.suspend()` is ignored until `systemDidWake` confirms wake readiness.
        XCTAssertEqual(sm.handle(.becameOccluded, now: 50.0), [.schedulePauseTimer(delaySeconds: 5.0)])
        XCTAssertEqual(sm.handle(.systemWillSleep, now: 51.0), [.cancelPauseTimer])
        XCTAssertEqual(sm.phase, .suspendedForSleep)
        XCTAssertEqual(sm.handle(.becameVisible, now: 99.0), [])
        XCTAssertEqual(sm.phase, .suspendedForSleep)

        // Waking while occluded enters `.awaitingVisibilityAfterWake` so becoming visible later
        // reconnects the closed lease instead of resuming a dead handle.
        XCTAssertEqual(sm.handle(.systemDidWake(isVisible: false), now: 100.0), [])
        XCTAssertEqual(sm.phase, .awaitingVisibilityAfterWake)
        XCTAssertEqual(sm.handle(.becameVisible, now: 105.0), [.reconnectAfterWake])
        XCTAssertEqual(sm.phase, .streaming)

        // Wake while visible immediately requests reconnect.
        XCTAssertEqual(sm.handle(.systemWillSleep, now: 106.0), [])
        XCTAssertEqual(sm.handle(.systemDidWake(isVisible: true), now: 110.0), [.reconnectAfterWake])
        XCTAssertEqual(sm.phase, .streaming)
    }

    func testCredentialSourceHandlesVaultPasswordsEphemeralCacheDeviceAndImportedKeys() throws {
        let vault = InMemorySecretVault()
        let creds = MacOSCredentialSource(vault: vault)

        // Missing password returns nil non-blockingly.
        XCTAssertNil(try creds.password(passwordId: "host-1"))

        // Ephemeral password overrides vault and clears cleanly.
        creds.cacheEphemeralPassword("temp-secret", forHostId: "host-1")
        XCTAssertEqual(try creds.password(passwordId: "host-1"), "temp-secret")
        creds.clearAllEphemeralPasswords()
        XCTAssertNil(try creds.password(passwordId: "host-1"))

        // Persisted password round-trips through vault.
        try vault.savePassword("saved-secret", hostId: "host-1")
        XCTAssertEqual(try creds.password(passwordId: "host-1"), "saved-secret")

        // Device key generates once, stays idempotent, and unseals cleanly.
        let devicePub = try creds.ensureDeviceKey(comment: "test-device")
        XCTAssertTrue(devicePub.hasPrefix("ssh-ed25519 "))
        XCTAssertEqual(try creds.ensureDeviceKey(comment: "ignored"), devicePub)
        let savedDeviceKey = try creds.key(keyId: "device")
        XCTAssertEqual(savedDeviceKey?.publicKey, devicePub)
        XCTAssertEqual(savedDeviceKey?.holding, .sealed)
        XCTAssertFalse(try creds.unseal(keyId: "device").isEmpty)

        // Importing under reserved "device" ID is refused.
        let fresh = try generateEd25519Key(comment: "imported")
        let pemText = String(decoding: fresh.privateKey, as: UTF8.self)
        XCTAssertThrowsError(try creds.importPrivateKey(keyId: "device", pemOrOpenSSHText: pemText))

        let imported = try creds.importPrivateKey(keyId: "work-key", pemOrOpenSSHText: pemText)
        XCTAssertEqual(imported.algorithm, "ssh-ed25519")
        XCTAssertEqual(try creds.key(keyId: "work-key")?.publicKey, imported.publicKey)
        XCTAssertEqual(try creds.unseal(keyId: "work-key"), fresh.privateKey)
        XCTAssertEqual(try vault.listKeyIds(), ["device", "work-key"])
    }
}
