import Foundation
import TntmuxFFI
import TntmuxModel

/// Builds offline Tier 1 support reports (with opt-in Tier 2 setup summary) matching Android's
/// privacy boundaries: zero hostnames, zero user paths, zero credentials, and zero terminal text.
public enum SupportReportBuilder {
    public struct SetupSummary: Sendable, Equatable {
        public let savedHostCount: Int
        public let tailscaleHostCount: Int
        public let sshKeyHostCount: Int
        public let passwordHostCount: Int
        public let openWindowCount: Int
        public let sizingPolicy: WindowSizingPolicy
        public let capUnfocused30Fps: Bool

        public init(
            savedHostCount: Int,
            tailscaleHostCount: Int,
            sshKeyHostCount: Int,
            passwordHostCount: Int,
            openWindowCount: Int,
            sizingPolicy: WindowSizingPolicy,
            capUnfocused30Fps: Bool
        ) {
            self.savedHostCount = savedHostCount
            self.tailscaleHostCount = tailscaleHostCount
            self.sshKeyHostCount = sshKeyHostCount
            self.passwordHostCount = passwordHostCount
            self.openWindowCount = openWindowCount
            self.sizingPolicy = sizingPolicy
            self.capUnfocused30Fps = capUnfocused30Fps
        }
    }

    public static func buildReport(
        flavor: BundleFlavor,
        appVersion: String,
        buildNumber: String,
        osVersion: String,
        energy: EnergySnapshot,
        recentWarnings: [String],
        storedCrashCount: Int,
        includeTier2Setup: Bool,
        setup: SetupSummary?
    ) -> String {
        var lines: [String] = []
        lines.append("TNTmux macOS Support Report (Tier 1)")
        lines.append("App: \(flavor.displayName) \(appVersion) (build \(buildNumber))\(flavor.isAlpha ? " [Alpha]" : "")")
        lines.append("Bundle: \(flavor.bundleIdentifier)")
        lines.append("OS: macOS \(osVersion)")
        lines.append("Stored local crash reports: \(storedCrashCount)")
        lines.append("")
        lines.append("## Energy & transport counters")
        lines.append("Observed anonymous hosts: \(energy.hosts.count)")
        for host in energy.hosts {
            let failures = host.connectFailures.reduce(UInt64(0)) { $0 + $1.count }
            let wireIn = host.wireInActive + host.wireInDormant
            let wireOut = host.wireOutActive + host.wireOutDormant
            lines.append(
                "- host=\(host.host) opened=\(host.connectionsOpened) "
                    + "live=\(host.liveConnections) dormant=\(host.dormantConnections) "
                    + "failures=\(failures) wireIn=\(wireIn) wireOut=\(wireOut) "
                    + "probesInactive=\(host.probesWhileInactive)"
            )
        }

        if !recentWarnings.isEmpty {
            lines.append("")
            lines.append("## Recent sanitized warnings (\(recentWarnings.count))")
            for warning in recentWarnings.suffix(32) {
                lines.append("- \(DiagnosticsSanitizer.sanitize(warning, maxChars: 256))")
            }
        }

        if includeTier2Setup, let setup {
            lines.append("")
            lines.append("## Setup summary (Tier 2 — user opted in)")
            lines.append("Saved hosts: \(setup.savedHostCount) (tailscale=\(setup.tailscaleHostCount), ssh_key=\(setup.sshKeyHostCount), password=\(setup.passwordHostCount))")
            lines.append("Open windows: \(setup.openWindowCount)")
            lines.append("Sizing policy: \(setup.sizingPolicy.rawValue)")
            lines.append("Unfocused 30 fps cap: \(setup.capUnfocused30Fps)")
        }

        return lines.joined(separator: "\n") + "\n"
    }
}
