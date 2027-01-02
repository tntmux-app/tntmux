import Foundation
import TntmuxFFI
import TntmuxModel

/// Connection lifecycle state for one standalone macOS terminal window.
public enum WindowConnectionState: Sendable, Equatable {
    case disconnected
    case connecting
    case live
    case trustRequired(TrustPromptPresentation)
    case passwordRequired(SavedHost)
    case error(String)
    case closed(String)
}

/// Callback delegate notified when a [`SessionWindowModel`] updates layout, pane snapshots,
/// live OSC 52 clipboard requests, or connection status.
@MainActor
public protocol SessionWindowModelDelegate: AnyObject {
    func sessionWindowModelDidUpdateState(_ model: SessionWindowModel)
    func sessionWindowModel(
        _ model: SessionWindowModel,
        didReceivePaneSnapshot snapshot: VtRenderSnapshot,
        forPane paneId: UInt64
    )
    func sessionWindowModel(
        _ model: SessionWindowModel,
        didRequestClipboardWrite text: String,
        fromPane paneId: UInt64
    )
    func sessionWindowModel(_ model: SessionWindowModel, didRingBellInPane paneId: UInt64)
    func sessionWindowModelDidRequestRenameWindow(_ model: SessionWindowModel)
    func sessionWindowModelDidRequestNewWindow(_ model: SessionWindowModel)
}

public extension SessionWindowModelDelegate {
    func sessionWindowModelDidRequestRenameWindow(_ model: SessionWindowModel) {}
    func sessionWindowModelDidRequestNewWindow(_ model: SessionWindowModel) {}
}

/// Per-window session controller owning one `SessionHandle` desktop VT lease.
///
/// Marshals all blocking Rust FFI operations onto background tasks, gates every async reply and
/// listener callback by lease generation/identity so stale leases never clobber active state, and
/// never invokes `TntmuxCore` or `SessionHandle` from inside `VtEventListener` callbacks.
@MainActor
public final class SessionWindowModel {
    public let host: SavedHost
    public let sessionId: String
    public let sessionName: String
    public let windowId: UInt64
    public let expectedIdentity: SessionIdentity?

    public weak var delegate: SessionWindowModelDelegate?

    public private(set) var connectionState: WindowConnectionState = .disconnected
    public private(set) var windowLayout: VtWindowLayout?
    public private(set) var focusedPaneId: UInt64?
    public private(set) var lastFocusedPaneId: UInt64?
    public private(set) var pausedPaneIds: Set<UInt64> = []
    public private(set) var paneSnapshots: [UInt64: VtRenderSnapshot] = [:]
    public private(set) var scrollbackOffsetRows: Int = 0
    public private(set) var holdsWindowSize: Bool = false
    public private(set) var isOutputPausedForOcclusion: Bool = false
    public private(set) var windowTitle: String
    public private(set) var sessionIdentity: SessionIdentity?

    public var prefixTable = TmuxPrefixTable()

    private let coreService: DesktopCoreService
    private var sessionHandle: SessionHandle?
    private var listenerBridge: VtListenerBridge?
    private var leaseGeneration: UInt64 = 0
    private var connectTask: Task<Void, Never>?
    private var resyncInFlight: Bool = false
    private var resyncPending: Bool = false
    private enum DesiredWindowSizeOp {
        case resize(grid: WindowGrid, acquire: Bool)
        case release
    }

    private var pendingResizeTask: Task<Void, Never>?
    private var resizeGeneration: UInt64 = 0
    private var windowSizeRpcInFlight: Bool = false
    private var desiredWindowSizeOp: DesiredWindowSizeOp?
    private var dividerResizeInFlight: Bool = false
    private var pendingDividerMove: (dividerId: UInt32, cells: Int32)?
    private var outputVisibilityInFlight: Bool = false
    private var desiredOutputPaused: Bool?

    public init(
        coreService: DesktopCoreService,
        host: SavedHost,
        sessionId: String,
        sessionName: String,
        windowId: UInt64,
        windowName: String,
        expectedIdentity: SessionIdentity? = nil
    ) {
        self.coreService = coreService
        self.host = host
        self.sessionId = sessionId
        self.sessionName = sessionName
        self.windowId = windowId
        self.expectedIdentity = expectedIdentity
        self.sessionIdentity = expectedIdentity
        self.windowTitle = windowName.isEmpty ? sessionName : windowName
    }

    public var hasPausedPanes: Bool {
        !pausedPaneIds.isEmpty
    }

