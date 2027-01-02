import SwiftUI
import TntmuxModel

/// SwiftUI sheet for creating or editing a [`SavedHost`].
struct HostEditorSheet: View {
    @State private var displayName: String
    @State private var address: String
    @State private var portText: String
    @State private var user: String
    @State private var authFlavor: AuthFlavor
    @State private var socketName: String
    @State private var identityAgent: String

    private let originalHost: SavedHost?
    private let onSave: (SavedHost) -> Void
    private let onCancel: () -> Void

    init(
        host: SavedHost? = nil,
        onSave: @escaping (SavedHost) -> Void,
        onCancel: @escaping () -> Void
    ) {
        self.originalHost = host
        self._displayName = State(initialValue: host?.displayName ?? "")
        self._address = State(initialValue: host?.address ?? "")
        self._portText = State(initialValue: String(host?.port ?? 22))
        self._user = State(initialValue: host?.user ?? "")
        self._authFlavor = State(initialValue: host?.authFlavor ?? .tailscaleSsh)
        self._socketName = State(initialValue: host?.socketName ?? "")
        self._identityAgent = State(initialValue: host?.identityAgent ?? "")
        self.onSave = onSave
        self.onCancel = onCancel
    }

    private var canSave: Bool {
        !address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(originalHost == nil ? "Add SSH Host" : "Edit SSH Host")
                .font(.title3.bold())

            Form {
                TextField("Display name", text: $displayName)
                TextField("Host or IP address", text: $address)
                TextField("Port", text: $portText)
                TextField("Username (blank uses $USER)", text: $user)
                Picker("Authentication", selection: $authFlavor) {
                    Text("Tailscale SSH / Agent").tag(AuthFlavor.tailscaleSsh)
                    Text("SSH Key").tag(AuthFlavor.sshKey)
                    Text("Password").tag(AuthFlavor.password)
                }
                TextField("tmux socket name (-L, optional)", text: $socketName)
                TextField("IdentityAgent socket path (optional)", text: $identityAgent)
            }
            .formStyle(.grouped)

            HStack {
                Spacer()
                Button("Cancel", role: .cancel, action: onCancel)
                Button("Save") {
                    let trimmedAddress = address.trimmingCharacters(in: .whitespacesAndNewlines)
                    let trimmedName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
                    let trimmedUser = user.trimmingCharacters(in: .whitespacesAndNewlines)
                    let trimmedAgent = identityAgent.trimmingCharacters(in: .whitespacesAndNewlines)
                    let parsedPort = UInt16(portText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 22
                    let host = SavedHost(
                        id: originalHost?.id ?? UUID().uuidString.lowercased(),
                        displayName: trimmedName.isEmpty ? trimmedAddress : trimmedName,
                        address: trimmedAddress,
                        port: parsedPort == 0 ? 22 : parsedPort,
                        user: trimmedUser.isEmpty ? nil : trimmedUser,
                        authFlavor: authFlavor,
                        favorite: originalHost?.favorite ?? false,
                        passwordSaved: originalHost?.passwordSaved ?? false,
                        barColor: originalHost?.barColor,
                        keyId: originalHost?.keyId,
                        socketName: socketName.trimmingCharacters(in: .whitespacesAndNewlines),
                        identityAgent: trimmedAgent.isEmpty ? nil : trimmedAgent
                    )
                    onSave(host)
                }
                .buttonStyle(.borderedProminent)
                .disabled(!canSave)
            }
        }
        .padding(20)
        .frame(width: 460)
    }
}
