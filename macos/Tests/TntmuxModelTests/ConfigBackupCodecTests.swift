import CryptoKit
import Foundation
import TntmuxModel
import XCTest

final class ConfigBackupCodecTests: XCTestCase {
    func testConnectionFingerprintMatchesExactSevenFieldSha256() {
        let host = SavedHost(
            id: "host-1",
            displayName: "Dev Box",
            address: "dev.example.ts.net",
            port: 22,
            user: "alice",
            authFlavor: .tailscaleSsh,
            passwordSaved: false,
            keyId: nil
        )
        let expectedJson =
            #"["host-1","dev.example.ts.net","22","alice","TAILSCALE_SSH",null,"false"]"#
        let expectedHash = SHA256.hash(data: Data(expectedJson.utf8))
            .map { String(format: "%02x", $0) }
            .joined()
        XCTAssertEqual(host.connectionFingerprint(), expectedHash)

        // Special JSON escape characters must be escaped identically to kotlinx.serialization.
        let special = SavedHost(
            id: #"h"1"#,
            displayName: "Quoted",
            address: #"a\b"#,
            port: 2222,
            user: "bob",
            authFlavor: .sshKey,
            passwordSaved: false,
            keyId: "key-1"
        )
        let expectedSpecial =
            #"["h\"1","a\\b","2222","bob","SSH_KEY","key-1","false"]"#
        let expectedSpecialHash = SHA256.hash(data: Data(expectedSpecial.utf8))
            .map { String(format: "%02x", $0) }
            .joined()
        XCTAssertEqual(special.connectionFingerprint(), expectedSpecialHash)
    }

    func testEncodeCanonicalizesForAndroidValidationAndExcludesSecrets() throws {
        let hosts = [
            SavedHost(
                id: "pw-1",
                displayName: "Build Server",
                address: "BUILD.Example.COM.",
                port: 2222,
                user: nil,
                authFlavor: .password,
                passwordSaved: false,
                barColor: "#5d86cf",
                keyId: "stale-key"
            ),
            SavedHost(
                id: "ts-1",
                displayName: "Alpha",
                address: "Alpha.Example.TS.Net",
                port: 22,
                user: "dev",
                authFlavor: .tailscaleSsh,
                favorite: true,
                passwordSaved: true,
                keyId: "stale-key-2"
            ),
        ]
        let windows = [
            SavedOpenWindow(
                id: "win-1",
                hostId: "ts-1",
                socketName: "",
                sessionId: "$3",
                sessionName: "main",
                windowId: 7,
                windowName: "editor\u{0007}bad",
                serverPid: 4242,
                serverStarted: 1_700_000_000,
                sessionCreated: 1_700_000_100,
                frameX: -2_000_000,
                frameY: 160,
                frameWidth: 50,
                frameHeight: 640,
                fontSizePoints: 14.0
            ),
            // Duplicate tile owner should not duplicate into workspace.tiles.
            SavedOpenWindow(
                id: "win-1",
                hostId: "ts-1",
                socketName: "",
                sessionId: "$3",
                sessionName: "main",
                windowId: 7,
                windowName: "editor",
                serverPid: 4242,
                serverStarted: 1_700_000_000,
                sessionCreated: 1_700_000_100
            ),
        ]
        let prefs = AppPreferences(
            sizingPolicy: .hoverAndFocus,
            hoverDebounceMillis: 250,
            releaseGraceSeconds: 15,
            capUnfocusedOutputTo30Fps: true,
            defaultFontSizePoints: 14.0,
            leftOptionBehavior: .meta,
            rightOptionBehavior: .macOS,
            autoSendCrashReports: true
        )

        let data = try ConfigBackupCodec.encode(
            hosts: hosts,
            windows: windows,
            preferences: prefs,
            defaultUser: "fallback_user"
        )
        let decoded = try ConfigBackupCodec.decode(data)

        XCTAssertEqual(decoded.format, "tntmux-config")
        XCTAssertEqual(decoded.schema, 1)
        XCTAssertEqual(decoded.hosts.schema, 1)
        XCTAssertEqual(decoded.workspace.schema, 3)
        XCTAssertEqual(decoded.preferences.schema, 1)

        // Favorites sort first matching Android's `sortedHosts`.
        XCTAssertEqual(decoded.hosts.hosts.first?.id, "ts-1")

        // Export never writes `autoSendCrashReports: true`, canonicalizes PASSWORD/TAILSCALE_SSH
        // fields, normalizes addresses/barColor, and fills missing user before fingerprinting.
        XCTAssertFalse(decoded.preferences.autoSendCrashReports)
        let exportedPw = try XCTUnwrap(decoded.hosts.hosts.first { $0.id == "pw-1" })
        XCTAssertEqual(exportedPw.address, "build.example.com")
        XCTAssertEqual(exportedPw.user, "fallback_user")
        XCTAssertTrue(exportedPw.passwordSaved)
        XCTAssertNil(exportedPw.keyId)
        XCTAssertEqual(exportedPw.barColor, "#5D86CF")

        let exportedTs = try XCTUnwrap(decoded.hosts.hosts.first { $0.id == "ts-1" })
        XCTAssertEqual(exportedTs.address, "alpha.example.ts.net")
        XCTAssertFalse(exportedTs.passwordSaved)
        XCTAssertNil(exportedTs.keyId)

        // Export deduplicates tiles, clamps Android TileRect bounds, and strips unsafe names.
        XCTAssertEqual(decoded.workspace.tiles.count, 1)
        XCTAssertEqual(decoded.workspace.tiles[0].hostFingerprint, exportedTs.connectionFingerprint())
        XCTAssertEqual(decoded.workspace.tiles[0].bounds?.x, -1_000_000)
        XCTAssertEqual(decoded.workspace.tiles[0].bounds?.width, 320)
        XCTAssertEqual(decoded.workspace.tiles[0].sessionName, "main")
        XCTAssertNil(decoded.workspace.tiles[0].windowName)
    }