    public var activePaneLayout: VtPaneLayout? {
        guard let layout = windowLayout else { return nil }
        if let focusedPaneId, let match = layout.panes.first(where: { $0.id == focusedPaneId }) {
            return match
        }
        return layout.panes.first(where: \.visible)
    }

    public var activePaneSnapshot: VtRenderSnapshot? {
        guard let paneId = focusedPaneId ?? activePaneLayout?.id else { return nil }
        return paneSnapshots[paneId]
    }

    /// Connects this window's desktop VT lease, selects its tmux window, enables tmux flow control,
    /// and pulls initial pane snapshots.
    public func connect(initialGrid: WindowGrid? = nil) {
        connectTask?.cancel()
        detachCurrentHandle()

        leaseGeneration &+= 1
        let activeGeneration = leaseGeneration

        connectionState = .connecting
        delegate?.sessionWindowModelDidUpdateState(self)

        let core = coreService.core
        let hostConfig = host.toCoreHostConfig()
        let socketName = host.socketName
        let sessionTarget = sessionId
        let expected = sessionIdentity ?? expectedIdentity
        let targetWindowId = windowId

        let bridge = VtListenerBridge(owner: self, generation: activeGeneration)
        self.listenerBridge = bridge

        connectTask = Task { [weak self] in
            let outcome: Result<(SessionHandle, VtSessionLayout), TntmuxError> =
                await Task.detached(priority: .userInitiated) {
                    var openedHandle: SessionHandle?
                    do {
                        let handle = try core.openVtSession(
                            host: hostConfig,
                            session: sessionTarget,
                            socketName: socketName,
                            expected: expected,
                            listener: bridge
                        )
                        openedHandle = handle
                        handle.setVtAppearance(
                            fgRgb: TerminalPalette.defaultForegroundRGB,
                            bgRgb: TerminalPalette.defaultBackgroundRGB,
                            palette: TerminalPalette.ansi16,
                            boldHighbright: TerminalPalette.boldHighbright
                        )
                        _ = try? handle.enableFlowControl(pauseAfterSecs: 2)
                        let layout = try handle.setVtOutputWindow(window: targetWindowId)
                        return .success((handle, layout))
                    } catch let error as TntmuxError {
                        openedHandle?.detach()
                        return .failure(error)
                    } catch {
                        openedHandle?.detach()
                        return .failure(.Internal(retry: .transient))
                    }
                }.value

            guard let self, !Task.isCancelled, self.leaseGeneration == activeGeneration else {
                if case .success(let (handle, _)) = outcome {
                    Task.detached { handle.detach() }
                }
                return
            }

            switch outcome {
            case .success(let (handle, sessionLayout)):
                self.sessionHandle = handle
                self.connectionState = .live
                self.installSessionLayout(sessionLayout, forceFullSnapshots: true)
                if let initialGrid {
                    self.requestWindowSize(initialGrid, acquire: true, debounced: false)
                }
                self.delegate?.sessionWindowModelDidUpdateState(self)
            case .failure(let error):
                // Invalidate this generation so the detached handle's onClosed(.detached) never
                // overwrites the trust/error state below.
                self.leaseGeneration &+= 1
                self.listenerBridge = nil
                if let prompt = TrustPromptPresentation.from(error: error) {
                    self.connectionState = .trustRequired(prompt)
                } else if case .Auth = error, self.host.authFlavor == .password {
                    self.connectionState = .passwordRequired(self.host)
                } else {
                    self.connectionState = .error(HostBrowserService.describe(error))
                }
                self.delegate?.sessionWindowModelDidUpdateState(self)
            }
        }
    }

    /// Reports a trust-pinning failure cleanly instead of looping connect retries.
    public func reportError(_ message: String) {
        connectionState = .error(message)
        delegate?.sessionWindowModelDidUpdateState(self)
    }

    /// Cleanly detaches this window's lease and cancels pending background work.
    public func disconnect() {
        connectTask?.cancel()
        connectTask = nil
        cancelPendingWindowResize()
        detachCurrentHandle()
        connectionState = .disconnected
        delegate?.sessionWindowModelDidUpdateState(self)
    }

    /// Focuses `paneId` locally inside this window without altering remote tmux state.
    public func focusPane(_ paneId: UInt64) {
        guard paneId != focusedPaneId else { return }
        if let previous = focusedPaneId {
            lastFocusedPaneId = previous
        }
        focusedPaneId = paneId
        scrollbackOffsetRows = 0
        delegate?.sessionWindowModelDidUpdateState(self)
    }

