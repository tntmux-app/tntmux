import Foundation
import TntmuxFFI
import TntmuxModel

/// Snapshot of a saved or discovered SSH host's tmux sessions and windows.
public struct HostSessionDiscoveryResult: Sendable {
    public let sessions: [SessionWindows]
    public let trustPrompt: TrustPromptPresentation?
    public let passwordRequired: Bool
    public let errorMessage: String?

    public init(
        sessions: [SessionWindows] = [],
        trustPrompt: TrustPromptPresentation? = nil,
        passwordRequired: Bool = false,
        errorMessage: String? = nil
    ) {
        self.sessions = sessions
        self.trustPrompt = trustPrompt
        self.passwordRequired = passwordRequired
        self.errorMessage = errorMessage
    }
}

/// Async helper wrapping blocking Rust FFI discovery and session-listing RPCs off the main thread.
public final class HostBrowserService: Sendable {
    private let coreService: DesktopCoreService

    public init(coreService: DesktopCoreService) {
        self.coreService = coreService
    }

    /// Discovers Tailscale peers via the local Tailscale command-line tool off the UI thread.
    ///
    /// Returns an empty list when Tailscale is absent or stopped rather than treating it as an
    /// error in the Connections browser.
    public func discoverTailscalePeers() async -> [TailscalePeer] {
        let core = coreService.core
        return await Task.detached(priority: .userInitiated) {
            (try? core.discoverTailscalePeers()) ?? []
        }.value
    }

    /// Reads concrete host aliases from `~/.ssh/config` read-only off the UI thread.
    public func loadSshConfigAliases() async -> [SshConfigHostRecord] {
        let service = coreService
        return await Task.detached(priority: .userInitiated) {
            (try? service.loadSshConfigHosts()) ?? []
        }.value
    }

    /// Lists sessions and their windows for `host` off the UI thread, converting trust errors into
    /// structured [`TrustPromptPresentation`] prompts.
    public func listSessionWindows(for host: SavedHost) async -> HostSessionDiscoveryResult {
        let core = coreService.core
        let config = host.toCoreHostConfig()
        let socket = host.socketName
        return await Task.detached(priority: .userInitiated) {
            do {
                let sessions = try core.listSessionWindows(host: config, socketName: socket)
                return HostSessionDiscoveryResult(sessions: sessions)
            } catch let error as TntmuxError {
                if let prompt = TrustPromptPresentation.from(error: error) {
                    return HostSessionDiscoveryResult(trustPrompt: prompt)
                }
                if case .Auth = error, host.authFlavor == .password {
                    return HostSessionDiscoveryResult(passwordRequired: true)
                }
                return HostSessionDiscoveryResult(errorMessage: Self.describe(error))
            } catch {
                return HostSessionDiscoveryResult(errorMessage: String(describing: error))
            }
        }.value
    }

    /// Creates a new detached tmux session on `host` off the UI thread.
    public func createSession(
        on host: SavedHost,
        name: String
    ) async -> Result<CreatedTarget, TntmuxError> {
        let core = coreService.core
        let config = host.toCoreHostConfig()
        let socket = host.socketName
        return await Task.detached(priority: .userInitiated) {
            do {
                return .success(try core.newSession(host: config, socketName: socket, name: name))
            } catch let error as TntmuxError {
                return .failure(error)
            } catch {
                return .failure(.Internal(retry: .transient))
            }
        }.value
    }

    /// Creates a new detached tmux window inside `session` on `host` off the UI thread.
    public func createWindow(
        on host: SavedHost,
        session: SessionInfo,
        name: String?
    ) async -> Result<CreatedTarget, TntmuxError> {
        let core = coreService.core
        let config = host.toCoreHostConfig()
        let socket = host.socketName
        return await Task.detached(priority: .userInitiated) {
            do {
                let target = try core.newWindow(
                    host: config,
                    socketName: socket,
                    sessionId: session.id,
                    expected: session.identity,
                    name: name
                )
                return .success(target)
            } catch let error as TntmuxError {
                return .failure(error)
            } catch {
                return .failure(.Internal(retry: .transient))
            }
        }.value
    }

    /// Pins a verified first-contact host key with today's UTC `YYYY-MM-DD` stamp.
    public func acceptFirstContact(_ details: TrustPromptPresentation.FirstContactDetails) async
        throws -> Bool
    {
        let service = coreService
        let contact = details.contact
        let pinnedOn = Self.todayUtcDateString()
        return try await Task.detached(priority: .userInitiated) {
            try service.acceptHostKey(contact, pinnedOn: pinnedOn)
        }.value
    }

    public static func todayUtcDateString(now: Date = Date()) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter.string(from: now)
    }

    public static func describe(_ error: TntmuxError) -> String {
        switch error {
        case .Connect:
            return "Could not reach the SSH host."
        case .Auth:
            return "SSH authentication failed. Check your username, agent, or saved credentials."
        case .TmuxMissing:
            return "tmux is not installed on the remote host."
        case .TmuxTooOld(let found, _):
            return "Remote tmux (\(found ?? "unknown")) is older than the minimum required 3.2."
        case .SessionNotFound(let name, _):
            return name.map { "Session '\($0)' was not found." }
                ?? "No tmux server is running on this host."
        case .TargetChanged:
            return "The remote tmux server or session was replaced."
        case .WindowGone:
            return "The tmux window was closed."
        case .PaneGone:
            return "The tmux pane was closed."
        case .CheckReauth:
            return "Tailscale SSH sign-in did not complete."
        case .HostKeySource:
            return "Could not read local host-key trust files."
        case .PinStore:
            return "Could not read or update TNTmux's host pin store."
        case .RetryableTransport:
            return "The SSH connection dropped."
        case .Closed:
            return "The session closed."
        case .Rejected(_, _, let detail):
            return detail ?? "tmux rejected the command."
        case .Busy:
            return "Another layout or sizing request is already pending."
        case .Timeout:
            return "The remote tmux server did not respond in time."
        default:
            return String(describing: error)
        }
    }
}