    func testDecodeAndroidGoldenJsonAndConvertTiles() throws {
        let androidHost = SavedHost(
            id: "android-h1",
            displayName: "Workstation",
            address: "ws.tail.ts.net",
            port: 22,
            user: "alice",
            authFlavor: .tailscaleSsh
        )
        let fp = androidHost.connectionFingerprint()
        let androidJson = """
            {
              "format": "tntmux-config",
              "schema": 1,
              "hosts": {
                "schema": 1,
                "hosts": [
                  {
                    "id": "android-h1",
                    "displayName": "Workstation",
                    "address": "ws.tail.ts.net",
                    "port": 22,
                    "user": "alice",
                    "authFlavor": "TAILSCALE_SSH",
                    "favorite": true,
                    "passwordSaved": false
                  }
                ]
              },
              "workspace": {
                "schema": 3,
                "tiles": [
                  {
                    "id": "tile-ok",
                    "hostId": "android-h1",
                    "hostFingerprint": "\(fp)",
                    "sessionId": 4,
                    "identity": {
                      "serverPid": 111,
                      "serverStarted": 222,
                      "sessionCreated": 333
                    },
                    "windowId": 2,
                    "bounds": { "x": 100, "y": 150, "width": 840, "height": 520 },
                    "sessionName": "code",
                    "windowName": "zsh"
                  },
                  {
                    "id": "tile-bad-fp",
                    "hostId": "android-h1",
                    "hostFingerprint": "0000000000000000000000000000000000000000000000000000000000000000",
                    "sessionId": 5,
                    "identity": {
                      "serverPid": 111,
                      "serverStarted": 222,
                      "sessionCreated": 333
                    },
                    "windowId": 3
                  }
                ],
                "autoResume": true,
                "viewport": { "panX": 0, "panY": 0, "zoom": 1.0 }
              },
              "preferences": {
                "schema": 1,
                "scaleTilesOnResize": false,
                "limitOutputFrameRate": true,
                "recognizePrograms": true,
                "windowSizing": {
                  "mode": "FOCUS_ONLY",
                  "minViewportAreaPercent": 50,
                  "offscreenReleaseSeconds": 120
                },
                "autoSendCrashReports": true
              }
            }
            """

        let doc = try ConfigBackupCodec.decode(Data(androidJson.utf8))
        let plan = try ConfigBackupCodec.planImport(
            doc,
            mode: .replace,
            existingHosts: [],
            existingWindows: [],
            existingPreferences: AppPreferences(autoSendCrashReports: true)
        )

        XCTAssertEqual(plan.hosts.count, 1)
        XCTAssertEqual(plan.hosts[0].id, "android-h1")
        // Stale tile with mismatched hostFingerprint is skipped; matching tile converts cleanly.
        XCTAssertEqual(plan.windows.count, 1)
        XCTAssertEqual(plan.windows[0].sessionId, "$4")
        XCTAssertEqual(plan.windows[0].windowId, 2)
        XCTAssertEqual(plan.windows[0].windowName, "zsh")
        XCTAssertEqual(plan.preferences.sizingPolicy, .focusOnly)
        XCTAssertTrue(plan.preferences.capUnfocusedOutputTo30Fps)
        // Replace mode always resets automatic crash reporting off.
        XCTAssertFalse(plan.preferences.autoSendCrashReports)
    }

