import AppKit
import Foundation
import TntmuxApp
import TntmuxModel
import TntmuxWorkspace
import XCTest

final class TerminalWindowControllerTests: XCTestCase {
    @MainActor
    func testTerminalWindowKeepsWidthAcrossLayoutBannerChangesAndZoom() throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.prohibited)

        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent(
            "tntmux-app-test-\(UUID().uuidString)",
            isDirectory: true
        )
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let paths = AppPaths(
            appSupportDir: tempDir,
            homeDir: tempDir
        )
        let coreService = try DesktopCoreService(paths: paths, enableTailnetVerifier: false)
        defer { coreService.shutdown() }

        let host = SavedHost(
            id: "host-1",
            displayName: "devbox",
            address: "127.0.0.1",
            port: 22,
            authFlavor: .tailscaleSsh
        )
        let initialFrame = NSRect(x: 100, y: 100, width: 640, height: 420)
        let controller = TerminalWindowController(
            coreService: coreService,
            host: host,
            sessionId: "$1",
            sessionName: "main",
            windowId: 1,
            windowName: "shell",
            expectedIdentity: nil,
            preferences: AppPreferences(),
            frame: initialFrame
        )
        defer {
            controller.detachAndTeardown()
            controller.window?.close()
        }

        let window = try XCTUnwrap(controller.window)

        XCTAssertEqual(window.minSize.width, ScreenFrameClamping.minWidth, accuracy: 0.5)
        XCTAssertEqual(window.minSize.height, ScreenFrameClamping.minHeight, accuracy: 0.5)

        // Initial layout with the empty banner must not collapse the window width to zero.
        window.layoutIfNeeded()
        XCTAssertEqual(window.frame.width, initialFrame.width, accuracy: 1.0)
        XCTAssertEqual(window.frame.height, initialFrame.height, accuracy: 1.0)
        XCTAssertEqual(controller.terminalView.bounds.width, initialFrame.width, accuracy: 1.0)
        XCTAssertGreaterThan(controller.terminalView.bounds.height, 300.0)
        if let metalHost = controller.terminalView.metalHost {
            XCTAssertGreaterThan(metalHost.metalLayer.drawableSize.width, 100.0)
            XCTAssertGreaterThan(metalHost.metalLayer.drawableSize.height, 100.0)
        }

        // Showing an error banner and returning to disconnected/empty must immediately update
        // terminalView height while preserving window width.
        let fullTerminalHeight = controller.terminalView.bounds.height
        controller.model.reportError(
            "Temporary connection error with a long diagnostic message that should not widen the window"
        )
        XCTAssertEqual(window.frame.width, initialFrame.width, accuracy: 1.0)
        XCTAssertEqual(controller.terminalView.bounds.width, initialFrame.width, accuracy: 1.0)
        XCTAssertEqual(controller.terminalView.bounds.height, fullTerminalHeight - 34.0, accuracy: 1.0)

        controller.model.disconnect()
        XCTAssertEqual(window.frame.width, initialFrame.width, accuracy: 1.0)
        XCTAssertEqual(controller.terminalView.bounds.width, initialFrame.width, accuracy: 1.0)
        XCTAssertEqual(controller.terminalView.bounds.height, fullTerminalHeight, accuracy: 1.0)

        // Maximizing (zooming) the window must expand width as well as height.
        window.zoom(nil)
        window.layoutIfNeeded()
        XCTAssertGreaterThanOrEqual(window.frame.width, initialFrame.width)
        XCTAssertEqual(controller.terminalView.bounds.width, window.frame.width, accuracy: 1.0)
        XCTAssertGreaterThanOrEqual(controller.terminalView.bounds.height, fullTerminalHeight)
    }
}
