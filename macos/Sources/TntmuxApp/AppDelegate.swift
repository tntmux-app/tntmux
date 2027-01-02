import AppKit
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var flavor: BundleFlavor = .dev
    private var appPaths: AppPaths?
    private var hostStore: HostCatalogStore?
    private var windowStore: OpenWindowStore?
    private var preferencesStore: PreferencesStore?
    private var credentialSource: MacOSCredentialSource?
    private var coreService: DesktopCoreService?
    private var powerMonitor: PowerAndOcclusionMonitor?

    private var preferences = AppPreferences()
    private var savedHosts: [SavedHost] = []
    private var connectionsWindow: NSWindow?
    private var connectionsViewModel: ConnectionsManagerViewModel?
    private var openTerminals: [TerminalWindowController.WindowTargetKey: TerminalWindowController] =
        [:]
    private var openTerminalOrder: [TerminalWindowController.WindowTargetKey] = []
    private var isRestoringWindows: Bool = false
    private var pendingPersistWorkItem: DispatchWorkItem?
    private var suspendTask: Task<Bool, Never>?
    private var sleepEpoch: UInt64 = 0

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Standalone windows per tmux window; never merge windows into native macOS tabs.
        NSWindow.allowsAutomaticWindowTabbing = false

        flavor = BundleFlavor.from(bundleIdentifier: Bundle.main.bundleIdentifier)
        installMainMenu()

        let paths = AppPaths.standard(flavor: flavor)
        self.appPaths = paths
        let hStore = HostCatalogStore(fileURL: paths.hostsFile)
        let wStore = OpenWindowStore(fileURL: paths.windowsFile)
        let pStore = PreferencesStore(fileURL: paths.preferencesFile)
        self.hostStore = hStore
        self.windowStore = wStore
        self.preferencesStore = pStore

        self.preferences = (try? pStore.load()) ?? AppPreferences()
        self.savedHosts = (try? hStore.load()) ?? []

        let keychain = MacOSKeychainStore(flavor: flavor)
        let creds = MacOSCredentialSource(vault: keychain)
        self.credentialSource = creds

        if let service = try? DesktopCoreService(paths: paths) {
            service.setCredentialSource(creds)
            coreService = service
            connectionsViewModel = ConnectionsManagerViewModel(
                coreService: service,
                credentialSource: creds,
                initialHosts: savedHosts,
                onHostsChanged: { [weak self] updated in
                    self?.savedHosts = updated
                    try? self?.hostStore?.save(updated)
                }
            )
            installPowerMonitor()
        }

        let restoredCount = restoreSavedOpenWindows()
        if restoredCount == 0 {
            openConnectionsWindow()
        }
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
        // Persist all currently open standalone windows for the next deliberate launch BEFORE
        // tearing down leases and shutting down the Rust runtime.
        cancelPendingPersist()
        persistOpenWindowsSnapshotNow()
        powerMonitor?.stop()
        powerMonitor = nil
        credentialSource?.clearAllEphemeralPasswords()
        for controller in openTerminals.values {
            controller.prepareForAppTermination()
        }
        openTerminals.removeAll()
        openTerminalOrder.removeAll()
        coreService?.shutdown()
        coreService = nil
    }

    // MARK: - Persistence & Restore

    private func restoreSavedOpenWindows() -> Int {
        guard let coreService, let windowStore else { return 0 }
        let saved = (try? windowStore.load()) ?? []
        guard !saved.isEmpty else { return 0 }

        let hostsById = Dictionary(uniqueKeysWithValues: savedHosts.map { ($0.id, $0) })
        let screenFrames = NSScreen.screens.map(\.visibleFrame)

        // Pre-filter restorable unique records in saved order so we know the exact last restored
        // window (made key) and never truncate windows.json mid-restore.
        var restorable: [(record: SavedOpenWindow, host: SavedHost, key: TerminalWindowController.WindowTargetKey)] = []
        var seenKeys = Set<TerminalWindowController.WindowTargetKey>()
        for record in saved {
            guard let host = hostsById[record.hostId] else { continue }
            let key = TerminalWindowController.WindowTargetKey(
                hostId: host.id,
                socketName: record.socketName,
                sessionId: record.sessionId,
                windowId: record.windowId
            )
            guard openTerminals[key] == nil, seenKeys.insert(key).inserted else { continue }
            restorable.append((record, host, key))
        }
        guard !restorable.isEmpty else { return 0 }

        isRestoringWindows = true
        defer { isRestoringWindows = false }

        for (index, item) in restorable.enumerated() {
            let record = item.record
            let savedFrame = CGRect(
                x: record.frameX,
                y: record.frameY,
                width: record.frameWidth,
                height: record.frameHeight
            )
            let clamped = ScreenFrameClamping.clamp(savedFrame, screens: screenFrames)
            let expectedIdentity: SessionIdentity?
            if let pid = record.serverPid,
                let started = record.serverStarted,
                let created = record.sessionCreated
            {
                expectedIdentity = SessionIdentity(
                    serverPid: pid,
                    serverStarted: started,
                    sessionCreated: created
                )
            } else {
                expectedIdentity = nil
            }

            var effectiveHost = item.host
            effectiveHost.socketName = record.socketName

            let controller = makeTerminalController(
                persistenceId: record.id,
                coreService: coreService,
                host: effectiveHost,
                sessionId: record.sessionId,
                sessionName: record.sessionName,
                windowId: record.windowId,
                windowName: record.windowName,
                expectedIdentity: expectedIdentity,
                frame: clamped,
                fontSizePoints: record.fontSizePoints
            )
            openTerminals[item.key] = controller
            openTerminalOrder.append(item.key)
            // Restore only the last restored window as key; earlier restored windows attach
            // passively without stealing remote tmux sizes.
            controller.showAndConnect(activateKey: index == restorable.count - 1)
        }
        isRestoringWindows = false
        schedulePersistOpenWindows()
        return restorable.count
    }

    private func schedulePersistOpenWindows() {
        guard !isRestoringWindows else { return }
        pendingPersistWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.pendingPersistWorkItem = nil
                self.persistOpenWindowsSnapshotNow()
            }
        }
        pendingPersistWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: item)
    }

    private func cancelPendingPersist() {
        pendingPersistWorkItem?.cancel()
        pendingPersistWorkItem = nil
    }

    private func persistOpenWindowsSnapshotNow() {
        guard !isRestoringWindows else { return }
        let keyWindow = NSApp.keyWindow
        var ordered = openTerminalOrder.compactMap { openTerminals[$0] }
        // Place the currently key terminal window last so relaunch restores it as key.
        if let keyIdx = ordered.firstIndex(where: { $0.window === keyWindow }) {
            let keyController = ordered.remove(at: keyIdx)
            ordered.append(keyController)
        }
        let records = ordered.map { $0.makeSavedRecord() }
        try? windowStore?.save(records)
    }

    // MARK: - Power & Sleep Monitor

    private func installPowerMonitor() {
        powerMonitor = PowerAndOcclusionMonitor(
            handlers: PowerAndOcclusionMonitor.Handlers(
                onDisplaySlept: { [weak self] in
                    guard let self else { return }
                    for controller in self.openTerminals.values {
                        controller.handleDisplaySlept()
                    }
                },
                onScreenLocked: { [weak self] in
                    guard let self else { return }
                    for controller in self.openTerminals.values {
                        controller.handleScreenLocked()
                    }
                },
                onSystemWillSleep: { [weak self] in
                    guard let self else { return }
                    self.sleepEpoch &+= 1
                    self.credentialSource?.clearAllEphemeralPasswords()
                    for controller in self.openTerminals.values {
                        controller.handleSystemWillSleep()
                    }
                    if let service = self.coreService {
                        self.suspendTask = Task.detached(priority: .userInitiated) {
                            (try? service.suspend()) != nil
                        }
                    }
                },
                onSystemDidWake: { [weak self] in
                    guard let self else { return }
                    let epoch = self.sleepEpoch
                    let pendingSuspend = self.suspendTask
                    self.suspendTask = nil
                    let service = self.coreService
                    Task { @MainActor [weak self] in
                        if let pendingSuspend {
                            let ok = await pendingSuspend.value
                            if !ok, let service {
                                // Retry suspend once if the pre-sleep deadline was unconfirmed so
                                // subsequent `openVtSession` calls never fail with `Closed`.
                                _ = await Task.detached(priority: .userInitiated) {
                                    (try? service.suspend()) != nil
                                }.value
                            }
                        }
                        guard let self, self.sleepEpoch == epoch else { return }
                        for controller in self.openTerminals.values {
                            controller.handleSystemDidWake()
                        }
                    }
                }
            )
        )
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

        // Ensure discovered hosts opened into a standalone window exist in savedHosts so launch
        // restore can reconnect them.
        if !savedHosts.contains(where: { $0.id == host.id }) {
            savedHosts.append(host)
            connectionsViewModel?.savedHosts = savedHosts
            try? hostStore?.save(savedHosts)
        }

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

        let controller = makeTerminalController(
            persistenceId: UUID().uuidString.lowercased(),
            coreService: coreService,
            host: host,
            sessionId: sessionId,
            sessionName: session.name,
            windowId: window.id,
            windowName: window.name,
            expectedIdentity: session.identity,
            frame: NSRect(x: 140, y: 140, width: 920, height: 600),
            fontSizePoints: preferences.defaultFontSizePoints
        )
        openTerminals[key] = controller
        openTerminalOrder.append(key)
        controller.showAndConnect(activateKey: true)
        persistOpenWindowsSnapshotNow()
    }

    private func makeTerminalController(
        persistenceId: String,
        coreService: DesktopCoreService,
        host: SavedHost,
        sessionId: String,
        sessionName: String,
        windowId: UInt64,
        windowName: String,
        expectedIdentity: SessionIdentity?,
        frame: NSRect,
        fontSizePoints: Double
    ) -> TerminalWindowController {
        let controller = TerminalWindowController(
            persistenceId: persistenceId,
            coreService: coreService,
            credentialSource: credentialSource,
            host: host,
            sessionId: sessionId,
            sessionName: sessionName,
            windowId: windowId,
            windowName: windowName,
            expectedIdentity: expectedIdentity,
            preferences: preferences,
            frame: frame,
            fontSizePoints: fontSizePoints
        )
        controller.onWindowWillClose = { [weak self] closedKey in
            guard let self else { return }
            self.openTerminals.removeValue(forKey: closedKey)
            self.openTerminalOrder.removeAll { $0 == closedKey }
            self.cancelPendingPersist()
            self.persistOpenWindowsSnapshotNow()
        }
        controller.onWindowGeometryOrIdentityChanged = { [weak self] in
            self?.schedulePersistOpenWindows()
        }
        controller.onRequestOpenConnections = { [weak self] in
            self?.openConnectionsWindow()
        }
        controller.onHostPasswordSavedChanged = { [weak self] hostId, saved in
            self?.connectionsViewModel?.markPasswordSaved(hostId: hostId, saved: saved)
        }
        return controller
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

    @objc private func overrideFitToWindow(_ sender: Any?) {
        activeTerminalController?.setSizingOverride(.fitToWindow)
    }

    @objc private func overrideFollowWindowSize(_ sender: Any?) {
        activeTerminalController?.setSizingOverride(.followWindowSize)
    }

    @objc private func overrideUseDefaultSizingPolicy(_ sender: Any?) {
        activeTerminalController?.setSizingOverride(.followPolicy)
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
        viewMenu.addItem(.separator())
        let fitItem = viewMenu.addItem(
            withTitle: "Fit to Window",
            action: #selector(overrideFitToWindow(_:)),
            keyEquivalent: ""
        )
        fitItem.target = self
        let followItem = viewMenu.addItem(
            withTitle: "Follow Window Size",
            action: #selector(overrideFollowWindowSize(_:)),
            keyEquivalent: ""
        )
        followItem.target = self
        let policyItem = viewMenu.addItem(
            withTitle: "Use Default Sizing Policy",
            action: #selector(overrideUseDefaultSizingPolicy(_:)),
            keyEquivalent: ""
        )
        policyItem.target = self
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