    func testPlanImportRemapsIdsPreservesCustomMergePreferencesAndDeduplicatesWindowIds() throws {
        let existingPw = SavedHost(
            id: "shared-id",
            displayName: "Existing PW",
            address: "old.example.com",
            port: 22,
            user: "admin",
            authFlavor: .password,
            passwordSaved: true
        )
        let importedDifferentTargetSameId = SavedHost(
            id: "shared-id",
            displayName: "Imported PW",
            address: "new.example.com",
            port: 22,
            user: "admin",
            authFlavor: .password,
            passwordSaved: true
        )
        let importedWin = SavedOpenWindow(
            id: "w1",
            hostId: "shared-id",
            sessionId: "$1",
            sessionName: "s1",
            windowId: 1,
            windowName: "bash"
        )
        let data = try ConfigBackupCodec.encode(
            hosts: [importedDifferentTargetSameId],
            windows: [importedWin],
            preferences: AppPreferences(sizingPolicy: .focusOnly, defaultFontSizePoints: 16.0)
        )
        let doc = try ConfigBackupCodec.decode(data)

        // Replace with DIFFERENT target must remap PASSWORD host ID so it cannot inherit Keychain secret.
        let replaceDiff = try ConfigBackupCodec.planImport(
            doc,
            mode: .replace,
            existingHosts: [existingPw],
            existingWindows: [],
            existingPreferences: AppPreferences(autoSendCrashReports: true),
            idGenerator: { "fresh-pw-id" }
        )
        XCTAssertEqual(replaceDiff.hosts[0].id, "fresh-pw-id")
        XCTAssertFalse(replaceDiff.hosts[0].passwordSaved)
        XCTAssertEqual(replaceDiff.windows[0].hostId, "fresh-pw-id")
        XCTAssertFalse(replaceDiff.preferences.autoSendCrashReports)

        // Replace where a non-PASSWORD host collides with an existing PASSWORD host ID must also
        // remap the imported host's ID so the old Keychain password cannot remain attached.
        let collidingTailscale = SavedHost(
            id: "shared-id",
            displayName: "Tailnet Box",
            address: "box.tail.ts.net",
            port: 22,
            user: "alice",
            authFlavor: .tailscaleSsh
        )
        let tsData = try ConfigBackupCodec.encode(
            hosts: [collidingTailscale],
            windows: [importedWin],
            preferences: AppPreferences()
        )
        let tsDoc = try ConfigBackupCodec.decode(tsData)
        let replaceNonPwCollision = try ConfigBackupCodec.planImport(
            tsDoc,
            mode: .replace,
            existingHosts: [existingPw],
            existingWindows: [],
            existingPreferences: AppPreferences(),
            idGenerator: { "fresh-ts-id" }
        )
        XCTAssertEqual(replaceNonPwCollision.hosts[0].id, "fresh-ts-id")
        XCTAssertEqual(replaceNonPwCollision.windows[0].hostId, "fresh-ts-id")

        // Replace with IDENTICAL id + target + PASSWORD preserves existing ID and passwordSaved.
        let sameTargetData = try ConfigBackupCodec.encode(
            hosts: [existingPw],
            windows: [importedWin],
            preferences: AppPreferences()
        )
        let sameTargetDoc = try ConfigBackupCodec.decode(sameTargetData)
        let replaceSame = try ConfigBackupCodec.planImport(
            sameTargetDoc,
            mode: .replace,
            existingHosts: [existingPw],
            existingWindows: [],
            existingPreferences: AppPreferences(autoSendCrashReports: true)
        )
        XCTAssertEqual(replaceSame.hosts[0].id, "shared-id")
        XCTAssertTrue(replaceSame.hosts[0].passwordSaved)

        // Merge preserves customized local preferences AND local `autoSendCrashReports == true`,
        // and regenerates colliding SavedOpenWindow.id values.
        let customLocalPrefs = AppPreferences(
            sizingPolicy: .alwaysPinned,
            defaultFontSizePoints: 18.0,
            leftOptionBehavior: .macOS,
            autoSendCrashReports: true
        )
        let existingWin = SavedOpenWindow(
            id: "w1",
            hostId: existingPw.id,
            sessionId: "$9",
            sessionName: "old",
            windowId: 9,
            windowName: "zsh"
        )
        var counter = 0
        let merged = try ConfigBackupCodec.planImport(
            doc,
            mode: .merge,
            existingHosts: [existingPw],
            existingWindows: [existingWin],
            existingPreferences: customLocalPrefs,
            idGenerator: {
                counter += 1
                return "gen-\(counter)"
            }
        )
        XCTAssertEqual(merged.hosts.count, 2)
        XCTAssertEqual(merged.preferences, customLocalPrefs)
        XCTAssertEqual(merged.windows.count, 2)
        XCTAssertEqual(Set(merged.windows.map(\.id)).count, 2)

        // Merge adopts imported preferences when local preferences are still defaults (still keeping
        // local `autoSendCrashReports`).
        let mergedFromDefaults = try ConfigBackupCodec.planImport(
            doc,
            mode: .merge,
            existingHosts: [],
            existingWindows: [],
            existingPreferences: AppPreferences(autoSendCrashReports: true),
            idGenerator: { "def-gen" }
        )
        XCTAssertEqual(mergedFromDefaults.preferences.sizingPolicy, .focusOnly)
        XCTAssertEqual(mergedFromDefaults.preferences.defaultFontSizePoints, 16.0)
        XCTAssertTrue(mergedFromDefaults.preferences.autoSendCrashReports)
    }