    /// Focuses the next visible pane in layout order (`Ctrl+B o`).
    public func focusNextPane() {
        guard let visible = windowLayout?.panes.filter(\.visible), visible.count > 1 else {
            return
        }
        guard let current = focusedPaneId,
            let idx = visible.firstIndex(where: { $0.id == current })
        else {
            if let first = visible.first?.id { focusPane(first) }
            return
        }
        let next = visible[(idx + 1) % visible.count].id
        focusPane(next)
    }

    /// Focuses the previously focused visible pane (`Ctrl+B ;`).
    public func focusLastPane() {
        guard let last = lastFocusedPaneId,
            let visible = windowLayout?.panes.filter(\.visible),
            visible.contains(where: { $0.id == last })
        else { return }
        focusPane(last)
    }

    /// Focuses the nearest pane in `direction` (`Ctrl+B Arrow`).
    public func focusPane(in direction: PaneDirection) {
        guard let layout = windowLayout, let current = focusedPaneId else { return }
        if let target = PaneLayoutGeometry.neighborPane(
            from: current,
            direction: direction,
            in: layout
        ) {
            focusPane(target)
        }
    }

    /// Adjusts local primary-screen scrollback view offset (`0` = live bottom).
    public func adjustScrollback(deltaRows: Int) {
        guard let snap = activePaneSnapshot, !snap.altScreen else {
            if scrollbackOffsetRows != 0 {
                scrollbackOffsetRows = 0
                delegate?.sessionWindowModelDidUpdateState(self)
            }
            return
        }
        let maxOffset = Int(snap.scrollbackLen)
        let next = max(0, min(maxOffset, scrollbackOffsetRows + deltaRows))
        if next != scrollbackOffsetRows {
            scrollbackOffsetRows = next
            delegate?.sessionWindowModelDidUpdateState(self)
        }
    }

    /// Resets scrollback offset back to live bottom when typing.
    public func jumpToLiveBottom() {
        if scrollbackOffsetRows != 0 {
            scrollbackOffsetRows = 0
            delegate?.sessionWindowModelDidUpdateState(self)
        }
    }

    /// Cancels any pending debounced resize timer (for example, when a window yields sizing).
    public func cancelPendingWindowResize() {
        resizeGeneration &+= 1
        pendingResizeTask?.cancel()
        pendingResizeTask = nil
    }

