import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace

/// Observable view model for the macOS **Connections / Sessions** manager window.
@MainActor
final class ConnectionsManagerViewModel: ObservableObject {
    @Published var savedHosts: [SavedHost] = []
    @Published var tailscalePeers: [TailscalePeer] = []
    @Published var sshConfigAliases: [SshConfigHostRecord] = []
    @Published var selectedHost: SavedHost?
    @Published var sessions: [SessionWindows] = []
    @Published var isLoadingSessions: Bool = false
    @Published var errorMessage: String?
    @Published var trustPrompt: TrustPromptPresentation?
    @Published var passwordPromptHost: SavedHost?
    @Published var editingHost: SavedHost?
    @Published var showingNewHostEditor: Bool = false

    private let browser: HostBrowserService
    private let credentialSource: MacOSCredentialSource?
    private let onHostsChanged: ([SavedHost]) -> Void

    init(
        coreService: DesktopCoreService,
        credentialSource: MacOSCredentialSource? = nil,
        initialHosts: [SavedHost] = [],
        onHostsChanged: @escaping ([SavedHost]) -> Void = { _ in }
    ) {
        self.browser = HostBrowserService(coreService: coreService)
        self.credentialSource = credentialSource
        self.savedHosts = initialHosts
        self.onHostsChanged = onHostsChanged
    }

    func refreshDiscovery() {
        Task { @MainActor in
            async let peers = browser.discoverTailscalePeers()
            async let aliases = browser.loadSshConfigAliases()
            self.tailscalePeers = await peers
            self.sshConfigAliases = await aliases
        }
    }

    func selectAndLoadHost(_ host: SavedHost) {
        selectedHost = host
        isLoadingSessions = true
        errorMessage = nil
        trustPrompt = nil
        sessions = []

        Task { @MainActor in
            let result = await browser.listSessionWindows(for: host)
            guard self.selectedHost?.id == host.id else { return }
            self.isLoadingSessions = false
            self.sessions = result.sessions
            self.trustPrompt = result.trustPrompt
            self.passwordPromptHost = result.passwordRequired ? host : nil
            self.errorMessage = result.errorMessage
        }
    }

    func saveHost(_ host: SavedHost) {
        if let idx = savedHosts.firstIndex(where: { $0.id == host.id }) {
            savedHosts[idx] = host
        } else {
            savedHosts.append(host)
        }
        onHostsChanged(savedHosts)
        editingHost = nil
        showingNewHostEditor = false
        selectAndLoadHost(host)
    }

    func markPasswordSaved(hostId: String, saved: Bool) {
        guard let idx = savedHosts.firstIndex(where: { $0.id == hostId }) else { return }
        if savedHosts[idx].passwordSaved != saved {
            savedHosts[idx].passwordSaved = saved
            onHostsChanged(savedHosts)
        }
    }

    func submitPassword(_ password: String, saveInKeychain: Bool, for host: SavedHost) {
        guard let credentialSource else {
            passwordPromptHost = nil
            return
        }
        if saveInKeychain {
            do {
                try credentialSource.vault.savePassword(password, hostId: host.id)
                credentialSource.clearEphemeralPassword(forHostId: host.id)
                markPasswordSaved(hostId: host.id, saved: true)
            } catch {
                credentialSource.cacheEphemeralPassword(password, forHostId: host.id)
            }
        } else {
            credentialSource.cacheEphemeralPassword(password, forHostId: host.id)
        }
        passwordPromptHost = nil
        selectAndLoadHost(host)
    }

    func deleteHost(_ host: SavedHost) {
        savedHosts.removeAll { $0.id == host.id }
        try? credentialSource?.vault.deletePassword(hostId: host.id)
        credentialSource?.clearEphemeralPassword(forHostId: host.id)
        onHostsChanged(savedHosts)
        if selectedHost?.id == host.id {
            selectedHost = nil
            sessions = []
        }
    }

    /// Replaces the host catalog after a backup import, clearing stale selection and sheets when
    /// requested or when the selected host no longer exists.
    func applyImportedHosts(_ hosts: [SavedHost], resetSelection: Bool) {
        savedHosts = hosts
        if resetSelection || !hosts.contains(where: { $0.id == selectedHost?.id }) {
            selectedHost = nil
            sessions = []
            isLoadingSessions = false
            trustPrompt = nil
            passwordPromptHost = nil
            editingHost = nil
            errorMessage = nil
        } else if let currentId = selectedHost?.id,
            let updated = hosts.first(where: { $0.id == currentId })
        {
            selectedHost = updated
        }
    }

