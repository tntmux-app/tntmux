import AppKit
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import UniformTypeIdentifiers

/// Tabs shown in the native macOS Settings window (`Cmd+,`).
enum SettingsTab: Hashable {
    case general
    case terminal
    case hostKeys
    case backup
    case diagnostics
}

/// View model backing the macOS Settings window: preferences, host-key pin management, device SSH
/// key access, cross-platform `tntmux-config` backup/restore, and diagnostics/Sentry crash uploads.
@MainActor
final class SettingsViewModel: ObservableObject {
    @Published var selectedTab: SettingsTab = .general
    @Published var preferences: AppPreferences

    // Host Keys tab
    @Published var devicePublicKey: String?
    @Published var pinLookupHost: String = ""
    @Published var pinLookupPort: String = "22"
    @Published var hostPins: [HostPin] = []
    @Published var hostKeyStatusMessage: String?

    // Backup tab
    @Published var backupStatusMessage: String?
    @Published var pendingImportDocument: ConfigBackupDocument?
    @Published var pendingImportSummary: ConfigBackupSummary?
    @Published var pendingImportMode: BackupImportMode = .merge

    // Diagnostics tab
    @Published var includeTier2Setup: Bool = false
    @Published var showingTier2Confirmation: Bool = false
    @Published var crashReports: [CrashReportRecord] = []
    @Published var diagnosticsStatusMessage: String?
    @Published var sendingCrashIds: Set<String> = []

    let flavor: BundleFlavor
    let sentryConfigured: Bool

    private let coreService: DesktopCoreService?
    private let credentialSource: MacOSCredentialSource?
    private let crashStore: CrashReportStore?
    private let onPreferencesChanged: (AppPreferences) -> Void
    private let onExportBackupData: () throws -> Data
    private let onCommitBackupImport: (ConfigBackupDocument, BackupImportMode) throws -> Void
    private let onBuildSupportReport: (Bool) -> String
    private let onSendCrashReport: @MainActor (CrashReportRecord) async -> SentryUploadResult

    init(
        flavor: BundleFlavor,
        initialPreferences: AppPreferences,
        sentryConfigured: Bool,
        coreService: DesktopCoreService?,
        credentialSource: MacOSCredentialSource?,
        crashStore: CrashReportStore?,
        onPreferencesChanged: @escaping (AppPreferences) -> Void,
        onExportBackupData: @escaping () throws -> Data,
        onCommitBackupImport: @escaping (ConfigBackupDocument, BackupImportMode) throws -> Void,
        onBuildSupportReport: @escaping (Bool) -> String,
        onSendCrashReport: @escaping @MainActor (CrashReportRecord) async -> SentryUploadResult
    ) {
        self.flavor = flavor
        self.preferences = initialPreferences
        self.sentryConfigured = sentryConfigured
        self.coreService = coreService
        self.credentialSource = credentialSource
        self.crashStore = crashStore
        self.onPreferencesChanged = onPreferencesChanged
        self.onExportBackupData = onExportBackupData
        self.onCommitBackupImport = onCommitBackupImport
        self.onBuildSupportReport = onBuildSupportReport
        self.onSendCrashReport = onSendCrashReport
        refreshDeviceKey()
        refreshCrashReports()
    }

    func commitPreferences() {
        onPreferencesChanged(preferences)
    }

    // MARK: - Host Keys & Device Key

    func refreshDeviceKey() {
        devicePublicKey = try? credentialSource?.vault.loadPublicKey(
            keyId: SavedHost.reservedDeviceKeyId
        )
    }

    func generateOrLoadDeviceKey() {
        guard let credentialSource else { return }
        do {
            let pub = try credentialSource.ensureDeviceKey()
            devicePublicKey = pub
            hostKeyStatusMessage = "Device key is ready in macOS Keychain."
        } catch {
            hostKeyStatusMessage = "Could not generate device key: \(error)"
        }
    }