    /// Schedules a debounced (250 ms) or immediate `size_window` request.
    ///
    /// Skips redundant remote resizes when this lease already owns the window, no resize, resync,
    /// or occlusion resume is in flight, and tmux's live window grid already matches `grid`.
    public func requestWindowSize(
        _ grid: WindowGrid,
        acquire: Bool,
        debounced: Bool = true
    ) {
        guard grid.columns >= 2, grid.rows >= 2, let handle = sessionHandle else { return }
        if holdsWindowSize,
            pendingResizeTask == nil,
            !windowSizeRpcInFlight,
            desiredWindowSizeOp == nil,
            !resyncInFlight,
            !resyncPending,
            !isOutputPausedForOcclusion,
            !outputVisibilityInFlight,
            let layout = windowLayout,
            layout.width == grid.columns,
            layout.height == grid.rows
        {
            return
        }
        cancelPendingWindowResize()
        if !debounced {
            enqueueWindowSizeOp(.resize(grid: grid, acquire: acquire), for: handle)
            return
        }
        let activeResizeGen = resizeGeneration
        pendingResizeTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard let self, !Task.isCancelled, self.resizeGeneration == activeResizeGen,
                let currentHandle = self.sessionHandle, currentHandle === handle
            else { return }
            self.pendingResizeTask = nil
            self.enqueueWindowSizeOp(.resize(grid: grid, acquire: acquire), for: currentHandle)
        }
    }

    /// Releases this window's tmux size pin (`window-size latest`), serialized behind any
    /// in-flight `size_window` RPC so tmux never rejects the release with `Busy(Sizing)`.
    public func releaseWindowSize() {
        cancelPendingWindowResize()
        guard let handle = sessionHandle, holdsWindowSize || windowSizeRpcInFlight else { return }
        enqueueWindowSizeOp(.release, for: handle)
    }

    private func enqueueWindowSizeOp(_ op: DesiredWindowSizeOp, for handle: SessionHandle) {
        guard sessionHandle === handle else { return }
        desiredWindowSizeOp = op
        if windowSizeRpcInFlight {
            return
        }
        drainNextWindowSizeOp(for: handle)
    }

    private func drainNextWindowSizeOp(for handle: SessionHandle) {
        guard sessionHandle === handle, let op = desiredWindowSizeOp else { return }
        desiredWindowSizeOp = nil
        switch op {
        case .resize(let grid, let acquire):
            let targetWindow = windowId
            let shouldAcquire = acquire || !holdsWindowSize
            windowSizeRpcInFlight = true
            Task { [weak self] in
                let result: Result<WindowGrid, TntmuxError> = await Task.detached(
                    priority: .userInitiated
                ) {
                    do {
                        return .success(
                            try handle.sizeWindow(
                                windowId: targetWindow,
                                grid: grid,
                                acquire: shouldAcquire
                            )
                        )
                    } catch let error as TntmuxError {
                        return .failure(error)
                    } catch {
                        return .failure(.Internal(retry: .transient))
                    }
                }.value
                guard let self, self.sessionHandle === handle else { return }
                self.windowSizeRpcInFlight = false
                if case .success = result {
                    self.holdsWindowSize = true
                }
                if self.desiredWindowSizeOp != nil {
                    self.drainNextWindowSizeOp(for: handle)
                }
            }

        case .release:
            guard holdsWindowSize else { return }
            holdsWindowSize = false
            let targetWindow = windowId
            windowSizeRpcInFlight = true
            Task { [weak self] in
                _ = await Task.detached(priority: .userInitiated) {
                    try? handle.sizeWindow(windowId: targetWindow, grid: nil, acquire: false)
                }.value
                guard let self, self.sessionHandle === handle else { return }
                self.windowSizeRpcInFlight = false
                if self.desiredWindowSizeOp != nil {
                    self.drainNextWindowSizeOp(for: handle)
                }
            }
        }
    }

    /// Pauses remote tmux pane output after the window has remained occluded past grace.
    ///
    /// Serialized with [`resumeOutputAfterOcclusion`] so rapid hide/show transitions always settle
    /// on the latest desired visibility without out-of-order RPCs.
    public func pauseOutputForOcclusion() {
        setDesiredOutputPaused(true)
    }

    /// Resumes remote tmux pane output once an occluded window becomes visible again.
    public func resumeOutputAfterOcclusion() {
        setDesiredOutputPaused(false)
    }

    private func setDesiredOutputPaused(_ paused: Bool) {
        guard let handle = sessionHandle else { return }
        if !outputVisibilityInFlight && isOutputPausedForOcclusion == paused {
            return
        }
        desiredOutputPaused = paused
        if outputVisibilityInFlight {
            return
        }
        drainNextOutputVisibility(for: handle)
    }

    private func drainNextOutputVisibility(for handle: SessionHandle) {
        guard sessionHandle === handle, let targetPaused = desiredOutputPaused else { return }
        desiredOutputPaused = nil
        if isOutputPausedForOcclusion == targetPaused {
            return
        }
        outputVisibilityInFlight = true
        let targetWindow: UInt64? = targetPaused ? nil : windowId
        Task { [weak self] in
            let layout: VtSessionLayout? = await Task.detached(
                priority: targetPaused ? .utility : .userInitiated
            ) {
                try? handle.setVtOutputWindow(window: targetWindow)
            }.value
            guard let self, self.sessionHandle === handle else { return }
            self.outputVisibilityInFlight = false
            if let layout {
                self.isOutputPausedForOcclusion = targetPaused
                if !targetPaused {
                    self.installSessionLayout(layout, forceFullSnapshots: true)
                }
            }
            if self.desiredOutputPaused != nil {
                self.drainNextOutputVisibility(for: handle)
            }
        }
    }

    /// Sends raw bytes to `paneId` (defaulting to the currently focused pane) off the UI thread.
    public func sendBytes(_ data: Data, toPane paneId: UInt64? = nil) {
        guard !data.isEmpty, let handle = sessionHandle, let targetPane = paneId ?? focusedPaneId
        else { return }
        if targetPane == focusedPaneId {
            jumpToLiveBottom()
        }
        Task.detached(priority: .userInitiated) {
            _ = try? handle.sendBytes(paneId: targetPane, bytes: data, enterGapMillis: 0)
        }
    }

    /// Encodes a `VTermKeyCode` with the focused pane's live terminal modes and sends it.
    public func sendEncodedKey(key: UInt32, modifiers: UInt32) {
        guard let handle = sessionHandle, let paneId = focusedPaneId else { return }
        let encoded = handle.paneEncodeKey(paneId: paneId, key: key, modifiers: modifiers)
        guard !encoded.isEmpty else { return }
        dispatchThroughPrefixTable(bytes: encoded, specialKey: key)
    }

    /// Encodes a Unicode scalar with the focused pane's live terminal modes and sends it.
    public func sendEncodedUnichar(codepoint: UInt32, modifiers: UInt32) {
        guard let handle = sessionHandle, let paneId = focusedPaneId else { return }
        let encoded = handle.paneEncodeUnichar(
            paneId: paneId,
            codepoint: codepoint,
            modifiers: modifiers
        )
        guard !encoded.isEmpty else { return }
        dispatchThroughPrefixTable(bytes: encoded, specialKey: nil)
    }

    /// Dispatches raw bytes (from text input or Ctrl/Meta keys) through [`TmuxPrefixTable`].
    public func dispatchThroughPrefixTable(bytes: Data, specialKey: UInt32?) {
        switch prefixTable.handleInput(bytes: bytes, specialKey: specialKey) {
        case .armed, .canceled:
            return
        case .sendBytes(let out):
            sendBytes(out)
        case .command(let cmd):
            executePrefixCommand(cmd)
        }
    }

    /// Pastes UTF-8 text into the focused pane using chunked bracketed paste when active.
    public func sendPaste(_ text: String) {
        guard !text.isEmpty, let handle = sessionHandle, let paneId = focusedPaneId else { return }
        jumpToLiveBottom()
        let bytes = Data(text.utf8)
        let bracketed: Bool
        if paneSnapshots[paneId] != nil {
            bracketed = !handle.panePasteBoundary(paneId: paneId, isStart: true).isEmpty
        } else {
            bracketed = activePaneLayout?.bracketedPaste ?? false
        }
        Task.detached(priority: .userInitiated) {
            _ = try? handle.sendPaste(paneId: paneId, bytes: bytes, bracketed: bracketed)
        }
    }

    /// Extracts selected text from `paneId` using visible-screen coordinates, accounting for any
    /// active local scrollback offset.
    public func extractVisibleSelection(
        paneId: UInt64,
        startRow: Int,
        startCol: Int,
        endRow: Int,
        endCol: Int
    ) -> String {
        guard let handle = sessionHandle else { return "" }
        let scrollLen = Int(paneSnapshots[paneId]?.scrollbackLen ?? 0)
        let activeOffset = (paneId == focusedPaneId) ? scrollbackOffsetRows : 0
        let baseLine = max(0, scrollLen - activeOffset)
        let sLine = UInt32(max(0, baseLine + startRow))
        let eLine = UInt32(max(0, baseLine + endRow))
        return handle.paneExtractText(
            paneId: paneId,
            startLine: sLine,
            startCol: UInt16(max(0, startCol)),
            endLine: eLine,
            endCol: UInt16(max(0, endCol))
        )
    }

    /// Resumes every flow-control-paused pane (`continue_pane`).
    public func resumePausedPanes() {
        guard let handle = sessionHandle else { return }
        let panes = Array(pausedPaneIds)
        Task.detached(priority: .userInitiated) {
            for paneId in panes {
                _ = try? handle.continuePane(paneId: paneId)
            }
        }
    }

    /// Refreshes every paused pane's snapshot without resuming live output.
    public func refreshPausedPanes() {
        guard let handle = sessionHandle else { return }
        let panes = Array(pausedPaneIds)
        guard !panes.isEmpty else { return }
        Task { [weak self] in
            let latestLayout: VtSessionLayout? = await Task.detached(priority: .userInitiated) {
                var last: VtSessionLayout?
                for paneId in panes {
                    if let layout = try? handle.refreshVtPausedPane(paneId: paneId) {
                        last = layout
                    }
                }
                return last
            }.value
            if let self, self.sessionHandle === handle, let latestLayout {
                self.installSessionLayout(latestLayout, forceFullSnapshots: true)
            }
        }
    }

    /// Splits the focused pane (`beside == true` side-by-side, `false` stacked).
    public func splitFocusedPane(beside: Bool) {
        guard let handle = sessionHandle,
            let layout = windowLayout,
            let paneId = focusedPaneId
        else { return }
        let winId = windowId
        let token = layout.layoutToken
        let needClaim = !holdsWindowSize
        Task.detached(priority: .userInitiated) {
            if needClaim { _ = try? handle.claimWindow(windowId: winId) }
            _ = try? handle.splitPane(
                windowId: winId,
                layoutToken: token,
                paneId: paneId,
                beside: beside
            )
        }
    }

    /// Toggles zoom on the focused pane.
    public func toggleZoomFocusedPane() {
        guard let handle = sessionHandle,
            let layout = windowLayout,
            let paneId = focusedPaneId
        else { return }
        let winId = windowId
        let token = layout.layoutToken
        let needClaim = !holdsWindowSize
        Task.detached(priority: .userInitiated) {
            if needClaim { _ = try? handle.claimWindow(windowId: winId) }
            _ = try? handle.zoomPane(windowId: winId, layoutToken: token, paneId: paneId)
        }
    }

    /// Swaps the focused pane with the previous or next visible pane in layout order.
    public func swapFocusedPane(previous: Bool) {
        guard let handle = sessionHandle,
            let layout = windowLayout,
            let current = focusedPaneId
        else { return }
        let visible = layout.panes.filter(\.visible)
        guard visible.count > 1, let idx = visible.firstIndex(where: { $0.id == current }) else {
            return
        }
        let targetIdx =
            previous
            ? (idx - 1 + visible.count) % visible.count
            : (idx + 1) % visible.count
        let dest = visible[targetIdx].id
        let winId = windowId
        let token = layout.layoutToken
        let needClaim = !holdsWindowSize
        Task.detached(priority: .userInitiated) {
            if needClaim { _ = try? handle.claimWindow(windowId: winId) }
            _ = try? handle.swapPanes(
                windowId: winId,
                layoutToken: token,
                sourcePaneId: current,
                destinationPaneId: dest
            )
        }
    }

    /// Kills the focused pane.
    public func killFocusedPane() {
        guard let handle = sessionHandle, let paneId = focusedPaneId else { return }
        let winId = windowId
        let needClaim = !holdsWindowSize
        Task.detached(priority: .userInitiated) {
            if needClaim { _ = try? handle.claimWindow(windowId: winId) }
            _ = try? handle.killPane(paneId: paneId)
        }
    }

    /// Renames this tmux window literally.
    public func renameWindow(to newName: String) {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let handle = sessionHandle else { return }
        let winId = windowId
        let needClaim = !holdsWindowSize
        Task.detached(priority: .userInitiated) {
            if needClaim { _ = try? handle.claimWindow(windowId: winId) }
            _ = try? handle.renameWindow(windowId: winId, name: trimmed)
        }
    }

    /// Moves `divider` by `cells` (positive right/down, negative left/up), serializing in-flight
    /// divider RPCs and coalescing drag deltas so each step uses the latest `layoutToken`.
    public func resizeDivider(_ divider: PaneDivider, byCells cells: Int32) {
        guard cells != 0 else { return }
        if dividerResizeInFlight {
            if let existing = pendingDividerMove, existing.dividerId == divider.id {
                let sum = Int64(existing.cells) + Int64(cells)
                let clamped = Int32(max(-65_535, min(65_535, sum)))
                pendingDividerMove = clamped == 0 ? nil : (divider.id, clamped)
            } else {
                pendingDividerMove = (divider.id, cells)
            }
            return
        }
        sendNextDividerMove(dividerId: divider.id, cells: cells)
    }

    /// Fetches the visible plain-text lines of the focused pane (for VoiceOver / tests).
    public func focusedPaneVisibleLines() -> [String] {
        guard let handle = sessionHandle, let paneId = focusedPaneId else { return [] }
        return handle.paneVisibleLines(paneId: paneId)
    }

    /// Returns scrollback lines above the visible screen for `paneId`.
    public func scrollbackSlice(paneId: UInt64, fromBottom: UInt32, count: UInt32)
        -> [VtScrollbackRow]
    {
        guard let handle = sessionHandle else { return [] }
        return handle.paneScrollbackSlice(paneId: paneId, fromBottom: fromBottom, count: count)
    }

    // MARK: - Internal event callbacks from VtListenerBridge

    fileprivate func handlePaneDirty(paneId: UInt64, generation: UInt64) {
        guard generation == leaseGeneration, let handle = sessionHandle else { return }
        guard let snapshot = handle.takePaneSnapshot(paneId: paneId, forceFull: false) else {
            return
        }
        paneSnapshots[paneId] = snapshot
        if paneId == focusedPaneId {
            let clamped = snapshot.altScreen ? 0 : min(scrollbackOffsetRows, Int(snapshot.scrollbackLen))
            if clamped != scrollbackOffsetRows {
                scrollbackOffsetRows = clamped
                delegate?.sessionWindowModelDidUpdateState(self)
            }
        }
        delegate?.sessionWindowModel(self, didReceivePaneSnapshot: snapshot, forPane: paneId)
    }

    fileprivate func handleClipboardWrite(paneId: UInt64, text: String, generation: UInt64) {
        guard generation == leaseGeneration else { return }
        delegate?.sessionWindowModel(self, didRequestClipboardWrite: text, fromPane: paneId)
    }

    fileprivate func handleBell(paneId: UInt64, generation: UInt64) {
        guard generation == leaseGeneration else { return }
        delegate?.sessionWindowModel(self, didRingBellInPane: paneId)
    }

    fileprivate func handleStructureEvent(_ event: StructureEvent, generation: UInt64) {
        guard generation == leaseGeneration else { return }
        switch event.kind {
        case .layoutChange:
            if event.windowId == windowId {
                requestResync()
            }
        case .windowClose:
            if event.windowId == windowId {
                connectionState = .closed("The tmux window closed.")
                delegate?.sessionWindowModelDidUpdateState(self)
            }
        case .windowRenamed:
            if event.windowId == windowId, let name = event.name, !name.isEmpty {
                windowTitle = name
                delegate?.sessionWindowModelDidUpdateState(self)
            }
        case .panePaused:
            if let paneId = event.paneId,
                windowLayout?.panes.contains(where: { $0.id == paneId }) == true
            {
                pausedPaneIds.insert(paneId)
                delegate?.sessionWindowModelDidUpdateState(self)
            }
        case .paneContinued:
            if let paneId = event.paneId,
                windowLayout?.panes.contains(where: { $0.id == paneId }) == true
            {
                pausedPaneIds.remove(paneId)
                delegate?.sessionWindowModelDidUpdateState(self)
            }
        default:
            break
        }
    }

    fileprivate func handleResyncRequired(generation: UInt64) {
        guard generation == leaseGeneration else { return }
        requestResync()
    }

    fileprivate func handleClosed(reason: CloseReason, generation: UInt64) {
        guard generation == leaseGeneration else { return }
        // Clear the dead handle and per-lease flags so subsequent sizing/visibility hooks cannot
        // target a closed session lease.
        sessionHandle = nil
        holdsWindowSize = false
        isOutputPausedForOcclusion = false
        outputVisibilityInFlight = false
        desiredOutputPaused = nil
        resyncInFlight = false
        resyncPending = false
        dividerResizeInFlight = false
        pendingDividerMove = nil
        cancelPendingWindowResize()
        windowSizeRpcInFlight = false
        desiredWindowSizeOp = nil
        switch reason {
        case .detached:
            connectionState = .disconnected
        case .remoteExit:
            connectionState = .closed("The remote tmux session ended.")
        case .transportLost:
            connectionState = .error("The SSH connection dropped.")
        }
        delegate?.sessionWindowModelDidUpdateState(self)
    }

    private func sendNextDividerMove(dividerId: UInt32, cells: Int32) {
        guard cells != 0,
            let handle = sessionHandle,
            let layout = windowLayout
        else { return }
        dividerResizeInFlight = true
        let winId = windowId
        let token = layout.layoutToken
        let needClaim = !holdsWindowSize
        Task { [weak self] in
            let updatedLayout: VtSessionLayout? = await Task.detached(priority: .userInitiated) {
                if needClaim { _ = try? handle.claimWindow(windowId: winId) }
                _ = try? handle.resizeDivider(
                    windowId: winId,
                    layoutToken: token,
                    dividerId: dividerId,
                    cells: cells
                )
                return try? handle.vtSnapshot()
            }.value
            guard let self, self.sessionHandle === handle else { return }
            self.dividerResizeInFlight = false
            if let updatedLayout {
                self.installSessionLayout(updatedLayout, forceFullSnapshots: false)
            }
            if let next = self.pendingDividerMove {
                self.pendingDividerMove = nil
                self.sendNextDividerMove(dividerId: next.dividerId, cells: next.cells)
            }
        }
    }

    private func requestResync() {
        guard let handle = sessionHandle else { return }
        if resyncInFlight {
            resyncPending = true
            return
        }
        resyncInFlight = true
        Task { [weak self] in
            let layout: VtSessionLayout? = await Task.detached(priority: .userInitiated) {
                try? handle.vtSnapshot()
            }.value
            guard let self, self.sessionHandle === handle else { return }
            self.resyncInFlight = false
            if let layout {
                self.installSessionLayout(layout, forceFullSnapshots: true)
            }
            if self.resyncPending {
                self.resyncPending = false
                self.requestResync()
            }
        }
    }

    private func installSessionLayout(
        _ sessionLayout: VtSessionLayout,
        forceFullSnapshots: Bool
    ) {
        guard let window = sessionLayout.windows.first(where: { $0.id == windowId }) else {
            connectionState = .closed("Window @\(windowId) no longer exists.")
            delegate?.sessionWindowModelDidUpdateState(self)
            return
        }
        if let identity = sessionLayout.identity {
            sessionIdentity = identity
        }
        windowLayout = window
        if !window.name.isEmpty {
            windowTitle = window.name
        }

        let visibleIds = window.panes.filter(\.visible).map(\.id)
        if let focused = focusedPaneId, visibleIds.contains(focused) {
            // Keep existing focused pane.
        } else {
            focusedPaneId = visibleIds.first
            scrollbackOffsetRows = 0
        }

        pausedPaneIds = Set(window.panes.filter(\.paused).map(\.id))
        paneSnapshots = paneSnapshots.filter { id, _ in visibleIds.contains(id) }

        if let handle = sessionHandle {
            for pane in window.panes where pane.visible {
                if let snap = handle.takePaneSnapshot(
                    paneId: pane.id,
                    forceFull: forceFullSnapshots
                ) {
                    paneSnapshots[pane.id] = snap
                    if pane.id == focusedPaneId {
                        scrollbackOffsetRows =
                            snap.altScreen ? 0 : min(scrollbackOffsetRows, Int(snap.scrollbackLen))
                    }
                    delegate?.sessionWindowModel(self, didReceivePaneSnapshot: snap, forPane: pane.id)
                }
            }
        }
        delegate?.sessionWindowModelDidUpdateState(self)
    }

    private func executePrefixCommand(_ command: TmuxPrefixCommand) {
        switch command {
        case .splitBeside: splitFocusedPane(beside: true)
        case .splitBelow: splitFocusedPane(beside: false)
        case .zoomActivePane: toggleZoomFocusedPane()
        case .killActivePane: killFocusedPane()
        case .nextPane: focusNextPane()
        case .lastPane: focusLastPane()
        case .focusDirection(let dir): focusPane(in: dir)
        case .swapPrevious: swapFocusedPane(previous: true)
        case .swapNext: swapFocusedPane(previous: false)
        case .enterScrollback: adjustScrollback(deltaRows: 1)
        case .promptRenameWindow:
            delegate?.sessionWindowModelDidRequestRenameWindow(self)
        case .newWindow:
            delegate?.sessionWindowModelDidRequestNewWindow(self)
        }
    }

    private func detachCurrentHandle() {
        leaseGeneration &+= 1
        listenerBridge = nil
        resyncInFlight = false
        resyncPending = false
        dividerResizeInFlight = false
        pendingDividerMove = nil
        cancelPendingWindowResize()
        windowSizeRpcInFlight = false
        desiredWindowSizeOp = nil
        outputVisibilityInFlight = false
        desiredOutputPaused = nil
        isOutputPausedForOcclusion = false
        if let handle = sessionHandle {
            sessionHandle = nil
            holdsWindowSize = false
            Task.detached(priority: .utility) {
                handle.detach()
            }
        }
    }
}