    func createSession(named name: String) {
        guard let host = selectedHost else { return }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        Task { @MainActor in
            switch await browser.createSession(on: host, name: trimmed) {
            case .success:
                self.selectAndLoadHost(host)
            case .failure(let error):
                if let prompt = TrustPromptPresentation.from(error: error) {
                    self.trustPrompt = prompt
                } else {
                    self.errorMessage = HostBrowserService.describe(error)
                }
            }
        }
    }

    func createWindow(in session: SessionInfo) {
        guard let host = selectedHost else { return }
        Task { @MainActor in
            switch await browser.createWindow(on: host, session: session, name: nil) {
            case .success:
                self.selectAndLoadHost(host)
            case .failure(let error):
                if let prompt = TrustPromptPresentation.from(error: error) {
                    self.trustPrompt = prompt
                } else {
                    self.errorMessage = HostBrowserService.describe(error)
                }
            }
        }
    }

    func acceptFirstContact(_ details: TrustPromptPresentation.FirstContactDetails) {
        Task { @MainActor in
            do {
                _ = try await browser.acceptFirstContact(details)
                self.trustPrompt = nil
                if let host = self.selectedHost {
                    self.selectAndLoadHost(host)
                }
            } catch {
                self.errorMessage = String(describing: error)
            }
        }
    }

    func hostFromTailscalePeer(_ peer: TailscalePeer) -> SavedHost {
        SavedHost(
            id: "ts-\(peer.dnsName.lowercased())",
            displayName: peer.name.isEmpty ? peer.dnsName : peer.name,
            address: peer.dnsName.isEmpty ? peer.name : peer.dnsName,
            port: 22,
            authFlavor: .tailscaleSsh
        )
    }

    func hostFromSshConfig(_ record: SshConfigHostRecord) -> SavedHost {
        SavedHost(
            id: "sshcfg-\(record.alias.lowercased())",
            displayName: record.alias,
            address: record.hostname ?? record.alias,
            port: record.port ?? 22,
            user: record.user,
            authFlavor: .tailscaleSsh,
            identityAgent: record.identityAgent
        )
    }
}

/// SwiftUI **Connections / Sessions** manager window browsing saved hosts, Tailscale peers,
/// `~/.ssh/config` aliases, and remote tmux sessions/windows.
struct ConnectionsWindowView: View {
    let flavor: BundleFlavor
    @ObservedObject var viewModel: ConnectionsManagerViewModel
    let onOpenWindow: (SavedHost, SessionInfo, WindowInfo) -> Void

    @State private var newSessionName: String = ""

