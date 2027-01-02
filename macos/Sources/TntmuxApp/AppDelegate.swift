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

    private var crashStore: CrashReportStore?
    private var diagnosticListener: MacOSDiagnosticListener?
    private var sentryClient = SentryClient()
    private var sentryDsn: SentryDsn?
    private let energySalt: Data = Data(UUID().uuidString.utf8)

    private var preferences = AppPreferences()
    private var savedHosts: [SavedHost] = []
    private var connectionsWindow: NSWindow?
    private var connectionsViewModel: ConnectionsManagerViewModel?
    private var settingsWindow: NSWindow?
    private var settingsViewModel: SettingsViewModel?
    private var openTerminals: [TerminalWindowController.WindowTargetKey: TerminalWindowController] =
        [:]
    private var openTerminalOrder: [TerminalWindowController.WindowTargetKey] = []
    private var isRestoringWindows: Bool = false
    private var pendingPersistWorkItem: DispatchWorkItem?
    private var suspendTask: Task<Bool, Never>?
    private var sleepEpoch: UInt64 = 0

    private var appVersion: String {
        (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)
            ?? "0.0.1"
    }

    private var appBuildNumber: String {
        (Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String) ?? "1"
    }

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

        // Install diagnostics and panic sink before initializing `TntmuxCore`.
        let cStore = CrashReportStore(directoryURL: paths.crashesDir)
        self.crashStore = cStore
        let diagListener = MacOSDiagnosticListener(
            store: cStore,
            appVersion: appVersion,
            buildNumber: appBuildNumber
        )
        self.diagnosticListener = diagListener
        _ = installDiagnosticListener(listener: diagListener)

        if let rawDsn = Bundle.main.object(forInfoDictionaryKey: "TntmuxSentryDSN") as? String {
            self.sentryDsn = SentryDsn.parse(rawDsn)
        }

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

        scanDiagnosticReportsAndAutoSendIfOptedIn()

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

    // MARK: - Diagnostics, Crash Scan & Sentry

    private func scanDiagnosticReportsAndAutoSendIfOptedIn() {
        guard let crashStore else { return }
        let bundleId = flavor.bundleIdentifier
        let shouldAutoSend = preferences.autoSendCrashReports
        let dsn = sentryDsn
        let client = sentryClient
        let currentFlavor = flavor
        let osVersion = SentryClient.numericOsVersionString()

        Task { @MainActor [weak self] in
            await Task.detached(priority: .utility) {
                _ = DiagnosticReportsScanner.scanAndImport(
                    bundleIdentifier: bundleId,
                    into: crashStore
                )
                if shouldAutoSend, let dsn {
                    let unsent = crashStore.listReports().filter { !$0.sentToSentry }
                    for report in unsent {
                        let result = await client.send(
                            dsn: dsn,
                            report: report,
                            flavor: currentFlavor,
                            osVersion: osVersion,
                            automatic: true
                        )
                        if case .sent = result {
                            try? crashStore.markSent(id: report.id)
                        } else if case .rateLimited = result {
                            break
                        }
                    }
                }
            }.value
            self?.settingsViewModel?.refreshCrashReports()
        }
    }

    private func buildSupportReportText(includeTier2Setup: Bool) -> String {
        let energy =
            coreService?.energySnapshot(salt: energySalt)
            ?? EnergySnapshot(
                instance: 0,
                takenUnixMs: 0,
                hosts: [],
                dormantHours: [],
                notifications: [],
                ends: []
            )
        let warnings = diagnosticListener?.recentWarnings() ?? []
        let crashCount = crashStore?.listReports().count ?? 0
        let setup = SupportReportBuilder.SetupSummary(
            savedHostCount: savedHosts.count,
            tailscaleHostCount: savedHosts.filter { $0.authFlavor == .tailscaleSsh }.count,
            sshKeyHostCount: savedHosts.filter { $0.authFlavor == .sshKey }.count,
            passwordHostCount: savedHosts.filter { $0.authFlavor == .password }.count,
            openWindowCount: openTerminals.count,
            sizingPolicy: preferences.sizingPolicy,
            capUnfocused30Fps: preferences.capUnfocusedOutputTo30Fps
        )
        return SupportReportBuilder.buildReport(
            flavor: flavor,
            appVersion: appVersion,
            buildNumber: appBuildNumber,
            osVersion: SentryClient.numericOsVersionString(),
            energy: energy,
            recentWarnings: warnings,
            storedCrashCount: crashCount,
            includeTier2Setup: includeTier2Setup,
            setup: setup
        )
    }

    private func sendCrashReportManually(_ report: CrashReportRecord) async -> SentryUploadResult {
        guard let dsn = sentryDsn else {
            return .failed("Sentry DSN is not configured in this build")
        }
        let result = await sentryClient.send(
            dsn: dsn,
            report: report,
            flavor: flavor,
            osVersion: SentryClient.numericOsVersionString(),
            automatic: false
        )
        if case .sent = result {
            try? crashStore?.markSent(id: report.id)
        }
        return result
    }

    // MARK: - Preferences & Cross-Platform Backup

    private func updatePreferences(_ updated: AppPreferences) {
        preferences = updated
        try? preferencesStore?.save(updated)
        for controller in openTerminals.values {
            controller.applyPreferences(updated)
        }
    }

    private func exportBackupData() throws -> Data {
        let windows = currentSavedOpenWindowsSnapshot()
        return try ConfigBackupCodec.encode(
            hosts: savedHosts,
            windows: windows,
            preferences: preferences
        )
    }

    private func applyBackupImport(
        _ doc: ConfigBackupDocument,
        mode: BackupImportMode
    ) throws {
        cancelPendingPersist()
        let previousHosts = savedHosts
        let currentWindows = currentSavedOpenWindowsSnapshot()
        let plan = try ConfigBackupCodec.planImport(
            doc,
            mode: mode,
            existingHosts: previousHosts,
            existingWindows: currentWindows,
            existingPreferences: preferences
        )

        // Persist durable files first so a disk write failure leaves live windows and Keychain
        // untouched.
        try hostStore?.save(plan.hosts)
        try preferencesStore?.save(plan.preferences)
        try windowStore?.save(plan.windows)

        if mode == .replace {
            let survivingPasswordHostIds = Set(
                plan.hosts.filter { $0.authFlavor == .password }.map(\.id)
            )
            for previous in previousHosts where !survivingPasswordHostIds.contains(previous.id) {
                try? credentialSource?.vault.deletePassword(hostId: previous.id)
                credentialSource?.clearEphemeralPassword(forHostId: previous.id)
            }
            // Close every previously open standalone window before restoring the replaced set so
            // no window retains stale host metadata or credentials.
            let previousControllers = Array(openTerminals.values)
            openTerminals.removeAll()
            openTerminalOrder.removeAll()
            for controller in previousControllers {
                controller.prepareForAppTermination()
                controller.window?.close()
            }
        }

        savedHosts = plan.hosts
        connectionsViewModel?.applyImportedHosts(plan.hosts, resetSelection: mode == .replace)

        preferences = plan.preferences
        for controller in openTerminals.values {
            controller.applyPreferences(plan.preferences)
        }
        settingsViewModel?.preferences = plan.preferences

        _ = restoreSavedOpenWindows(fromRecords: plan.windows)
    }

    // MARK: - Persistence & Restore

    private func restoreSavedOpenWindows(fromRecords explicitRecords: [SavedOpenWindow]? = nil)
        -> Int
    {
        guard let coreService else { return 0 }
        let saved: [SavedOpenWindow]
        if let explicitRecords {
            saved = explicitRecords
        } else if let windowStore {
            saved = (try? windowStore.load()) ?? []
        } else {
            return 0
        }
        guard !saved.isEmpty else { return 0 }

        let hostsById = Dictionary(uniqueKeysWithValues: savedHosts.map { ($0.id, $0) })
        let screenFrames = NSScreen.screens.map(\.visibleFrame)

        // Pre-filter restorable unique records in saved order so we know the exact last restored
        // window (made key) and never truncate windows.json mid-restore.
        var restorable:
            [(
                record: SavedOpenWindow, host: SavedHost,
                key: TerminalWindowController.WindowTargetKey
            )] = []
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

    private func currentSavedOpenWindowsSnapshot() -> [SavedOpenWindow] {
        let keyWindow = NSApp.keyWindow
        var ordered = openTerminalOrder.compactMap { openTerminals[$0] }
        // Place the currently key terminal window last so relaunch restores it as key.
        if let keyIdx = ordered.firstIndex(where: { $0.window === keyWindow }) {
            let keyController = ordered.remove(at: keyIdx)
            ordered.append(keyController)
        }
        return ordered.map { $0.makeSavedRecord() }
    }

    private func persistOpenWindowsSnapshotNow() {
        guard !isRestoringWindows else { return }
        try? windowStore?.save(currentSavedOpenWindowsSnapshot())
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

    @objc func openSettingsWindow(_ sender: Any? = nil) {
        showSettingsWindow(tab: nil)
    }

    @objc func openDiagnosticsSettings(_ sender: Any? = nil) {
        showSettingsWindow(tab: .diagnostics)
    }

    @objc func copyTier1SupportReport(_ sender: Any? = nil) {
        let report = buildSupportReportText(includeTier2Setup: false)
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(report, forType: .string)
    }

    private func showSettingsWindow(tab: SettingsTab?) {
        if let existing = settingsWindow, let vm = settingsViewModel {
            vm.preferences = preferences
            vm.refreshDeviceKey()
            vm.refreshCrashReports()
            if let tab { vm.selectedTab = tab }
            existing.makeKeyAndOrderFront(nil)
            return
        }

        let vm = SettingsViewModel(
            flavor: flavor,
            initialPreferences: preferences,
            sentryConfigured: sentryDsn != nil,
            coreService: coreService,
            credentialSource: credentialSource,
            crashStore: crashStore,
            onPreferencesChanged: { [weak self] updated in
                self?.updatePreferences(updated)
            },
            onExportBackupData: { [weak self] in
                guard let self else { return Data() }
                return try self.exportBackupData()
            },
            onCommitBackupImport: { [weak self] doc, mode in
                try self?.applyBackupImport(doc, mode: mode)
            },
            onBuildSupportReport: { [weak self] includeTier2 in
                self?.buildSupportReportText(includeTier2Setup: includeTier2) ?? ""
            },
            onSendCrashReport: { [weak self] report in
                guard let self else { return .failed("App shutting down") }
                return await self.sendCrashReportManually(report)
            }
        )
        if let tab { vm.selectedTab = tab }

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 560, height: 420),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        window.tabbingMode = .disallowed
        window.isReleasedWhenClosed = false
        window.title = "\(flavor.displayName) Settings"
        window.center()
        window.contentView = NSHostingView(rootView: SettingsWindowView(viewModel: vm))
        window.makeKeyAndOrderFront(nil)

        settingsViewModel = vm
        settingsWindow = window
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
        let settingsMenuItem = appMenu.addItem(
            withTitle: "Settings…",
            action: #selector(openSettingsWindow(_:)),
            keyEquivalent: ","
        )
        settingsMenuItem.target = self
        appMenu.addItem(.separator())
        appMenu.addItem(
            withTitle: "Hide \(flavor.displayName)",
            action: #selector(NSApplication.hide(_:)),
            keyEquivalent: "h"
        )
        let hideOthers = NSMenuItem(
            title: "Hide Others",
            action: #selector(NSApplication.hideOtherApplications(_:)),
            keyEquivalent: "h"
        )
        hideOthers.keyEquivalentModifierMask = [.command, .option]
        appMenu.addItem(hideOthers)
        appMenu.addItem(
            withTitle: "Show All",
            action: #selector(NSApplication.unhideAllApplications(_:)),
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
        windowMenu.addItem(
            withTitle: "Zoom",
            action: #selector(NSWindow.performZoom(_:)),
            keyEquivalent: ""
        )
        windowItem.submenu = windowMenu

        let helpItem = NSMenuItem()
        mainMenu.addItem(helpItem)
        let helpMenu = NSMenu(title: "Help")
        let copySupportItem = helpMenu.addItem(
            withTitle: "Copy Support Report (Tier 1)",
            action: #selector(copyTier1SupportReport(_:)),
            keyEquivalent: ""
        )
        copySupportItem.target = self
        let diagItem = helpMenu.addItem(
            withTitle: "Diagnostics & Crash Reports…",
            action: #selector(openDiagnosticsSettings(_:)),
            keyEquivalent: ""
        )
        diagItem.target = self
        helpItem.submenu = helpMenu

        NSApp.mainMenu = mainMenu
        NSApp.windowsMenu = windowMenu
        NSApp.helpMenu = helpMenu
    }
}