/// Non-blocking UniFFI `VtEventListener` bridge forwarding events asynchronously onto `@MainActor`.
private final class VtListenerBridge: VtEventListener, @unchecked Sendable {
    private weak var owner: SessionWindowModel?
    private let generation: UInt64

    init(owner: SessionWindowModel, generation: UInt64) {
        self.owner = owner
        self.generation = generation
    }

    func onPaneDirty(paneId: UInt64, generation _: UInt64) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handlePaneDirty(paneId: paneId, generation: leaseGen)
        }
    }

    func onClipboardWrite(paneId: UInt64, text: String) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handleClipboardWrite(paneId: paneId, text: text, generation: leaseGen)
        }
    }

    func onBell(paneId: UInt64) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handleBell(paneId: paneId, generation: leaseGen)
        }
    }

    func onStructure(sequence: UInt64, event: StructureEvent, previousSequence: UInt64) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handleStructureEvent(event, generation: leaseGen)
        }
    }

    func onPaneMetadata(sequence: UInt64, metadata: PaneMetadata, previousSequence: UInt64) {
        // Metadata updates (shell title / command) are read alongside snapshots or future HUDs.
    }

    func onResyncRequired(latestSequence: UInt64) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handleResyncRequired(generation: leaseGen)
        }
    }

    func onClosed(reason: CloseReason) {
        let leaseGen = generation
        Task { @MainActor [weak owner] in
            owner?.handleClosed(reason: reason, generation: leaseGen)
        }
    }
}