    func copyDevicePublicKey() {
        guard let pub = devicePublicKey, !pub.isEmpty else { return }
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(pub, forType: .string)
        hostKeyStatusMessage = "Copied public key to clipboard."
    }

    func loadPins() {
        guard let coreService else { return }
        let host = pinLookupHost.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !host.isEmpty else {
            hostPins = []
            hostKeyStatusMessage = "Enter a host address to inspect app-owned pins."
            return
        }
        let port = UInt16(pinLookupPort.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 22
        do {
            hostPins = try coreService.listHostPins(host: host, port: port)
            hostKeyStatusMessage =
                hostPins.isEmpty
                ? "No app-owned pins found for \(host):\(port)."
                : "Found \(hostPins.count) app-owned pin(s) for \(host):\(port)."
        } catch {
            hostKeyStatusMessage = "Could not read pins: \(error)"
        }
    }

    func removePin(_ pin: HostPin) {
        guard let coreService else { return }
        do {
            try coreService.removeHostPin(pin)
            hostPins.removeAll { $0 == pin }
            hostKeyStatusMessage = "Removed pin \(pin.algorithm) for \(pin.host):\(pin.port)."
        } catch {
            hostKeyStatusMessage = "Could not remove pin: \(error)"
        }
    }

    // MARK: - Cross-Platform Backup & Restore

    func exportConfiguration() {
        let panel = NSSavePanel()
        panel.title = "Export TNTmux Configuration"
        panel.nameFieldStringValue = "tntmux-config.json"
        panel.allowedContentTypes = [.json]
        panel.canCreateDirectories = true
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            let bytes = try onExportBackupData()
            try bytes.write(to: url, options: .atomic)
            backupStatusMessage =
                "Exported configuration (excluding passwords, SSH keys, host pins, and crashes)."
        } catch {
            backupStatusMessage = "Export failed: \(error)"
        }
    }

    func chooseImportFile() {
        let panel = NSOpenPanel()
        panel.title = "Import TNTmux Configuration"
        panel.allowedContentTypes = [.json]
        panel.allowsMultipleSelection = false
        panel.canChooseDirectories = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            let maxBytes = ConfigBackupConstants.maxBackupBytes
            if let fileSize = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                fileSize > maxBytes
            {
                throw ConfigBackupError.tooLarge
            }
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            let data = try handle.read(upToCount: maxBytes + 1) ?? Data()
            let doc = try ConfigBackupCodec.decode(data)
            pendingImportDocument = doc
            pendingImportSummary = ConfigBackupCodec.summarize(doc)
            pendingImportMode = .merge
            backupStatusMessage = nil
        } catch {
            pendingImportDocument = nil
            pendingImportSummary = nil
            backupStatusMessage = "Could not read backup file: \(error)"
        }
    }

    func confirmImport() {
        guard let doc = pendingImportDocument else { return }
        do {
            try onCommitBackupImport(doc, pendingImportMode)
            pendingImportDocument = nil
            pendingImportSummary = nil
            backupStatusMessage =
                pendingImportMode == .merge
                ? "Merged hosts, windows, and preferences from backup."
                : "Replaced configuration from backup (automatic crash upload reset off)."
        } catch {
            backupStatusMessage = "Import failed: \(error)"
        }
    }

    func cancelImport() {
        pendingImportDocument = nil
        pendingImportSummary = nil
    }

    // MARK: - Support & Crashes

    func refreshCrashReports() {
        crashReports = crashStore?.listReports() ?? []
    }

    func copySupportReport() {
        let text = onBuildSupportReport(includeTier2Setup)
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
        diagnosticsStatusMessage =
            includeTier2Setup
            ? "Copied Tier 1 + Tier 2 support report to clipboard."
            : "Copied Tier 1 support report to clipboard."
    }

    func sendCrash(_ report: CrashReportRecord) {
        guard sentryConfigured, !sendingCrashIds.contains(report.id) else { return }
        sendingCrashIds.insert(report.id)
        diagnosticsStatusMessage = nil
        Task { @MainActor in
            let result = await onSendCrashReport(report)
            self.sendingCrashIds.remove(report.id)
            switch result {
            case .sent:
                self.diagnosticsStatusMessage = "Sent sanitized crash report to Sentry."
                self.refreshCrashReports()
            case .rateLimited(let retry):
                if let retry {
                    self.diagnosticsStatusMessage =
                        "Sentry rate-limited upload; retry after \(retry) s."
                } else {
                    self.diagnosticsStatusMessage = "Sentry rate-limited upload; try again later."
                }
            case .failed(let reason):
                self.diagnosticsStatusMessage = "Upload failed: \(reason)"
            }
        }
    }

    func deleteCrash(_ report: CrashReportRecord) {
        try? crashStore?.deleteReport(id: report.id)
        refreshCrashReports()
    }

    func deleteAllCrashes() {
        try? crashStore?.deleteAllReports()
        refreshCrashReports()
        diagnosticsStatusMessage = "Deleted all stored local crash reports."
    }
}

