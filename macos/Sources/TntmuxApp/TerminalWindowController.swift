import AppKit
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxRenderer
import TntmuxWorkspace

/// Standalone `NSWindowController` hosting one remote tmux window (`tabbingMode = .disallowed`).
///
/// Wires direct `cols × rows` window resize (250 ms debounce), `Cmd+`/`-`/`0` font scaling,
/// flow-control **Throttled / Resume** controls, pane edit commands, and modal trust sheets.
@MainActor
public final class TerminalWindowController: NSWindowController, NSWindowDelegate {
    public struct WindowTargetKey: Hashable, Sendable {
        public let hostId: String
        public let socketName: String
        public let sessionId: String
        public let windowId: UInt64
    }

    public let targetKey: WindowTargetKey
    public let model: SessionWindowModel
    public let terminalView: TntmuxTerminalView

    public var onWindowWillClose: ((WindowTargetKey) -> Void)?
    public var onRequestOpenConnections: (() -> Void)?

    private let coreService: DesktopCoreService
    private let bannerHost: NSHostingView<TerminalBannerView>
    private let bannerHeightConstraint: NSLayoutConstraint
    private var fontSizePoints: CGFloat
    private var trustSheetWindow: NSWindow?
    private var delegateProxy: MultiDelegateProxy?

    public init(
        coreService: DesktopCoreService,
        host: SavedHost,
        sessionId: String,
        sessionName: String,
        windowId: UInt64,
        windowName: String,
        expectedIdentity: SessionIdentity?,
        preferences: AppPreferences,
        frame: NSRect = NSRect(x: 140, y: 140, width: 920, height: 600),
        fontSizePoints: Double? = nil
    ) {
        self.coreService = coreService
        self.targetKey = WindowTargetKey(
            hostId: host.id,
            socketName: host.socketName,
            sessionId: sessionId,
            windowId: windowId
        )
        let resolvedFont = CGFloat(fontSizePoints ?? preferences.defaultFontSizePoints)
        self.fontSizePoints = resolvedFont
        self.model = SessionWindowModel(
            coreService: coreService,
            host: host,
            sessionId: sessionId,
            sessionName: sessionName,
            windowId: windowId,
            windowName: windowName,
            expectedIdentity: expectedIdentity
        )
        self.terminalView = TntmuxTerminalView(
            model: model,
            preferences: preferences,
            fontSizePoints: resolvedFont
        )
        self.bannerHost = NSHostingView(rootView: TerminalBannerView.empty)
        self.bannerHeightConstraint = bannerHost.heightAnchor.constraint(equalToConstant: 0)

        let window = NSWindow(
            contentRect: frame,
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.tabbingMode = .disallowed
        window.isReleasedWhenClosed = false
        window.backgroundColor = NSColor(red: 0.051, green: 0.055, blue: 0.071, alpha: 1.0)
        window.title = "\(host.displayName) — \(windowName.isEmpty ? sessionName : windowName)"

        super.init(window: window)
        window.delegate = self
        assembleContentView(in: window)

        terminalView.onRequestFontMetricsChanged = { [weak self] in
            self?.sendCurrentWindowGrid(acquire: false, debounced: false)
        }
        let proxy = MultiDelegateProxy(terminal: terminalView, controller: self)
        self.delegateProxy = proxy
        model.delegate = proxy
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    /// Shows the window and connects its desktop VT session lease.
    public func showAndConnect() {
        showWindow(nil)
        window?.makeKeyAndOrderFront(nil)
        window?.layoutIfNeeded()
        window?.makeFirstResponder(terminalView)
        let initialGrid: WindowGrid?
        if terminalView.bounds.width > 0 && terminalView.bounds.height > 0 {
            let grid = terminalView.currentGridSize
            initialGrid = WindowGrid(columns: UInt16(grid.columns), rows: UInt16(grid.rows))
        } else {
            initialGrid = nil
        }
        model.connect(initialGrid: initialGrid)
        refreshBanner()
    }

    /// Scales font size (`Cmd+` / `Cmd-`) and refits remote `cols × rows`.
    public func adjustFontSize(delta: CGFloat) {
        fontSizePoints = min(max(fontSizePoints + delta, 8.0), 48.0)
        terminalView.updateFontSize(fontSizePoints)
    }

    /// Resets font size (`Cmd0`) to `defaultSize` and refits remote `cols × rows`.
    public func resetFontSize(to defaultSize: CGFloat = 13.0) {
        fontSizePoints = defaultSize
        terminalView.updateFontSize(fontSizePoints)
    }

    public func splitPaneBeside() {
        model.splitFocusedPane(beside: true)
    }

    public func splitPaneBelow() {
        model.splitFocusedPane(beside: false)
    }

    public func toggleZoomPane() {
        model.toggleZoomFocusedPane()
    }

    public func killActivePane() {
        model.killFocusedPane()
    }

    public func promptRenameWindow() {
        guard let window else { return }
        let alert = NSAlert()
        alert.messageText = "Rename tmux window"
        alert.informativeText = "Enter a literal window name."
        alert.addButton(withTitle: "Rename")
        alert.addButton(withTitle: "Cancel")
        let input = NSTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24))
        input.stringValue = model.windowTitle
        alert.accessoryView = input
        alert.beginSheetModal(for: window) { [weak self] response in
            guard response == .alertFirstButtonReturn else { return }
            MainActor.assumeIsolated {
                self?.model.renameWindow(to: input.stringValue)
            }
        }
    }

