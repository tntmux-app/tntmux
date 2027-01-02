import SwiftUI
import TntmuxWorkspace

/// Modal SwiftUI sheet presenting either a first-contact TOFU host-key prompt or a terminal
/// source-attributed host-key mismatch / revocation block (never offering a bypass).
struct TrustPromptSheet: View {
    let prompt: TrustPromptPresentation
    let onAcceptFirstContact: (TrustPromptPresentation.FirstContactDetails) -> Void
    let onDismiss: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            switch prompt {
            case .firstContact(let details):
                firstContactBody(details)
            case .terminalBlock(let details):
                terminalBlockBody(details)
            }
        }
        .padding(24)
        .frame(width: 480)
    }

    @ViewBuilder
    private func firstContactBody(_ details: TrustPromptPresentation.FirstContactDetails)
        -> some View
    {
        HStack(spacing: 10) {
            Image(
                systemName: details.isAlgorithmChangeWarning
                    ? "exclamationmark.triangle.fill" : "key.fill"
            )
            .font(.title2)
            .foregroundStyle(details.isAlgorithmChangeWarning ? .orange : .accentColor)
            Text(details.title)
                .font(.headline)
        }

        Text(details.message)
            .font(.callout)
            .fixedSize(horizontal: false, vertical: true)

        VStack(alignment: .leading, spacing: 6) {
            LabeledContent("Host", value: "\(details.host):\(details.port)")
            LabeledContent("Algorithm", value: details.algorithm)
            Text("SHA-256 fingerprint")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text(details.fingerprintSha256)
                .font(.system(.callout, design: .monospaced))
                .textSelection(.enabled)
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.secondary.opacity(0.12))
                .clipShape(RoundedRectangle(cornerRadius: 6))
        }

        HStack {
            Spacer()
            Button("Cancel", role: .cancel, action: onDismiss)
            Button("Trust & Pin Key") {
                onAcceptFirstContact(details)
            }
            .buttonStyle(.borderedProminent)
        }
    }

    @ViewBuilder
    private func terminalBlockBody(_ details: TrustPromptPresentation.TerminalBlockDetails)
        -> some View
    {
        HStack(spacing: 10) {
            Image(systemName: "xmark.shield.fill")
                .font(.title2)
                .foregroundStyle(.red)
            Text(details.title)
                .font(.headline)
        }

        Text(details.guidance)
            .font(.callout)
            .fixedSize(horizontal: false, vertical: true)

        VStack(alignment: .leading, spacing: 6) {
            LabeledContent("Host", value: "\(details.host):\(details.port)")
            LabeledContent("Algorithm", value: details.algorithm)
            LabeledContent("Failing trust source", value: details.sourceLabel)

            Text("Presented fingerprint")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text(details.presentedFingerprint)
                .font(.system(.callout, design: .monospaced))
                .textSelection(.enabled)
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.red.opacity(0.12))
                .clipShape(RoundedRectangle(cornerRadius: 6))

            if !details.expectedFingerprints.isEmpty {
                Text("Expected fingerprint(s)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                ForEach(details.expectedFingerprints, id: \.self) { fp in
                    Text(fp)
                        .font(.system(.caption, design: .monospaced))
                        .textSelection(.enabled)
                }
            }
        }

        HStack {
            Spacer()
            Button("Close", role: .cancel, action: onDismiss)
                .buttonStyle(.borderedProminent)
        }
    }
}