/// Native macOS SwiftUI Settings window hosting General, Terminal, Host Keys, Backup, and
/// Diagnostics tabs.
struct SettingsWindowView: View {
    @ObservedObject var viewModel: SettingsViewModel

    var body: some View {
        TabView(selection: $viewModel.selectedTab) {
            generalTab
                .tabItem { Label("General", systemImage: "gearshape") }
                .tag(SettingsTab.general)

            terminalTab
                .tabItem { Label("Terminal", systemImage: "terminal") }
                .tag(SettingsTab.terminal)

            hostKeysTab
                .tabItem { Label("Host Keys", systemImage: "key.horizontal") }
                .tag(SettingsTab.hostKeys)

            backupTab
                .tabItem { Label("Backup", systemImage: "arrow.up.arrow.down.square") }
                .tag(SettingsTab.backup)

            diagnosticsTab
                .tabItem { Label("Diagnostics", systemImage: "stethoscope") }
                .tag(SettingsTab.diagnostics)
        }
        .padding(16)
        .frame(width: 560, height: 420)
    }

    private var generalTab: some View {
        Form {
            Section("Window Sizing (ADR 0010)") {
                Picker("Sizing policy", selection: $viewModel.preferences.sizingPolicy) {
                    Text("Hover and focus (default)").tag(WindowSizingPolicy.hoverAndFocus)
                    Text("Focus only").tag(WindowSizingPolicy.focusOnly)
                    Text("Always pinned while visible").tag(WindowSizingPolicy.alwaysPinned)
                }
                .onChange(of: viewModel.preferences.sizingPolicy) { _, _ in
                    viewModel.commitPreferences()
                }

                Stepper(
                    "Hover debounce: \(viewModel.preferences.hoverDebounceMillis) ms",
                    value: $viewModel.preferences.hoverDebounceMillis,
                    in: 0...5000,
                    step: 50
                )
                .onChange(of: viewModel.preferences.hoverDebounceMillis) { _, _ in
                    viewModel.commitPreferences()
                }

                Stepper(
                    "Release grace: \(viewModel.preferences.releaseGraceSeconds) s",
                    value: $viewModel.preferences.releaseGraceSeconds,
                    in: 0...600,
                    step: 5
                )
                .onChange(of: viewModel.preferences.releaseGraceSeconds) { _, _ in
                    viewModel.commitPreferences()
                }
            }

            Section("Energy & Rendering") {
                Toggle(
                    "Cap unfocused window output to 30 fps",
                    isOn: $viewModel.preferences.capUnfocusedOutputTo30Fps
                )
                .onChange(of: viewModel.preferences.capUnfocusedOutputTo30Fps) { _, _ in
                    viewModel.commitPreferences()
                }
                Text(
                    "Visible background windows pause output 5 seconds after becoming occluded and never run idle frame timers."
                )
                .font(.caption)
                .foregroundStyle(.secondary)
            }
        }
        .formStyle(.grouped)
    }

