import SwiftUI
import TntmuxModel

/// Async macOS sheet prompting for an SSH password without ever blocking Rust `CredentialSource`.
struct PasswordPromptSheet: View {
    let host: SavedHost
    let onSubmit: (String, Bool) -> Void
    let onCancel: () -> Void

    @State private var password: String = ""
    @State private var saveInKeychain: Bool = true

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 10) {
                Image(systemName: "lock.fill")
                    .font(.title2)
                    .foregroundStyle(Color.accentColor)
                VStack(alignment: .leading) {
                    Text("SSH Password for \(host.displayName)")
                        .font(.headline)
                    Text("\(host.user ?? NSUserName())@\(host.address):\(host.port)")
                        .font(.caption.monospaced())
                        .foregroundStyle(.secondary)
                }
            }

            SecureField("Password", text: $password)
                .textFieldStyle(.roundedBorder)
                .onSubmit {
                    if !password.isEmpty {
                        onSubmit(password, saveInKeychain)
                    }
                }

            Toggle("Save password in macOS Keychain (This Device Only)", isOn: $saveInKeychain)

            HStack {
                Spacer()
                Button("Cancel", role: .cancel, action: onCancel)
                Button("Connect") {
                    onSubmit(password, saveInKeychain)
                }
                .buttonStyle(.borderedProminent)
                .disabled(password.isEmpty)
            }
        }
        .padding(24)
        .frame(width: 440)
    }
}
