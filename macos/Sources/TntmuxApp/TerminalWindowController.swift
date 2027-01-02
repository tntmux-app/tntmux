import AppKit
import QuartzCore
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxRenderer
import TntmuxWorkspace

/// Standalone `NSWindowController` hosting one remote tmux window (`tabbingMode = .disallowed`).
///
/// Wires direct `cols × rows` window resize (250 ms debounce), `Cmd+`/`-`/`0` font scaling,
/// ADR 0010 background hover/focus sizing (`HoverSizingStateMachine`), ADR 0007 5-second occlusion
/// output pause and sleep/wake recovery (`OcclusionPauseStateMachine`), flow-control banners,
/// pane edit commands, and modal trust/password sheets.
@MainActor
public final class TerminalWindowController: NSWindowController, NSWindowDelegate {
    public struct WindowTargetKey: Hashable, Sendable {
        public let hostId: String
        public let socketName: String
        public let sessionId: String
        public let windowId: UInt64
    }

    public let persistenceId: String
    public let targetKey: WindowTargetKey
    public let model: SessionWindowModel
    public let terminalView: TntmuxTerminalView

    public var onWindowWillClose: ((WindowTargetKey) -> Void)?
    public var onRequestOpenConnections: (() -> Void)?
    public var onWindowGeometryOrIdentityChanged: (() -> Void)?
    public var onHostPasswordSavedChanged: ((String, Bool) -> Void)?

    public private(set) var hoverSizing: HoverSizingStateMachine
    public private(set) var occlusionPause = OcclusionPauseStateMachine()

    private let coreService: DesktopCoreService
    private let credentialSource: MacOSCredentialSource?
    private let bannerHost: NSHostingView<TerminalBannerView>
    private let bannerHeightConstraint: NSLayoutConstraint
    private var fontSizePoints: CGFloat
    private var modalSheetWindow: NSWindow?
    private var delegateProxy: MultiDelegateProxy?
    private var hoverTimerItem: DispatchWorkItem?
    private var occlusionTimerItem: DispatchWorkItem?
    private var isTerminatingApp: Bool = false
    private var lastReportedConnectionState: WindowConnectionState = .disconnected
    private var lastSavedRecordSnapshot: SavedOpenWindow?