    private var terminalTab: some View {
        Form {
            Section("Typography") {
                Stepper(
                    String(
                        format: "Default font size: %.0f pt",
                        viewModel.preferences.defaultFontSizePoints
                    ),
                    value: $viewModel.preferences.defaultFontSizePoints,
                    in: 8...48,
                    step: 1
                )
                .onChange(of: viewModel.preferences.defaultFontSizePoints) { _, _ in
                    viewModel.commitPreferences()
                }
            }

            Section("Option Keys") {
                Picker("Left Option key", selection: $viewModel.preferences.leftOptionBehavior) {
                    Text("Meta (ESC prefix)").tag(OptionKeyBehavior.meta)
                    Text("macOS alternate characters").tag(OptionKeyBehavior.macOS)
                }
                .onChange(of: viewModel.preferences.leftOptionBehavior) { _, _ in
                    viewModel.commitPreferences()
                }

                Picker("Right Option key", selection: $viewModel.preferences.rightOptionBehavior) {
                    Text("macOS alternate characters").tag(OptionKeyBehavior.macOS)
                    Text("Meta (ESC prefix)").tag(OptionKeyBehavior.meta)
                }
                .onChange(of: viewModel.preferences.rightOptionBehavior) { _, _ in
                    viewModel.commitPreferences()
                }
            }
        }
        .formStyle(.grouped)
    }

    private var hostKeysTab: some View {
        VStack(alignment: .leading, spacing: 12) {
            GroupBox("Device SSH Key (macOS Keychain)") {
                VStack(alignment: .leading, spacing: 8) {
                    if let pub = viewModel.devicePublicKey {
                        Text(pub)
                            .font(.system(.caption, design: .monospaced))
                            .lineLimit(2)
                            .textSelection(.enabled)
                        HStack {
                            Button("Copy Public Key") { viewModel.copyDevicePublicKey() }
                            Spacer()
                        }
                    } else {
                        Text("No TNTmux device key generated yet.")
                            .foregroundStyle(.secondary)
                        Button("Generate Ed25519 Device Key") {
                            viewModel.generateOrLoadDeviceKey()
                        }
                    }
                }
                .padding(6)
            }

            GroupBox("App-Owned Host Key Pins (host_pins)") {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        TextField("Host address", text: $viewModel.pinLookupHost)
                            .textFieldStyle(.roundedBorder)
                        TextField("Port", text: $viewModel.pinLookupPort)
                            .textFieldStyle(.roundedBorder)
                            .frame(width: 68)
                        Button("Look Up") { viewModel.loadPins() }
                    }
                    Text(
                        "Pins in ~/.ssh/known_hosts and Tailscale CLI are read-only and managed outside TNTmux."
                    )
                    .font(.caption)
                    .foregroundStyle(.secondary)

                    List(viewModel.hostPins, id: \.self) { pin in
                        HStack {
                            VStack(alignment: .leading) {
                                Text("\(pin.algorithm) — pinned \(pin.pinnedOn)")
                                    .font(.headline)
                                Text(pin.fingerprintSha256)
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Remove", role: .destructive) {
                                viewModel.removePin(pin)
                            }
                        }
                    }
                    .frame(minHeight: 110)
                }
                .padding(6)
            }

