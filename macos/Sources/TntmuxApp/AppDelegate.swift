import AppKit
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var flavor: BundleFlavor = .dev
    private var coreService: DesktopCoreService?
    private var preferences = AppPreferences()
    private var connectionsWindow: NSWindow?
    private var connectionsViewModel: ConnectionsManagerViewModel?
    private var openTerminals: [TerminalWindowController.WindowTargetKey: TerminalWindowController] =
        [:]

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Standalone windows per tmux window; never merge windows into native macOS tabs.
        NSWindow.allowsAutomaticWindowTabbing = false

        flavor = BundleFlavor.from(bundleIdentifier: Bundle.main.bundleIdentifier)
        installMainMenu()

        let paths = AppPaths.standard(flavor: flavor)
        if let service = try? DesktopCoreService(paths: paths) {
            coreService = service
            connectionsViewModel = ConnectionsManagerViewModel(coreService: service)
        }

        openConnectionsWindow()
        NSApp.activate()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        // Closing the last window keeps TNTmux available in the Dock with zero active SSH leases.
        false
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool)
        -> Bool
    {
        if !flag {
            openConnectionsWindow()
        }
        return true
    }

    func applicationWillTerminate(_ notification: Notification) {
        for controller in openTerminals.values {
            controller.detachAndTeardown()
        }
        openTerminals.removeAll()
        coreService?.shutdown()
        coreService = nil
    }

    // MARK: - Window opening and actions

    @objc func openConnectionsWindow(_ sender: Any? = nil) {
        if let existing = connectionsWindow {
            existing.makeKeyAndOrderFront(nil)
            return
        }
        guard let viewModel = connectionsViewModel else { return }

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 780, height: 500),
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.tabbingMode = .disallowed
        window.isReleasedWhenClosed = false
        window.title =
            flavor.isAlpha
            ? "\(flavor.displayName) — Connections (Alpha)" : "\(flavor.displayName) — Connections"
        window.center()

        let rootView = ConnectionsWindowView(
            flavor: flavor,
            viewModel: viewModel,
            onOpenWindow: { [weak self] host, session, win in
                self?.openOrFocusTerminalWindow(host: host, session: session, window: win)
            }
        )
        window.contentView = NSHostingView(rootView: rootView)
        window.makeKeyAndOrderFront(nil)
        connectionsWindow = window
    }

    private func openOrFocusTerminalWindow(
        host: SavedHost,
        session: SessionInfo,
        window: WindowInfo
    ) {
        guard let coreService else { return }
        let sessionId = "$\(session.id)"
        let key = TerminalWindowController.WindowTargetKey(
            hostId: host.id,
            socketName: host.socketName,
            sessionId: sessionId,
            windowId: window.id
        )
        if let existing = openTerminals[key] {
            existing.window?.makeKeyAndOrderFront(nil)
            return
        }

        let controller = TerminalWindowController(
            coreService: coreService,
            host: host,
            sessionId: sessionId,
            sessionName: session.name,
            windowId: window.id,
            windowName: window.name,
            expectedIdentity: session.identity,
            preferences: preferences
        )
        controller.onWindowWillClose = { [weak self] closedKey in
            self?.openTerminals.removeValue(forKey: closedKey)
        }
        controller.onRequestOpenConnections = { [weak self] in
            self?.openConnectionsWindow()
        }
        openTerminals[key] = controller
        controller.showAndConnect()
    }

    private var activeTerminalController: TerminalWindowController? {
        guard let keyWindow = NSApp.keyWindow else { return nil }
        return openTerminals.values.first { $0.window === keyWindow }
    }

    @objc private func increaseFontSize(_ sender: Any?) {
        activeTerminalController?.adjustFontSize(delta: 1.0)
    }

    @objc private func decreaseFontSize(_ sender: Any?) {
        activeTerminalController?.adjustFontSize(delta: -1.0)
    }

    @objc private func resetFontSize(_ sender: Any?) {
        activeTerminalController?.resetFontSize(to: CGFloat(preferences.defaultFontSizePoints))
    }

    @objc private func splitPaneBeside(_ sender: Any?) {
        activeTerminalController?.splitPaneBeside()
    }

    @objc private func splitPaneBelow(_ sender: Any?) {
        activeTerminalController?.splitPaneBelow()
    }

    @objc private func toggleZoomPane(_ sender: Any?) {
        activeTerminalController?.toggleZoomPane()
    }

    @objc private func renameActiveWindow(_ sender: Any?) {
        activeTerminalController?.promptRenameWindow()
    }

    @objc private func killActivePane(_ sender: Any?) {
        activeTerminalController?.killActivePane()
    }

    // MARK: - Native Menu Bar

    private func installMainMenu() {
        let mainMenu = NSMenu()

        let appItem = NSMenuItem()
        mainMenu.addItem(appItem)
        let appMenu = NSMenu()
        let aboutTitle =
            flavor.isAlpha ? "About \(flavor.displayName) (Alpha)" : "About \(flavor.displayName)"
        appMenu.addItem(
            withTitle: aboutTitle,
            action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)),
            keyEquivalent: ""
        )
        appMenu.addItem(.separator())
        appMenu.addItem(
            withTitle: "Quit \(flavor.displayName)",
            action: #selector(NSApplication.terminate(_:)),
            keyEquivalent: "q"
        )
        appItem.submenu = appMenu

        let fileItem = NSMenuItem()
        mainMenu.addItem(fileItem)
        let fileMenu = NSMenu(title: "File")
        let connMenuItem = fileMenu.addItem(
            withTitle: "Connections & Sessions",
            action: #selector(openConnectionsWindow(_:)),
            keyEquivalent: "n"
        )
        connMenuItem.target = self
        fileMenu.addItem(
            withTitle: "Close Window",
            action: #selector(NSWindow.performClose(_:)),
            keyEquivalent: "w"
        )
        fileItem.submenu = fileMenu

        let editItem = NSMenuItem()
        mainMenu.addItem(editItem)
        let editMenu = NSMenu(title: "Edit")
        editMenu.addItem(
            withTitle: "Copy",
            action: #selector(TntmuxTerminalView.copy(_:)),
            keyEquivalent: "c"
        )
        editMenu.addItem(
            withTitle: "Paste",
            action: #selector(TntmuxTerminalView.paste(_:)),
            keyEquivalent: "v"
        )
        editMenu.addItem(
            withTitle: "Select All",
            action: #selector(NSResponder.selectAll(_:)),
            keyEquivalent: "a"
        )
        editItem.submenu = editMenu

        let viewItem = NSMenuItem()
        mainMenu.addItem(viewItem)
        let viewMenu = NSMenu(title: "View")
        let biggerItem = viewMenu.addItem(
            withTitle: "Bigger Font",
            action: #selector(increaseFontSize(_:)),
            keyEquivalent: "+"
        )
        biggerItem.target = self
        let smallerItem = viewMenu.addItem(
            withTitle: "Smaller Font",
            action: #selector(decreaseFontSize(_:)),
            keyEquivalent: "-"
        )
        smallerItem.target = self
        let resetItem = viewMenu.addItem(
            withTitle: "Actual Size",
            action: #selector(resetFontSize(_:)),
            keyEquivalent: "0"
        )
        resetItem.target = self
        viewItem.submenu = viewMenu

        let paneItem = NSMenuItem()
        mainMenu.addItem(paneItem)
        let paneMenu = NSMenu(title: "Pane")
        let splitRight = paneMenu.addItem(
            withTitle: "Split Right",
            action: #selector(splitPaneBeside(_:)),
            keyEquivalent: "d"
        )
        splitRight.target = self
        let splitDown = NSMenuItem(
            title: "Split Down",
            action: #selector(splitPaneBelow(_:)),
            keyEquivalent: "D"
        )
        splitDown.keyEquivalentModifierMask = [.command, .shift]
        splitDown.target = self
        paneMenu.addItem(splitDown)
        let zoomItem = NSMenuItem(
            title: "Toggle Zoom Pane",
            action: #selector(toggleZoomPane(_:)),
            keyEquivalent: "\r"
        )
        zoomItem.keyEquivalentModifierMask = [.command, .shift]
        zoomItem.target = self
        paneMenu.addItem(zoomItem)
        paneMenu.addItem(.separator())
        let renameItem = paneMenu.addItem(
            withTitle: "Rename Window…",
            action: #selector(renameActiveWindow(_:)),
            keyEquivalent: ""
        )
        renameItem.target = self
        let killItem = paneMenu.addItem(
            withTitle: "Close Pane",
            action: #selector(killActivePane(_:)),
            keyEquivalent: ""
        )
        killItem.target = self
        paneItem.submenu = paneMenu

        let windowItem = NSMenuItem()
        mainMenu.addItem(windowItem)
        let windowMenu = NSMenu(title: "Window")
        windowMenu.addItem(
            withTitle: "Minimize",
            action: #selector(NSWindow.performMiniaturize(_:)),
            keyEquivalent: "m"
        )
        windowItem.submenu = windowMenu

        NSApp.mainMenu = mainMenu
        NSApp.windowsMenu = windowMenu
    }
}
