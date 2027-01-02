import CoreGraphics
import Foundation
import TntmuxModel
import XCTest

final class StorageAndVaultTests: XCTestCase {
    func testHostCatalogOpenWindowsAndPreferencesAtomicRoundTrips() throws {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-store-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let hostStore = HostCatalogStore(fileURL: dir.appendingPathComponent("hosts.json"))
        let hosts = [
            SavedHost(
                id: "h1",
                displayName: "Devbox",
                address: "devbox.tail.ts.net",
                port: 22,
                user: "alice",
                authFlavor: .tailscaleSsh,
                identityAgent: "/tmp/agent.sock"
            ),
            // Duplicate id is deduplicated cleanly.
            SavedHost(
                id: "h1",
                displayName: "Duplicate",
                address: "dup.internal"
            ),
            SavedHost(
                id: "h2",
                displayName: "Prod",
                address: "prod.example.com",
                port: 2222,
                user: "ops",
                authFlavor: .password,
                passwordSaved: true,
                socketName: "work"
            ),
        ]
        try hostStore.save(hosts)
        let loadedHosts = try hostStore.load()
        XCTAssertEqual(loadedHosts.count, 2)
        XCTAssertEqual(loadedHosts[0].displayName, "Devbox")
        XCTAssertEqual(loadedHosts[0].identityAgent, "/tmp/agent.sock")
        XCTAssertEqual(loadedHosts[1].socketName, "work")

        let winStore = OpenWindowStore(fileURL: dir.appendingPathComponent("windows.json"))
        let windows = [
            SavedOpenWindow(
                id: "w1",
                hostId: "h1",
                socketName: "",
                sessionId: "$0",
                sessionName: "main",
                windowId: 3,
                windowName: "editor",
                serverPid: 4242,
                serverStarted: 1_700_000_000,
                sessionCreated: 1_700_000_100,
                frameX: 100,
                frameY: 120,
                frameWidth: 960,
                frameHeight: 640,
                fontSizePoints: 14.0
            ),
        ]
        try winStore.save(windows)
        let loadedWindows = try winStore.load()
        XCTAssertEqual(loadedWindows, windows)

        let prefStore = PreferencesStore(fileURL: dir.appendingPathComponent("preferences.json"))
        let prefs = AppPreferences(
            sizingPolicy: .focusOnly,
            hoverDebounceMillis: 350,
            releaseGraceSeconds: 15,
            capUnfocusedOutputTo30Fps: false,
            defaultFontSizePoints: 15.0,
            leftOptionBehavior: .meta,
            rightOptionBehavior: .meta,
            autoSendCrashReports: false
        )
        try prefStore.save(prefs)
        XCTAssertEqual(try prefStore.load(), prefs)
    }

    func testScreenFrameClampingKeepsOffscreenWindowsVisibleOnActiveDisplays() {
        let primary = CGRect(x: 0, y: 25, width: 1512, height: 957)
        let external = CGRect(x: 1512, y: 0, width: 2560, height: 1440)

        // Window on disconnected external monitor clamps cleanly onto primary display.
        let disconnectedFrame = CGRect(x: 2000, y: 300, width: 900, height: 600)
        let clampedPrimary = ScreenFrameClamping.clamp(disconnectedFrame, screens: [primary])
        XCTAssertTrue(primary.contains(clampedPrimary))
        XCTAssertEqual(clampedPrimary.width, 900)
        XCTAssertEqual(clampedPrimary.height, 600)

        // When external monitor is connected, window stays on the external monitor.
        let onExternal = ScreenFrameClamping.clamp(disconnectedFrame, screens: [primary, external])
        XCTAssertEqual(onExternal, disconnectedFrame)

        // Tiny or oversized frames clamp within display bounds and minimum size.
        let tiny = ScreenFrameClamping.clamp(
            CGRect(x: -500, y: -500, width: 50, height: 40),
            screens: [primary]
        )
        XCTAssertEqual(tiny.width, ScreenFrameClamping.minWidth)
        XCTAssertEqual(tiny.height, ScreenFrameClamping.minHeight)
        XCTAssertEqual(tiny.minX, primary.minX)
        XCTAssertEqual(tiny.minY, primary.minY)

        // Non-finite frames fall back safely.
        let fallback = CGRect(x: 140, y: 140, width: 920, height: 600)
        let bad = ScreenFrameClamping.clamp(
            CGRect(x: CGFloat.nan, y: 0, width: 800, height: 500),
            screens: [primary],
            fallback: fallback
        )
        XCTAssertEqual(bad, fallback)
    }
}
