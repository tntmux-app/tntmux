import Foundation
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import XCTest

final class HoverSizingAndPowerTests: XCTestCase {
    func testBackgroundHoverTopMostDebounceYieldsWithoutReleasingAndReclaimsOnReturn() {
        var sm = HoverSizingStateMachine(
            policy: .hoverAndFocus,
            overrideMode: .followPolicy,
            hoverDebounceMillis: 200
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
        XCTAssertFalse(sm.hasClaimedRemoteSize)

        // Sustained top-most hover acquires pin at t = 2.2s without stealing keyboard focus.
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 2.0),
            [.scheduleTimer(delaySeconds: 0.2)]
        )
        XCTAssertEqual(sm.handle(.timerFired, now: 2.2), [.acquirePin])
        XCTAssertEqual(sm.state, .pinnedByHover)
        XCTAssertTrue(sm.isPinHeld)
        XCTAssertTrue(sm.hasClaimedRemoteSize)
        XCTAssertFalse(sm.isKey)

        // Leaving hover yields immediately with ZERO timers and ZERO release commands so tmux
        // keeps our size while still allowing another session to resize it.
        XCTAssertEqual(sm.handle(.pointerExited, now: 3.0), [])
        XCTAssertEqual(sm.state, .following)
        XCTAssertFalse(sm.isPinHeld)
        XCTAssertTrue(sm.hasClaimedRemoteSize)

        // Returning hover later debounces and re-issues `.acquirePin` so any resize made by
        // another session is reclaimed cleanly (while unchanged sizes are skipped by the model).
        XCTAssertEqual(
            sm.handle(.pointerEntered(isTopMost: true, isInteractionSuppressed: false), now: 15.0),
            [.scheduleTimer(delaySeconds: 0.2)]
        )
        XCTAssertEqual(sm.handle(.timerFired, now: 15.2), [.acquirePin])
        XCTAssertEqual(sm.state, .pinnedByHover)
        XCTAssertTrue(sm.isPinHeld)
    }

    func testHoverAndFocusHandoffYieldsOnHideAndReleasesOnSleepCloseOrQuit() {
        var sm = HoverSizingStateMachine(
            policy: .hoverAndFocus,
            overrideMode: .followPolicy,
            hoverDebounceMillis: 200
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

        // Minimizing, occluding, display sleep, and screen lock yield without releasing remote
        // tmux size (canceling any pending hover timer).
        for yieldEvent in [
            HoverSizingEvent.windowMinimized,
            .windowOccluded,
            .displaySlept,
            .screenLocked,
        ] {
            var local = HoverSizingStateMachine(policy: .hoverAndFocus)
            _ = local.handle(.windowBecameKey, now: 0)
            XCTAssertTrue(local.isPinHeld)
            XCTAssertTrue(local.hasClaimedRemoteSize)
            XCTAssertEqual(local.handle(yieldEvent, now: 1), [], "Expected yield for \(yieldEvent)")
            XCTAssertEqual(local.state, .following)
            XCTAssertFalse(local.isPinHeld)
            XCTAssertTrue(local.hasClaimedRemoteSize)
        }

        // System sleep, window close, and app quit release back to `window-size latest` even if
        // the window had already yielded after hover/focus exited.
        for releaseEvent in [
            HoverSizingEvent.systemWillSleep,
            .windowClosed,
            .appWillTerminate,
        ] {
            var local = HoverSizingStateMachine(policy: .hoverAndFocus)
            _ = local.handle(.windowBecameKey, now: 0)
            XCTAssertEqual(local.handle(.windowResignedKey, now: 1), [])
            XCTAssertFalse(local.isPinHeld)
            XCTAssertTrue(local.hasClaimedRemoteSize)
            let cmds = local.handle(releaseEvent, now: 2)
            XCTAssertEqual(cmds, [.releasePin], "Expected release for \(releaseEvent)")
            XCTAssertEqual(local.state, .following)
            XCTAssertFalse(local.isPinHeld)
            XCTAssertFalse(local.hasClaimedRemoteSize)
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

        // Waking while occluded with `isKey == true` re-acquires immediately once exposed.
        var wakeExposed = HoverSizingStateMachine(policy: .hoverAndFocus, hoverDebounceMillis: 200)
        XCTAssertEqual(wakeExposed.handle(.systemDidWake(isVisible: false, isKey: true), now: 0), [])
        XCTAssertFalse(wakeExposed.isPinHeld)
        XCTAssertEqual(
            wakeExposed.handle(
                .occlusionExposed(
                    pointerInside: false,
                    isTopMost: false,
                    isInteractionSuppressed: false
                ),
                now: 1.0
            ),
            [.acquirePin]
        )
        XCTAssertEqual(wakeExposed.state, .pinnedByFocus)
        XCTAssertTrue(wakeExposed.isPinHeld)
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

        // Always-pinned yields on occlusion without releasing, then re-acquires when exposed.
        var always = HoverSizingStateMachine(policy: .alwaysPinned)
        XCTAssertEqual(
            always.handle(.policyChanged(.alwaysPinned), now: 0),
            [.acquirePin]
        )
        XCTAssertEqual(always.handle(.windowOccluded, now: 1), [])
        XCTAssertFalse(always.isPinHeld)
        XCTAssertTrue(always.hasClaimedRemoteSize)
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

        // Per-window "Follow window size" override releases back to `window-size latest` and
        // blocks key/hover pins, even when triggered after yielding.
        XCTAssertEqual(always.handle(.windowOccluded, now: 2.5), [])
        XCTAssertEqual(always.handle(.overrideChanged(.followWindowSize), now: 3), [.releasePin])
        XCTAssertFalse(always.hasClaimedRemoteSize)
        XCTAssertEqual(always.handle(.windowBecameKey, now: 4), [])
        XCTAssertFalse(always.isPinHeld)

        // Resigning key under Focus-only yields with zero timers/commands; "Fit to window"
        // re-acquires immediately.
        XCTAssertEqual(focusOnly.handle(.windowResignedKey, now: 2), [])
        XCTAssertEqual(focusOnly.state, .following)
        XCTAssertFalse(focusOnly.isPinHeld)
        XCTAssertTrue(focusOnly.hasClaimedRemoteSize)
        XCTAssertEqual(focusOnly.handle(.overrideChanged(.fitToWindow), now: 3), [.acquirePin])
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