    var body: some View {
        NavigationSplitView {
            List {
                Section("Saved Hosts") {
                    if viewModel.savedHosts.isEmpty {
                        Text("No saved hosts yet")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(viewModel.savedHosts) { host in
                        Button {
                            viewModel.selectAndLoadHost(host)
                        } label: {
                            VStack(alignment: .leading) {
                                Text(host.displayName).font(.body.weight(.medium))
                                Text("\(host.address):\(host.port)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .buttonStyle(.plain)
                        .contextMenu {
                            Button("Edit Host") { viewModel.editingHost = host }
                            Button("Delete", role: .destructive) { viewModel.deleteHost(host) }
                        }
                    }
                }

                if !viewModel.tailscalePeers.isEmpty {
                    Section("Tailscale Peers") {
                        ForEach(viewModel.tailscalePeers, id: \.dnsName) { peer in
                            Button {
                                viewModel.selectAndLoadHost(viewModel.hostFromTailscalePeer(peer))
                            } label: {
                                HStack {
                                    Circle()
                                        .fill(peer.online ? Color.green : Color.secondary)
                                        .frame(width: 8, height: 8)
                                    Text(peer.name.isEmpty ? peer.dnsName : peer.name)
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                if !viewModel.sshConfigAliases.isEmpty {
                    Section("~/.ssh/config") {
                        ForEach(viewModel.sshConfigAliases, id: \.alias) { record in
                            Button {
                                viewModel.selectAndLoadHost(viewModel.hostFromSshConfig(record))
                            } label: {
                                VStack(alignment: .leading) {
                                    Text(record.alias)
                                    if let hostname = record.hostname {
                                        Text(hostname)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        viewModel.showingNewHostEditor = true
                    } label: {
                        Label("Add Host", systemImage: "plus")
                    }
                }
                ToolbarItem {
                    Button {
                        viewModel.refreshDiscovery()
                    } label: {
                        Label("Refresh", systemImage: "arrow.clockwise")
                    }
                }
            }
        } detail: {
            detailPane
        }
        .frame(minWidth: 720, minHeight: 460)
        .onAppear {
            viewModel.refreshDiscovery()
        }
        .sheet(isPresented: $viewModel.showingNewHostEditor) {
            HostEditorSheet(
                host: nil,
                onSave: { viewModel.saveHost($0) },
                onCancel: { viewModel.showingNewHostEditor = false }
            )
        }
        .sheet(item: $viewModel.editingHost) { host in
            HostEditorSheet(
                host: host,
                onSave: { viewModel.saveHost($0) },
                onCancel: { viewModel.editingHost = nil }
            )
        }
        .sheet(
            isPresented: Binding(
                get: { viewModel.trustPrompt != nil },
                set: { if !$0 { viewModel.trustPrompt = nil } }
            )
        ) {
            if let prompt = viewModel.trustPrompt {
                TrustPromptSheet(
                    prompt: prompt,
                    onAcceptFirstContact: { viewModel.acceptFirstContact($0) },
                    onDismiss: { viewModel.trustPrompt = nil }
                )
            }
        }
        .sheet(item: $viewModel.passwordPromptHost) { host in
            PasswordPromptSheet(
                host: host,
                onSubmit: { password, save in
                    viewModel.submitPassword(password, saveInKeychain: save, for: host)
                },
                onCancel: {
                    viewModel.passwordPromptHost = nil
                }
            )
        }
    }

    @ViewBuilder
    private var detailPane: some View {
        if let host = viewModel.selectedHost {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    VStack(alignment: .leading) {
                        Text(host.displayName).font(.title2.bold())
                        Text("\(host.address):\(host.port)")
                            .font(.callout.monospaced())
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if flavor.isAlpha {
                        Text("ALPHA")
                            .font(.caption.bold())
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Color.accentColor.opacity(0.18))
                            .clipShape(RoundedRectangle(cornerRadius: 4))
                    }
                    if !viewModel.savedHosts.contains(where: { $0.id == host.id }) {
                        Button("Save Host") {
                            viewModel.saveHost(host)
                        }
                    }
                    Button("Reload") {
                        viewModel.selectAndLoadHost(host)
                    }
                }

                if viewModel.isLoadingSessions {
                    ProgressView("Loading tmux sessions…")
                } else if let error = viewModel.errorMessage {
                    Label(error, systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                }

                List {
                    ForEach(viewModel.sessions, id: \.session.id) { entry in
                        Section {
                            ForEach(entry.windows, id: \.id) { win in
                                Button {
                                    onOpenWindow(host, entry.session, win)
                                } label: {
                                    HStack {
                                        Text("\(win.index): \(win.name)")
                                        Spacer()
                                        Text("@\(win.id)")
                                            .font(.caption.monospaced())
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                .buttonStyle(.plain)
                            }
                        } header: {
                            HStack {
                                Text("\(entry.session.name) ($\(entry.session.id))")
                                Spacer()
                                Button("New Window") {
                                    viewModel.createWindow(in: entry.session)
                                }
                                .buttonStyle(.link)
                            }
                        }
                    }
                }

                HStack {
                    TextField("New session name", text: $newSessionName)
                        .textFieldStyle(.roundedBorder)
                    Button("Create Session") {
                        let name = newSessionName
                        newSessionName = ""
                        viewModel.createSession(named: name)
                    }
                    .disabled(
                        newSessionName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    )
                }
            }
            .padding(20)
        } else {
            ContentUnavailableView(
                "Select a host",
                systemImage: "terminal",
                description: Text(
                    "Choose a saved host, Tailscale peer, or ~/.ssh/config alias to browse tmux "
                        + "windows."
                )
            )
        }
    }
}