    public func detachAndTeardown() {
        dismissTrustSheet()
        model.disconnect()
        terminalView.teardown()
    }

    // MARK: - NSWindowDelegate

    public func windowDidResize(_ notification: Notification) {
        sendCurrentWindowGrid(acquire: false, debounced: true)
    }

    public func windowDidBecomeKey(_ notification: Notification) {
        terminalView.updateWindowPresentationState(isVisible: true, isKey: true, isHovered: false)
        window?.makeFirstResponder(terminalView)
    }

    public func windowDidResignKey(_ notification: Notification) {
        terminalView.updateWindowPresentationState(
            isVisible: window?.occlusionState.contains(.visible) ?? true,
            isKey: false,
            isHovered: false
        )
    }

    public func windowWillClose(_ notification: Notification) {
        detachAndTeardown()
        onWindowWillClose?(targetKey)
    }

    // MARK: - Private helpers

    private func assembleContentView(in window: NSWindow) {
        let root = NSView(frame: window.contentLayoutRect)
        root.translatesAutoresizingMaskIntoConstraints = true
        root.autoresizingMask = [.width, .height]

        bannerHost.translatesAutoresizingMaskIntoConstraints = false
        terminalView.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(bannerHost)
        root.addSubview(terminalView)

        NSLayoutConstraint.activate([
            bannerHost.topAnchor.constraint(equalTo: root.topAnchor),
            bannerHost.leadingAnchor.constraint(equalTo: root.leadingAnchor),
            bannerHost.trailingAnchor.constraint(equalTo: root.trailingAnchor),
            bannerHeightConstraint,
            terminalView.topAnchor.constraint(equalTo: bannerHost.bottomAnchor),
            terminalView.leadingAnchor.constraint(equalTo: root.leadingAnchor),
            terminalView.trailingAnchor.constraint(equalTo: root.trailingAnchor),
            terminalView.bottomAnchor.constraint(equalTo: root.bottomAnchor),
        ])
        window.contentView = root
    }

    private func sendCurrentWindowGrid(acquire: Bool, debounced: Bool) {
        let grid = terminalView.currentGridSize
        model.requestWindowSize(
            WindowGrid(columns: UInt16(grid.columns), rows: UInt16(grid.rows)),
            acquire: acquire,
            debounced: debounced
        )
    }

    fileprivate func handleModelStateChanged() {
        window?.title = "\(model.host.displayName) — \(model.windowTitle)"
        refreshBanner()
        if case .trustRequired(let prompt) = model.connectionState {
            presentTrustSheet(prompt)
        }
    }

    private func refreshBanner() {
        if model.hasPausedPanes {
            bannerHost.rootView = TerminalBannerView(
                kind: .throttled,
                message: "Pane output throttled by tmux flow control",
                primaryTitle: "Resume",
                secondaryTitle: "Refresh",
                onPrimary: { [weak self] in self?.model.resumePausedPanes() },
                onSecondary: { [weak self] in self?.model.refreshPausedPanes() }
            )
            bannerHeightConstraint.constant = 32
            return
        }

        switch model.connectionState {
        case .live:
            bannerHost.rootView = .empty
            bannerHeightConstraint.constant = 0
        case .connecting:
            bannerHost.rootView = TerminalBannerView(
                kind: .info,
                message: "Connecting to \(model.host.displayName)…",
                primaryTitle: nil,
                secondaryTitle: nil,
                onPrimary: nil,
                onSecondary: nil
            )
            bannerHeightConstraint.constant = 28
        case .error(let msg):
            bannerHost.rootView = TerminalBannerView(
                kind: .error,
                message: msg,
                primaryTitle: "Reconnect",
                secondaryTitle: nil,
                onPrimary: { [weak self] in self?.showAndConnect() },
                onSecondary: nil
            )
            bannerHeightConstraint.constant = 34
        case .closed(let msg):
            bannerHost.rootView = TerminalBannerView(
                kind: .info,
                message: msg,
                primaryTitle: "Reconnect",
                secondaryTitle: nil,
                onPrimary: { [weak self] in self?.showAndConnect() },
                onSecondary: nil
            )
            bannerHeightConstraint.constant = 34
        case .trustRequired:
            bannerHost.rootView = TerminalBannerView(
                kind: .error,
                message: "SSH host key verification required",
                primaryTitle: nil,
                secondaryTitle: nil,
                onPrimary: nil,
                onSecondary: nil
            )
            bannerHeightConstraint.constant = 32
        case .disconnected:
            bannerHost.rootView = .empty
            bannerHeightConstraint.constant = 0
        }
    }