            if let msg = viewModel.hostKeyStatusMessage {
                Text(msg)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private var backupTab: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(
                "Export and import portable tntmux-config (schema 1) JSON backups compatible with TNTmux for Android."
            )
            .font(.callout)

            Text(
                "Excluded from backups: SSH passwords, private keys, Tailscale tokens, host key pins, and crash reports."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            HStack {
                Button("Export Configuration…") { viewModel.exportConfiguration() }
                Button("Import Configuration…") { viewModel.chooseImportFile() }
                Spacer()
            }

            if let summary = viewModel.pendingImportSummary {
                GroupBox("Confirm Backup Import") {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(
                            "Backup contains \(summary.hostCount) host(s) (\(summary.passwordHostCount) password, \(summary.sshKeyHostCount) SSH key) and \(summary.windowCount) saved window(s)."
                        )
                        Picker("Import mode", selection: $viewModel.pendingImportMode) {
                            Text("Merge with existing").tag(BackupImportMode.merge)
                            Text("Replace existing").tag(BackupImportMode.replace)
                        }
                        .pickerStyle(.segmented)

                        HStack {
                            Button("Cancel") { viewModel.cancelImport() }
                            Spacer()
                            Button("Apply Import") { viewModel.confirmImport() }
                                .keyboardShortcut(.defaultAction)
                        }
                    }
                    .padding(6)
                }
            }

            if let msg = viewModel.backupStatusMessage {
                Text(msg)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
        }
    }

    private var diagnosticsTab: some View {
        VStack(alignment: .leading, spacing: 10) {
            GroupBox("Offline Support Report") {
                VStack(alignment: .leading, spacing: 6) {
                    Text(
                        "Tier 1 reports contain app version, OS version, salted energy counters, and sanitized warnings — never hostnames, secrets, or terminal contents."
                    )
                    .font(.caption)
                    .foregroundStyle(.secondary)

                    HStack {
                        Toggle(
                            "Include Tier 2 setup summary (counts & policy only)",
                            isOn: Binding(
                                get: { viewModel.includeTier2Setup },
                                set: { next in
                                    if next {
                                        viewModel.showingTier2Confirmation = true
                                    } else {
                                        viewModel.includeTier2Setup = false
                                    }
                                }
                            )
                        )
                        Spacer()
                        Button("Copy Report") { viewModel.copySupportReport() }
                    }
                }
                .padding(6)
            }
            .alert("Include Tier 2 Setup Summary?", isPresented: $viewModel.showingTier2Confirmation)
            {
                Button("Include") { viewModel.includeTier2Setup = true }
                Button("Cancel", role: .cancel) { viewModel.includeTier2Setup = false }
            } message: {
                Text(
                    "Appends saved-host counts by auth type, open-window count, and sizing policy to the copied report. Never saved to preferences or uploaded automatically."
                )
            }

            GroupBox("Crash Reports & Opt-In Sentry") {
                VStack(alignment: .leading, spacing: 6) {
                    Toggle(
                        "Automatically send sanitized Tier 1 crash reports on launch",
                        isOn: $viewModel.preferences.autoSendCrashReports
                    )
                    .disabled(!viewModel.sentryConfigured)
                    .onChange(of: viewModel.preferences.autoSendCrashReports) { _, _ in
                        viewModel.commitPreferences()
                    }
                    if !viewModel.sentryConfigured {
                        Text("This build has no Sentry DSN configured; crash uploads are disabled.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    if viewModel.crashReports.isEmpty {
                        Text("No stored local crash reports.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.vertical, 8)
                    } else {
                        List(viewModel.crashReports) { report in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(report.summary)
                                        .font(.caption)
                                        .lineLimit(1)
                                    Text(
                                        "\(report.kind) • \(report.timestampIso8601)\(report.sentToSentry ? " • Sent" : "")"
                                    )
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if viewModel.sentryConfigured && !report.sentToSentry {
                                    Button("Send") { viewModel.sendCrash(report) }
                                        .disabled(viewModel.sendingCrashIds.contains(report.id))
                                }
                                Button("Delete", role: .destructive) {
                                    viewModel.deleteCrash(report)
                                }
                            }
                        }
                        .frame(minHeight: 100)
                        HStack {
                            Spacer()
                            Button("Delete All", role: .destructive) {
                                viewModel.deleteAllCrashes()
                            }
                        }
                    }
                }
                .padding(6)
            }

            if let msg = viewModel.diagnosticsStatusMessage {
                Text(msg)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }
}