    func testDecodeRejectsDeviceKeyIdFloatSchemaAndMalformedPayloads() throws {
        // Reserved keyId == "device" must be rejected.
        let badDeviceKey = """
            {
              "format": "tntmux-config",
              "schema": 1,
              "hosts": {
                "schema": 1,
                "hosts": [
                  {
                    "id": "h1",
                    "displayName": "Bad",
                    "address": "example.com",
                    "port": 22,
                    "authFlavor": "SSH_KEY",
                    "keyId": "device"
                  }
                ]
              },
              "workspace": { "schema": 3, "tiles": [] },
              "preferences": { "schema": 1 }
            }
            """
        XCTAssertThrowsError(try ConfigBackupCodec.decode(Data(badDeviceKey.utf8))) { err in
            guard case ConfigBackupError.invalidHosts = err else {
                XCTFail("Expected invalidHosts, got \(err)")
                return
            }
        }

        // Wrong format
        XCTAssertThrowsError(
            try ConfigBackupCodec.decode(Data(#"{"format":"other","schema":1}"#.utf8))
        ) { err in
            XCTAssertEqual(err as? ConfigBackupError, .unsupportedFormat)
        }

        // Boolean true and float 1.5 must both fail as unsupportedSchema.
        XCTAssertThrowsError(
            try ConfigBackupCodec.decode(Data(#"{"format":"tntmux-config","schema":true}"#.utf8))
        ) { err in
            XCTAssertEqual(err as? ConfigBackupError, .unsupportedSchema)
        }
        XCTAssertThrowsError(
            try ConfigBackupCodec.decode(Data(#"{"format":"tntmux-config","schema":1.5}"#.utf8))
        ) { err in
            XCTAssertEqual(err as? ConfigBackupError, .unsupportedSchema)
        }

        // Invalid UTF-8
        XCTAssertThrowsError(try ConfigBackupCodec.decode(Data([0xFF, 0xFE]))) { err in
            XCTAssertEqual(err as? ConfigBackupError, .invalidUtf8)
        }

        // Oversized (> 2 MiB)
        let huge = Data(repeating: 0x20, count: ConfigBackupConstants.maxBackupBytes + 1)
        XCTAssertThrowsError(try ConfigBackupCodec.decode(huge)) { err in
            XCTAssertEqual(err as? ConfigBackupError, .tooLarge)
        }
    }
}