    private func presentTrustSheet(_ prompt: TrustPromptPresentation) {
        guard let parentWindow = window, trustSheetWindow == nil else { return }
        let sheetView = TrustPromptSheet(
            prompt: prompt,
            onAcceptFirstContact: { [weak self] details in
                guard let self else { return }
                let browser = HostBrowserService(coreService: self.coreService)
                Task { @MainActor in
                    do {
                        _ = try await browser.acceptFirstContact(details)
                        self.dismissTrustSheet()
                        self.showAndConnect()
                    } catch let error as TntmuxError {
                        self.dismissTrustSheet()
                        self.model.reportError(HostBrowserService.describe(error))
                    } catch {
                        self.dismissTrustSheet()
                        self.model.reportError("Could not save the host key pin.")
                    }
                }
            },
            onDismiss: { [weak self] in
                self?.dismissTrustSheet()
            }
        )
        let hosting = NSHostingController(rootView: sheetView)
        let sheetWin = NSWindow(contentViewController: hosting)
        sheetWin.styleMask = [.titled]
        trustSheetWindow = sheetWin
        parentWindow.beginSheet(sheetWin)
    }

    private func dismissTrustSheet() {
        if let sheet = trustSheetWindow, let parent = window {
            parent.endSheet(sheet)
        }
        trustSheetWindow = nil
    }
}

@MainActor
private final class MultiDelegateProxy: SessionWindowModelDelegate {
    private weak var terminal: TntmuxTerminalView?
    private weak var controller: TerminalWindowController?

    init(terminal: TntmuxTerminalView, controller: TerminalWindowController) {
        self.terminal = terminal
        self.controller = controller
    }

    func sessionWindowModelDidUpdateState(_ model: SessionWindowModel) {
        terminal?.sessionWindowModelDidUpdateState(model)
        controller?.handleModelStateChanged()
    }

    func sessionWindowModel(
        _ model: SessionWindowModel,
        didReceivePaneSnapshot snapshot: VtRenderSnapshot,
        forPane paneId: UInt64
    ) {
        terminal?.sessionWindowModel(model, didReceivePaneSnapshot: snapshot, forPane: paneId)
    }

    func sessionWindowModel(
        _ model: SessionWindowModel,
        didRequestClipboardWrite text: String,
        fromPane paneId: UInt64
    ) {
        terminal?.sessionWindowModel(model, didRequestClipboardWrite: text, fromPane: paneId)
    }

    func sessionWindowModel(_ model: SessionWindowModel, didRingBellInPane paneId: UInt64) {
        terminal?.sessionWindowModel(model, didRingBellInPane: paneId)
    }

    func sessionWindowModelDidRequestRenameWindow(_ model: SessionWindowModel) {
        controller?.promptRenameWindow()
    }

    func sessionWindowModelDidRequestNewWindow(_ model: SessionWindowModel) {
        controller?.onRequestOpenConnections?()
    }
}

private struct TerminalBannerView: View {
    enum Kind {
        case none
        case info
        case throttled
        case error
    }

    let kind: Kind
    let message: String
    let primaryTitle: String?
    let secondaryTitle: String?
    let onPrimary: (() -> Void)?
    let onSecondary: (() -> Void)?

    static let empty = TerminalBannerView(
        kind: .none,
        message: "",
        primaryTitle: nil,
        secondaryTitle: nil,
        onPrimary: nil,
        onSecondary: nil
    )

    var body: some View {
        if kind != .none {
            HStack(spacing: 10) {
                Text(message)
                    .font(.caption.weight(.medium))
                    .lineLimit(1)
                Spacer()
                if let secondaryTitle, let onSecondary {
                    Button(secondaryTitle, action: onSecondary)
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                }
                if let primaryTitle, let onPrimary {
                    Button(primaryTitle, action: onPrimary)
                        .buttonStyle(.borderedProminent)
                        .controlSize(.small)
                }
            }
            .padding(.horizontal, 12)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(backgroundColor)
        }
    }

    private var backgroundColor: Color {
        switch kind {
        case .none: .clear
        case .info: Color.accentColor.opacity(0.16)
        case .throttled: Color.orange.opacity(0.24)
        case .error: Color.red.opacity(0.24)
        }
    }
}