    public init(
        persistenceId: String = UUID().uuidString.lowercased(),
        coreService: DesktopCoreService,
        credentialSource: MacOSCredentialSource? = nil,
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
        self.persistenceId = persistenceId
        self.coreService = coreService
        self.credentialSource = credentialSource
        self.targetKey = WindowTargetKey(
            hostId: host.id,
            socketName: host.socketName,
            sessionId: sessionId,
            windowId: windowId
        )
        let resolvedFont = CGFloat(fontSizePoints ?? preferences.defaultFontSizePoints)
        self.fontSizePoints = resolvedFont
        self.hoverSizing = HoverSizingStateMachine(
            policy: preferences.sizingPolicy,
            overrideMode: .followPolicy,
            hoverDebounceMillis: preferences.hoverDebounceMillis,
            releaseGraceSeconds: preferences.releaseGraceSeconds
        )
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
        // Auto Layout constrains the banner to the window width and explicit height, so disable
        // SwiftUI size propagation; otherwise EmptyView's zero max size collapses the window width
        // to zero.
        self.bannerHost.sizingOptions = []
        self.bannerHost.isHidden = true
        self.bannerHeightConstraint = bannerHost.heightAnchor.constraint(equalToConstant: 0)

        let styleMask: NSWindow.StyleMask = [.titled, .closable, .miniaturizable, .resizable]
        let contentRect = NSWindow.contentRect(forFrameRect: frame, styleMask: styleMask)
        let window = NSWindow(
            contentRect: contentRect,
            styleMask: styleMask,
            backing: .buffered,
            defer: false
        )
        window.minSize = NSSize(
            width: ScreenFrameClamping.minWidth,
            height: ScreenFrameClamping.minHeight
        )
        window.setFrame(frame, display: false)
        window.tabbingMode = .disallowed
        window.isReleasedWhenClosed = false
        window.backgroundColor = NSColor(red: 0.051, green: 0.055, blue: 0.071, alpha: 1.0)
        window.title = "\(host.displayName) — \(windowName.isEmpty ? sessionName : windowName)"

        super.init(window: window)
        window.delegate = self
        assembleContentView(in: window)

        terminalView.onRequestFontMetricsChanged = { [weak self] in
            guard let self else { return }
            if self.hoverSizing.isPinHeld {
                self.sendCurrentWindowGrid(acquire: false, debounced: false)
            }
            self.notifySavedRecordChangedIfNeeded()
        }
        terminalView.onPointerHoverEntered = { [weak self] isTopMost, isSuppressed in
            guard let self else { return }
            self.driveHoverSizing(
                .pointerEntered(isTopMost: isTopMost, isInteractionSuppressed: isSuppressed)
            )
            self.syncRendererPresentation()
        }
        terminalView.onPointerHoverExited = { [weak self] in
            guard let self else { return }
            self.driveHoverSizing(.pointerExited)
            self.syncRendererPresentation()
        }
        let proxy = MultiDelegateProxy(terminal: terminalView, controller: self)
        self.delegateProxy = proxy
        model.delegate = proxy
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    /// Captures the current standalone window geometry, font size, and checked session identity for
    /// durable persistence in `windows.json`.
    public func makeSavedRecord() -> SavedOpenWindow {
        let frame = window?.frame ?? NSRect(x: 140, y: 140, width: 920, height: 600)
        let id = model.sessionIdentity ?? model.expectedIdentity
        return SavedOpenWindow(
            id: persistenceId,
            hostId: model.host.id,
            socketName: model.host.socketName,
            sessionId: model.sessionId,
            sessionName: model.sessionName,
            windowId: model.windowId,
            windowName: model.windowTitle,
            serverPid: id?.serverPid,
            serverStarted: id?.serverStarted,
            sessionCreated: id?.sessionCreated,
            frameX: Double(frame.origin.x),
            frameY: Double(frame.origin.y),
            frameWidth: Double(frame.size.width),
            frameHeight: Double(frame.size.height),
            fontSizePoints: Double(fontSizePoints)
        )
    }

    /// Shows the window and connects its desktop VT session lease.
    ///
    /// Pass `activateKey: false` when restoring background windows on launch so unfocused restored
    /// windows attach passively in `.following` without stealing tmux size from another client.
    public func showAndConnect(activateKey: Bool = true) {
        window?.layoutIfNeeded()
        if activateKey {
            showWindow(nil)
            window?.makeKeyAndOrderFront(nil)
            window?.makeFirstResponder(terminalView)
        } else {
            window?.orderFront(nil)
        }

        if !isCurrentlyVisible {
            driveHoverSizing(.windowOccluded)
            driveOcclusionPause(.becameOccluded)
        } else if activateKey {
            driveHoverSizing(.windowBecameKey)
        } else {
            driveHoverSizing(.policyChanged(hoverSizing.policy))
        }

        // Connect without a stale pre-connect `initialGrid`; once `.live` arrives,
        // `reconcileLiveStateWithMachines()` applies the current live pin and occlusion state.
        model.connect(initialGrid: nil)
        syncRendererPresentation()
        refreshBanner()
    }

    /// Updates global preferences on this open window.
    public func applyPreferences(_ preferences: AppPreferences) {
        terminalView.preferences = preferences
        hoverSizing.hoverDebounceSeconds = max(0, Double(preferences.hoverDebounceMillis) / 1000.0)
        hoverSizing.releaseGraceSeconds = max(0, Double(preferences.releaseGraceSeconds))
        driveHoverSizing(.policyChanged(preferences.sizingPolicy))
        syncRendererPresentation()
    }

    /// Sets this window's View-menu sizing override (**Fit to window**, **Follow window size**, or
    /// **Use Default Policy**).
    public func setSizingOverride(_ overrideMode: WindowSizingOverride) {
        driveHoverSizing(.overrideChanged(overrideMode))
    }

    /// Scales font size (`Cmd+` / `Cmd-`) and refits remote `cols × rows` when pinned.
    public func adjustFontSize(delta: CGFloat) {
        fontSizePoints = min(max(fontSizePoints + delta, 8.0), 48.0)
        terminalView.updateFontSize(fontSizePoints)
    }

    /// Resets font size (`Cmd0`) to `defaultSize` and refits remote `cols × rows` when pinned.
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

    // MARK: - Power & sleep lifecycle hooks

    public func handleDisplaySlept() {
        driveHoverSizing(.displaySlept)
        syncRendererPresentation()
    }

    public func handleScreenLocked() {
        driveHoverSizing(.screenLocked)
        syncRendererPresentation()
    }

    public func handleSystemWillSleep() {
        driveHoverSizing(.systemWillSleep)
        driveOcclusionPause(.systemWillSleep)
        syncRendererPresentation()
    }

    public func handleSystemDidWake() {
        let visible = isCurrentlyVisible
        let key = window?.isKeyWindow ?? false
        driveHoverSizing(.systemDidWake(isVisible: visible, isKey: key))
        driveOcclusionPause(.systemDidWake(isVisible: visible))
        syncRendererPresentation()
    }

    public func prepareForAppTermination() {
        isTerminatingApp = true
        driveHoverSizing(.appWillTerminate)
        detachAndTeardown()
    }

    public func detachAndTeardown() {
        cancelHoverTimer()
        cancelOcclusionTimer()
        dismissModalSheet()
        model.disconnect()
        terminalView.teardown()
    }

    // MARK: - NSWindowDelegate

    public func windowDidResize(_ notification: Notification) {
        if hoverSizing.isPinHeld {
            sendCurrentWindowGrid(acquire: false, debounced: true)
        }
        notifySavedRecordChangedIfNeeded()
    }

    public func windowDidMove(_ notification: Notification) {
        notifySavedRecordChangedIfNeeded()
    }

    public func windowDidBecomeKey(_ notification: Notification) {
        driveHoverSizing(.windowBecameKey)
        driveOcclusionPause(.becameVisible)
        syncRendererPresentation()
        window?.makeFirstResponder(terminalView)
    }

    public func windowDidResignKey(_ notification: Notification) {
        driveHoverSizing(.windowResignedKey)
        syncRendererPresentation()
    }

    public func windowDidMiniaturize(_ notification: Notification) {
        driveHoverSizing(.windowMinimized)
        driveOcclusionPause(.becameOccluded)
        syncRendererPresentation()
    }

    public func windowDidDeminiaturize(_ notification: Notification) {
        let hover = terminalView.evaluatePointerHoverState()
        driveHoverSizing(
            .occlusionExposed(
                pointerInside: hover.pointerInside,
                isTopMost: hover.isTopMost,
                isInteractionSuppressed: hover.isSuppressed
            )
        )
        driveOcclusionPause(.becameVisible)
        syncRendererPresentation()
    }

    public func windowDidChangeOcclusionState(_ notification: Notification) {
        if isCurrentlyVisible {
            let hover = terminalView.evaluatePointerHoverState()
            driveHoverSizing(
                .occlusionExposed(
                    pointerInside: hover.pointerInside,
                    isTopMost: hover.isTopMost,
                    isInteractionSuppressed: hover.isSuppressed
                )
            )
            driveOcclusionPause(.becameVisible)
        } else {
            driveHoverSizing(.windowOccluded)
            driveOcclusionPause(.becameOccluded)
        }
        syncRendererPresentation()
    }

    public func windowWillClose(_ notification: Notification) {
        driveHoverSizing(.windowClosed)
        detachAndTeardown()
        if !isTerminatingApp {
            onWindowWillClose?(targetKey)
        }
    }

    // MARK: - State machine drivers

    private var isCurrentlyVisible: Bool {
        guard let window else { return false }
        return !window.isMiniaturized && window.occlusionState.contains(.visible)
    }

    private func driveHoverSizing(_ event: HoverSizingEvent) {
        let commands = hoverSizing.handle(event, now: CACurrentMediaTime())
        for command in commands {
            switch command {
            case .acquirePin:
                sendCurrentWindowGrid(acquire: true, debounced: false)
            case .releasePin:
                model.releaseWindowSize()
            case .scheduleTimer(let delaySeconds):
                scheduleHoverTimer(after: delaySeconds)
            case .cancelTimer:
                cancelHoverTimer()
            }
        }
    }

    private func scheduleHoverTimer(after delaySeconds: Double) {
        cancelHoverTimer()
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.hoverTimerItem = nil
                if case .hoverDebounce = self.hoverSizing.state {
                    let status = self.terminalView.evaluatePointerHoverState()
                    if !status.pointerInside || !status.isTopMost || status.isSuppressed {
                        self.driveHoverSizing(.pointerExited)
                        self.syncRendererPresentation()
                        return
                    }
                }
                self.driveHoverSizing(.timerFired)
                self.syncRendererPresentation()
            }
        }
        hoverTimerItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0, delaySeconds), execute: item)
    }

    private func cancelHoverTimer() {
        hoverTimerItem?.cancel()
        hoverTimerItem = nil
    }

    private func driveOcclusionPause(_ event: OcclusionPauseStateMachine.Event) {
        let commands = occlusionPause.handle(event, now: CACurrentMediaTime())
        for command in commands {
            switch command {
            case .schedulePauseTimer(let delaySeconds):
                scheduleOcclusionTimer(after: delaySeconds)
            case .cancelPauseTimer:
                cancelOcclusionTimer()
            case .pauseOutput:
                model.pauseOutputForOcclusion()
            case .resumeOutput:
                model.resumeOutputAfterOcclusion()
            case .reconnectAfterWake:
                // Reconnect without freezing a pre-connect grid; `.live` reconciles live pin and
                // occlusion state cleanly.
                model.connect(initialGrid: nil)
            }
        }
    }

    private func scheduleOcclusionTimer(after delaySeconds: Double) {
        cancelOcclusionTimer()
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.occlusionTimerItem = nil
                self.driveOcclusionPause(.timerFired)
            }
        }
        occlusionTimerItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0, delaySeconds), execute: item)
    }

    private func cancelOcclusionTimer() {
        occlusionTimerItem?.cancel()
        occlusionTimerItem = nil
    }

    private func syncRendererPresentation() {
        terminalView.updateWindowPresentationState(
            isVisible: isCurrentlyVisible,
            isKey: window?.isKeyWindow ?? false,
            isHovered: hoverSizing.isHovered
        )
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
        guard terminalView.bounds.width > 0 && terminalView.bounds.height > 0 else { return }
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
        notifySavedRecordChangedIfNeeded()

        let previousState = lastReportedConnectionState
        lastReportedConnectionState = model.connectionState
        if model.connectionState == .live && previousState != .live {
            reconcileLiveStateWithMachines()
        }

        switch model.connectionState {
        case .trustRequired(let prompt):
            presentTrustSheet(prompt)
        case .passwordRequired(let host):
            presentPasswordSheet(for: host)
        default:
            break
        }
    }

    /// Reconciles live session pin and occlusion state once an async connect reaches `.live`,
    /// closing any window where hover/focus/occlusion changed while SSH connect was in flight.
    private func reconcileLiveStateWithMachines() {
        if hoverSizing.isPinHeld && !model.holdsWindowSize {
            sendCurrentWindowGrid(acquire: true, debounced: false)
        } else if !hoverSizing.isPinHeld && model.holdsWindowSize {
            model.releaseWindowSize()
        }

        if occlusionPause.phase == .pausedForOcclusion && !model.isOutputPausedForOcclusion {
            model.pauseOutputForOcclusion()
        } else if occlusionPause.phase == .streaming && model.isOutputPausedForOcclusion {
            model.resumeOutputAfterOcclusion()
        }
    }

    private func notifySavedRecordChangedIfNeeded() {
        let current = makeSavedRecord()
        guard current != lastSavedRecordSnapshot else { return }
        lastSavedRecordSnapshot = current
        onWindowGeometryOrIdentityChanged?()
    }

    private func setBanner(_ view: TerminalBannerView, height: CGFloat) {
        let heightChanged = bannerHeightConstraint.constant != height
        bannerHost.rootView = view
        bannerHeightConstraint.constant = height
        bannerHost.isHidden = height <= 0
        if heightChanged {
            window?.layoutIfNeeded()
        }
    }

    private func refreshBanner() {
        if model.hasPausedPanes {
            setBanner(
                TerminalBannerView(
                    kind: .throttled,
                    message: "Pane output throttled by tmux flow control",
                    primaryTitle: "Resume",
                    secondaryTitle: "Refresh",
                    onPrimary: { [weak self] in self?.model.resumePausedPanes() },
                    onSecondary: { [weak self] in self?.model.refreshPausedPanes() }
                ),
                height: 32
            )
            return
        }

        switch model.connectionState {
        case .live:
            setBanner(.empty, height: 0)
        case .connecting:
            setBanner(
                TerminalBannerView(
                    kind: .info,
                    message: "Connecting to \(model.host.displayName)…",
                    primaryTitle: nil,
                    secondaryTitle: nil,
                    onPrimary: nil,
                    onSecondary: nil
                ),
                height: 28
            )
        case .error(let msg):
            setBanner(
                TerminalBannerView(
                    kind: .error,
                    message: msg,
                    primaryTitle: "Reconnect",
                    secondaryTitle: nil,
                    onPrimary: { [weak self] in self?.showAndConnect() },
                    onSecondary: nil
                ),
                height: 34
            )
        case .closed(let msg):
            setBanner(
                TerminalBannerView(
                    kind: .info,
                    message: msg,
                    primaryTitle: "Reconnect",
                    secondaryTitle: nil,
                    onPrimary: { [weak self] in self?.showAndConnect() },
                    onSecondary: nil
                ),
                height: 34
            )
        case .trustRequired:
            setBanner(
                TerminalBannerView(
                    kind: .error,
                    message: "SSH host key verification required",
                    primaryTitle: nil,
                    secondaryTitle: nil,
                    onPrimary: nil,
                    onSecondary: nil
                ),
                height: 32
            )
        case .passwordRequired:
            setBanner(
                TerminalBannerView(
                    kind: .info,
                    message: "SSH password required",
                    primaryTitle: "Enter Password",
                    secondaryTitle: nil,
                    onPrimary: { [weak self] in
                        guard let self else { return }
                        self.presentPasswordSheet(for: self.model.host)
                    },
                    onSecondary: nil
                ),
                height: 32
            )
        case .disconnected:
            setBanner(.empty, height: 0)
        }
    }

    private func presentTrustSheet(_ prompt: TrustPromptPresentation) {
        guard let parentWindow = window, modalSheetWindow == nil else { return }
        let sheetView = TrustPromptSheet(
            prompt: prompt,
            onAcceptFirstContact: { [weak self] details in
                guard let self else { return }
                let browser = HostBrowserService(coreService: self.coreService)
                Task { @MainActor in
                    do {
                        _ = try await browser.acceptFirstContact(details)
                        self.dismissModalSheet()
                        self.showAndConnect()
                    } catch let error as TntmuxError {
                        self.dismissModalSheet()
                        self.model.reportError(HostBrowserService.describe(error))
                    } catch {
                        self.dismissModalSheet()
                        self.model.reportError("Could not save the host key pin.")
                    }
                }
            },
            onDismiss: { [weak self] in
                self?.dismissModalSheet()
            }
        )
        let hosting = NSHostingController(rootView: sheetView)
        let sheetWin = NSWindow(contentViewController: hosting)
        sheetWin.styleMask = [.titled]
        modalSheetWindow = sheetWin
        parentWindow.beginSheet(sheetWin)
    }

    private func presentPasswordSheet(for host: SavedHost) {
        guard let parentWindow = window, modalSheetWindow == nil, let credentialSource else {
            return
        }
        let sheetView = PasswordPromptSheet(
            host: host,
            onSubmit: { [weak self] password, saveInKeychain in
                guard let self else { return }
                if saveInKeychain {
                    do {
                        try credentialSource.vault.savePassword(password, hostId: host.id)
                        credentialSource.clearEphemeralPassword(forHostId: host.id)
                        self.onHostPasswordSavedChanged?(host.id, true)
                    } catch {
                        credentialSource.cacheEphemeralPassword(password, forHostId: host.id)
                    }
                } else {
                    credentialSource.cacheEphemeralPassword(password, forHostId: host.id)
                }
                self.dismissModalSheet()
                self.showAndConnect()
            },
            onCancel: { [weak self] in
                self?.dismissModalSheet()
                self?.model.reportError("Password authentication canceled.")
            }
        )
        let hosting = NSHostingController(rootView: sheetView)
        let sheetWin = NSWindow(contentViewController: hosting)
        sheetWin.styleMask = [.titled]
        modalSheetWindow = sheetWin
        parentWindow.beginSheet(sheetWin)
    }

    private func dismissModalSheet() {
        if let sheet = modalSheetWindow, let parent = window {
            parent.endSheet(sheet)
        }
        modalSheetWindow = nil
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
