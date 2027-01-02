import Foundation
import TntmuxFFI

/// Source-aware presentation model for SSH host-key verification prompts and hard-fail blocks.
///
/// Distinguishes first-contact TOFU prompts (including key-algorithm downgrade warnings) from
/// terminal mismatch and revocation failures, explicitly attributing the failing trust source
/// (`Tailscale`, `~/.ssh/known_hosts`, or `TNTmux pin store`) and never allowing a bypass.
public enum TrustPromptPresentation: Sendable, Equatable {
    case firstContact(FirstContactDetails)
    case terminalBlock(TerminalBlockDetails)

    public struct FirstContactDetails: Sendable, Equatable {
        public let host: String
        public let port: UInt16
        public let algorithm: String
        public let fingerprintSha256: String
        public let publicKeyOpenssh: String
        public let knownOtherAlgorithms: [String]
        public let isAlgorithmChangeWarning: Bool
        public let title: String
        public let message: String

        public var contact: HostKeyFirstContact {
            HostKeyFirstContact(
                host: host,
                port: port,
                algorithm: algorithm,
                fingerprintSha256: fingerprintSha256,
                publicKeyOpenssh: publicKeyOpenssh,
                knownOtherAlgorithms: knownOtherAlgorithms
            )
        }
    }

    public struct TerminalBlockDetails: Sendable, Equatable {
        public let isRevoked: Bool
        public let host: String
        public let port: UInt16
        public let algorithm: String
        public let presentedFingerprint: String
        public let expectedFingerprints: [String]
        public let source: HostKeyTrustSource
        public let sourceLabel: String
        public let title: String
        public let guidance: String
        /// Always `false`: mismatches and revocations are terminal hard-fails.
        public let canContinueAnyway: Bool = false
    }

    public static func from(error: TntmuxError) -> TrustPromptPresentation? {
        switch error {
        case .HostKeyUnknown(let contact, _):
            let hasOtherAlgs = !contact.knownOtherAlgorithms.isEmpty
            let title =
                hasOtherAlgs
                ? "New host key algorithm for \(contact.host)"
                : "Verify SSH host key for \(contact.host)"
            let message: String
            if hasOtherAlgs {
                let algs = contact.knownOtherAlgorithms.joined(separator: ", ")
                message =
                    "This host already has a pinned key (\(algs)), but presented an unpinned "
                    + "\(contact.algorithm) key. Verify the fingerprint before pinning."
            } else {
                message =
                    "TNTmux has not connected to \(contact.host):\(contact.port) before. "
                    + "Confirm this fingerprint matches your server before pinning it."
            }
            return .firstContact(
                FirstContactDetails(
                    host: contact.host,
                    port: contact.port,
                    algorithm: contact.algorithm,
                    fingerprintSha256: contact.fingerprintSha256,
                    publicKeyOpenssh: contact.publicKeyOpenssh,
                    knownOtherAlgorithms: contact.knownOtherAlgorithms,
                    isAlgorithmChangeWarning: hasOtherAlgs,
                    title: title,
                    message: message
                )
            )

        case .HostKeyMismatch(let host, let port, let algorithm, let expected, let got, let source, _):
            let label = trustSourceLabel(source)
            return .terminalBlock(
                TerminalBlockDetails(
                    isRevoked: false,
                    host: host,
                    port: port,
                    algorithm: algorithm,
                    presentedFingerprint: got,
                    expectedFingerprints: expected,
                    source: source,
                    sourceLabel: label,
                    title: "Host key mismatch for \(host)",
                    guidance: remediationGuidance(
                        for: source,
                        host: host,
                        port: port,
                        isRevoked: false
                    )
                )
            )

        case .HostKeyRevoked(let host, let port, let algorithm, let fingerprint, let source, _):
            let label = trustSourceLabel(source)
            return .terminalBlock(
                TerminalBlockDetails(
                    isRevoked: true,
                    host: host,
                    port: port,
                    algorithm: algorithm,
                    presentedFingerprint: fingerprint,
                    expectedFingerprints: [],
                    source: source,
                    sourceLabel: label,
                    title: "Revoked host key for \(host)",
                    guidance: remediationGuidance(
                        for: source,
                        host: host,
                        port: port,
                        isRevoked: true
                    )
                )
            )

        default:
            return nil
        }
    }

    public static func trustSourceLabel(_ source: HostKeyTrustSource) -> String {
        switch source {
        case .tailnet: return "Tailscale"
        case .knownHosts: return "~/.ssh/known_hosts"
        case .appPinStore: return "TNTmux pin store"
        }
    }

    private static func remediationGuidance(
        for source: HostKeyTrustSource,
        host: String,
        port: UInt16,
        isRevoked: Bool
    ) -> String {
        let hostTarget = port == 22 ? host : "[\(host)]:\(port)"
        switch source {
        case .appPinStore:
            if isRevoked {
                return "This key is marked revoked in the TNTmux pin store. Inspect Host Key "
                    + "Settings before connecting."
            }
            return "The presented key conflicts with your saved pin in the TNTmux pin store. "
                + "If this server was intentionally rebuilt, remove its old pin in Settings > Host Keys."
        case .knownHosts:
            if isRevoked {
                return "This key is marked @revoked in ~/.ssh/known_hosts (read-only to TNTmux). "
                    + "Verify the server's key before updating ~/.ssh/known_hosts."
            }
            return "The presented key conflicts with an entry in ~/.ssh/known_hosts (read-only to "
                + "TNTmux). If this server was intentionally rebuilt, update ~/.ssh/known_hosts "
                + "with: ssh-keygen -R \(hostTarget)"
        case .tailnet:
            if isRevoked {
                return "This key is marked revoked by Tailscale. Check the machine's key status in "
                    + "your Tailscale admin console before retrying."
            }
            return "The presented key conflicts with the SSH host key distributed by Tailscale. "
                + "Check the machine's key in your Tailscale admin console before retrying."
        }
    }
}
