import AppKit
import QuartzCore
import TntmuxFFI
import TntmuxModel
import TntmuxRenderer
import TntmuxWorkspace

/// Standalone AppKit terminal surface hosting one demand-driven [`MetalTerminalLayerHost`] and
/// implementing `NSTextInputClient` for native macOS keyboard, Option-as-Meta, IME, mouse,
/// trackpad scrollback, divider dragging, selection, and ADR 0008 OSC 52 clipboard handling.
@MainActor
public final class TntmuxTerminalView: NSView, @preconcurrency NSTextInputClient {
    public let model: SessionWindowModel
    public let metalHost: MetalTerminalLayerHost?
    public var preferences: AppPreferences {
        didSet {
            metalHost?.updateWindowState(
                isVisible: isWindowVisible,
                isKey: window?.isKeyWindow ?? false,
                isHovered: isPointerHovered,
                capUnfocusedOutputTo30Fps: preferences.capUnfocusedOutputTo30Fps
            )
        }
    }

    public var onRequestFontMetricsChanged: (() -> Void)?
    public var onPointerHoverEntered: ((_ isTopMost: Bool, _ isSuppressed: Bool) -> Void)?
    public var onPointerHoverExited: (() -> Void)?

    private var markedTextStorage: String = ""
    private var markedSelectedRange: NSRange = NSRange(location: NSNotFound, length: 0)
    private var selectionByPane: [UInt64: TerminalSelectionRange] = [:]
    private var selectingPaneId: UInt64?
    private var selectionAnchor: TerminalCellPoint?

    private var remotePrimaryPressedPaneId: UInt64?
    private var remoteSecondaryPressedPaneByButton: [Int: UInt64] = [:]

    private var draggingDivider: PaneDivider?
    private var dividerDragStartPoint: CGPoint = .zero
    private var dividerSentCells: Int32 = 0

    private var scrollWheelAccumulatorY: CGFloat = 0
    private var hoverTrackingArea: NSTrackingArea?
    private var mouseMoveTrackingArea: NSTrackingArea?
    private var isWindowVisible: Bool = true
    private var isPointerHovered: Bool = false

    public var isDraggingAnyGesture: Bool {
        draggingDivider != nil || selectingPaneId != nil || remotePrimaryPressedPaneId != nil
            || !remoteSecondaryPressedPaneByButton.isEmpty
    }

    public init(
        model: SessionWindowModel,
        preferences: AppPreferences,
        fontSizePoints: CGFloat
    ) {
        self.model = model
        self.preferences = preferences
        let initialScale = NSScreen.main?.backingScaleFactor ?? 2.0
        self.metalHost = try? MetalTerminalLayerHost(
            theme: .default,
            fontSizePoints: fontSizePoints,
            backingScale: initialScale
        )
        super.init(frame: .zero)
        // AppKit layer-hosting views require assigning `layer` before `wantsLayer = true`.
        if let metalLayer = metalHost?.metalLayer {
            layer = metalLayer
        }
        wantsLayer = true
        model.delegate = self
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    public override var isFlipped: Bool {
        true
    }

    public override var acceptsFirstResponder: Bool {
        true
    }

    // MARK: - On-demand VoiceOver Accessibility

    public override func isAccessibilityElement() -> Bool {
        true
    }

    public override func accessibilityRole() -> NSAccessibility.Role? {
        .textArea
    }

    public override func accessibilityRoleDescription() -> String? {
        "terminal"
    }

    public override func accessibilityLabel() -> String? {
        "\(model.host.displayName) — \(model.windowTitle)"
    }

    /// Lazily queries visible terminal text from `tntmux-vt` only when VoiceOver or another
    /// assistive client requests the element value, adding zero overhead during normal rendering.
    public override func accessibilityValue() -> Any? {
        model.focusedPaneVisibleLines().joined(separator: "\n")
    }

    public var cellMetrics: CellMetrics {
        metalHost?.cellMetrics ?? CellMetrics(cellWidth: 8, cellHeight: 16, baselineOffset: 12)
    }

    public var currentGridSize: TerminalGridSize {
        TerminalGridGeometry.gridSize(forContentSize: bounds.size, metrics: cellMetrics)
    }

    public override func layout() {
        super.layout()
        let scale = window?.backingScaleFactor ?? NSScreen.main?.backingScaleFactor ?? 2.0
        metalHost?.updateDrawableSize(bounds.size, backingScale: scale)
        syncLayoutToRenderer()
    }

    public override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        let scale = window?.backingScaleFactor ?? NSScreen.main?.backingScaleFactor ?? 2.0
        metalHost?.updateDrawableSize(bounds.size, backingScale: scale)
        installBackgroundHoverTrackingArea()
        updateWindowPresentationState(
            isVisible: isWindowVisible,
            isKey: window?.isKeyWindow ?? false,
            isHovered: isPointerHovered
        )
    }

    public func updateWindowPresentationState(
        isVisible: Bool,
        isKey: Bool,
        isHovered: Bool
    ) {
        isWindowVisible = isVisible
        isPointerHovered = isHovered
        metalHost?.updateWindowState(
            isVisible: isVisible,
            isKey: isKey,
            isHovered: isHovered,
            capUnfocusedOutputTo30Fps: preferences.capUnfocusedOutputTo30Fps
        )
        refreshMouseMovedTrackingArea()
    }

    /// Evaluates whether the pointer is currently inside this view and this window is top-most
    /// under the pointer with no modal sheet, menu, or active drag suppressing hover claims.
    public func evaluatePointerHoverState() -> (
        pointerInside: Bool, isTopMost: Bool, isSuppressed: Bool
    ) {
        guard let window else { return (false, false, true) }
        let screenPoint = NSEvent.mouseLocation
        let windowPoint = window.convertPoint(fromScreen: screenPoint)
        let localPoint = convert(windowPoint, from: nil)
        let pointerInside = bounds.contains(localPoint)
        let topWindowNumber = NSWindow.windowNumber(at: screenPoint, belowWindowWithWindowNumber: 0)
        let isTopMost = topWindowNumber == window.windowNumber
        let isSuppressed =
            window.attachedSheet != nil || NSApp.modalWindow != nil || isDraggingAnyGesture
            || NSEvent.pressedMouseButtons != 0
            || RunLoop.current.currentMode == .eventTracking
        return (pointerInside, isTopMost, isSuppressed)
    }

    public override func mouseEntered(with event: NSEvent) {
        let status = evaluatePointerHoverState()
        onPointerHoverEntered?(status.isTopMost, status.isSuppressed)
    }

    public override func mouseExited(with event: NSEvent) {
        onPointerHoverExited?()
    }

    public func updateFontSize(_ points: CGFloat) {
        metalHost?.updateFontSize(points)
        syncLayoutToRenderer()
        onRequestFontMetricsChanged?()
    }

    public func teardown() {
        if let hoverArea = hoverTrackingArea {
            removeTrackingArea(hoverArea)
            hoverTrackingArea = nil
        }
        if let area = mouseMoveTrackingArea {
            removeTrackingArea(area)
            mouseMoveTrackingArea = nil
        }
        metalHost?.teardown()
    }

    /// Installs the ADR 0010 background pointer enter/exit tracking area (`.mouseEnteredAndExited`,
    /// `.activeAlways`, `.inVisibleRect` — never `.mouseMoved` in background).
    private func installBackgroundHoverTrackingArea() {
        if let existing = hoverTrackingArea {
            removeTrackingArea(existing)
            hoverTrackingArea = nil
        }
        guard window != nil else { return }
        let area = NSTrackingArea(
            rect: .zero,
            options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        hoverTrackingArea = area
    }

    // MARK: - Keyboard & IME (`NSTextInputClient`)

    public override func keyDown(with event: NSEvent) {
        let mods = extractModifiers(from: event)
        let hwEvent = HardwareKeyEvent(
            keyCode: event.keyCode,
            charactersIgnoringModifiers: event.charactersIgnoringModifiers ?? "",
            characters: event.characters ?? "",
            modifiers: mods
        )
        let action = TerminalInputEncoder.classify(
            hwEvent,
            leftOption: preferences.leftOptionBehavior,
            rightOption: preferences.rightOptionBehavior
        )

        if case .passToAppMenu = action {
            super.keyDown(with: event)
            return
        }

        // During active IME composition, route all non-Command keys (including Ctrl+N/P/J/G and
        // arrows) to the input method so composition navigation never leaks to remote tmux.
        if hasMarkedText() {
            interpretKeyEvents([event])
            return
        }

        switch action {
        case .passToAppMenu:
            super.keyDown(with: event)
        case .vtermKey(let key, let vmods):
            clearSelection()
            model.sendEncodedKey(key: key, modifiers: vmods)
        case .vtermUnichar(let codepoint, let vmods):
            clearSelection()
            model.sendEncodedUnichar(codepoint: codepoint, modifiers: vmods)
        case .rawBytes(let bytes):
            clearSelection()
            model.dispatchThroughPrefixTable(bytes: bytes, specialKey: nil)
        case .passToTextInput:
            interpretKeyEvents([event])
        }
    }

    public override func doCommand(by selector: Selector) {
        // Unhandled AppKit text commands fall through cleanly without beeping when already handled
        // in `keyDown`.
    }

    public func insertText(_ string: Any, replacementRange: NSRange) {
        markedTextStorage = ""
        markedSelectedRange = NSRange(location: NSNotFound, length: 0)
        let text: String
        if let str = string as? String {
            text = str
        } else if let attr = string as? NSAttributedString {
            text = attr.string
        } else {
            return
        }
        guard !text.isEmpty else { return }
        clearSelection()
        model.dispatchThroughPrefixTable(bytes: Data(text.utf8), specialKey: nil)
    }

    public func setMarkedText(
        _ string: Any,
        selectedRange: NSRange,
        replacementRange: NSRange
    ) {
        if let str = string as? String {
            markedTextStorage = str
        } else if let attr = string as? NSAttributedString {
            markedTextStorage = attr.string
        } else {
            markedTextStorage = ""
        }
        markedSelectedRange = selectedRange
    }

    public func unmarkText() {
        markedTextStorage = ""
        markedSelectedRange = NSRange(location: NSNotFound, length: 0)
    }

    public func selectedRange() -> NSRange {
        NSRange(location: 0, length: 0)
    }

    public func markedRange() -> NSRange {
        if markedTextStorage.isEmpty {
            return NSRange(location: NSNotFound, length: 0)
        }
        return NSRange(location: 0, length: (markedTextStorage as NSString).length)
    }

    public func hasMarkedText() -> Bool {
        !markedTextStorage.isEmpty
    }

    public func attributedSubstring(
        forProposedRange range: NSRange,
        actualRange: NSRangePointer?
    ) -> NSAttributedString? {
        nil
    }

    public func validAttributesForMarkedText() -> [NSAttributedString.Key] {
        []
    }

    public func firstRect(
        forCharacterRange range: NSRange,
        actualRange: NSRangePointer?
    ) -> NSRect {
        guard let window else { return .zero }
        let metrics = cellMetrics
        var cursorLocal = CGRect(x: 0, y: 0, width: metrics.cellWidth, height: metrics.cellHeight)
        if let layout = model.windowLayout,
            let paneId = model.focusedPaneId,
            let pane = PaneLayoutGeometry.placedPanes(
                in: layout,
                cellSize: CGSize(width: metrics.cellWidth, height: metrics.cellHeight)
            ).first(where: { $0.paneId == paneId }),
            let snap = model.paneSnapshots[paneId]
        {
            let offset = metalHost?.scrollOffset ?? .zero
            cursorLocal = CGRect(
                x: pane.frame.minX + CGFloat(snap.cursor.col) * metrics.cellWidth - offset.x,
                y: pane.frame.minY + CGFloat(snap.cursor.row) * metrics.cellHeight - offset.y,
                width: metrics.cellWidth,
                height: metrics.cellHeight
            )
        }
        let inWindow = convert(cursorLocal, to: nil)
        return window.convertToScreen(inWindow)
    }

    public func characterIndex(for point: NSPoint) -> Int {
        NSNotFound
    }

    // MARK: - Edit menu actions

    @objc public func copy(_ sender: Any?) {
        guard let paneId = model.focusedPaneId,
            let range = selectionByPane[paneId]
        else { return }
        let text = model.extractVisibleSelection(
            paneId: paneId,
            startRow: range.start.row,
            startCol: range.start.col,
            endRow: range.end.row,
            endCol: range.end.col
        )
        guard !text.isEmpty else { return }
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
    }

    @objc public func paste(_ sender: Any?) {
        guard let text = NSPasteboard.general.string(forType: .string), !text.isEmpty else {
            return
        }
        clearSelection()
        model.sendPaste(text)
    }

    @objc public override func selectAll(_ sender: Any?) {
        guard let paneId = model.focusedPaneId,
            let snap = model.paneSnapshots[paneId],
            snap.rows > 0,
            snap.cols > 0
        else { return }
        selectionByPane[paneId] = TerminalSelectionRange(
            anchor: TerminalCellPoint(row: 0, col: 0),
            focus: TerminalCellPoint(row: Int(snap.rows) - 1, col: Int(snap.cols) - 1)
        )
        syncLayoutToRenderer()
    }

    // MARK: - Mouse, trackpad, divider drag, and selection

    public override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        remotePrimaryPressedPaneId = nil
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero

        if let layout = model.windowLayout,
            let divider = PaneLayoutGeometry.hitTestDivider(
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            )
        {
            draggingDivider = divider
            dividerDragStartPoint = pt
            dividerSentCells = 0
            (divider.vertical ? NSCursor.resizeLeftRight : NSCursor.resizeUpDown).set()
            return
        }

        guard let layout = model.windowLayout,
            let hit = PaneLayoutGeometry.hitTestPane(
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            )
        else {
            clearSelection()
            return
        }

        let wasFocused = model.focusedPaneId == hit.paneId
        if !wasFocused {
            clearSelection()
            model.focusPane(hit.paneId)
            return
        }

        if let mouseBytes = encodeRemoteMouse(
            .press(button: 0),
            paneId: hit.paneId,
            col: hit.col,
            row: hit.row,
            event: event
        ) {
            remotePrimaryPressedPaneId = hit.paneId
            model.sendBytes(mouseBytes, toPane: hit.paneId)
            return
        }

        // Start local drag selection.
        selectingPaneId = hit.paneId
        let anchor = TerminalCellPoint(row: hit.row, col: hit.col)
        selectionAnchor = anchor
        selectionByPane = [hit.paneId: TerminalSelectionRange(anchor: anchor, focus: anchor)]
        syncLayoutToRenderer()
    }

    public override func mouseDragged(with event: NSEvent) {
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero

        if let divider = draggingDivider {
            let delta = CGPoint(x: pt.x - dividerDragStartPoint.x, y: pt.y - dividerDragStartPoint.y)
            let totalCells = PaneLayoutGeometry.dividerDisplacementCells(
                for: divider,
                dragDelta: delta,
                cellSize: cellSize
            )
            let step = totalCells - dividerSentCells
            if step != 0 {
                dividerSentCells = totalCells
                model.resizeDivider(divider, byCells: step)
            }
            return
        }

        guard let layout = model.windowLayout else { return }

        // Forward drag only if this press initiated a remote mouse press on that pane.
        if let pressedPane = remotePrimaryPressedPaneId,
            let cell = clampedCell(
                for: pressedPane,
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            ),
            let mouseBytes = encodeRemoteMouse(
                .drag(button: 0),
                paneId: pressedPane,
                col: cell.col,
                row: cell.row,
                event: event,
                allowOptionBypass: false
            )
        {
            model.sendBytes(mouseBytes, toPane: pressedPane)
            return
        }

        if let paneId = selectingPaneId,
            let anchor = selectionAnchor,
            let cell = clampedCell(
                for: paneId,
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            )
        {
            let focus = TerminalCellPoint(row: cell.row, col: cell.col)
            selectionByPane[paneId] = TerminalSelectionRange(anchor: anchor, focus: focus)
            syncLayoutToRenderer()
        }
    }

    public override func mouseUp(with event: NSEvent) {
        if draggingDivider != nil {
            draggingDivider = nil
            dividerSentCells = 0
            NSCursor.arrow.set()
            return
        }

        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero

        if let pressedPane = remotePrimaryPressedPaneId {
            remotePrimaryPressedPaneId = nil
            if let layout = model.windowLayout,
                let cell = clampedCell(
                    for: pressedPane,
                    at: pt,
                    in: layout,
                    cellSize: cellSize,
                    scrollOffset: offset
                ),
                let mouseBytes = encodeRemoteMouse(
                    .release(button: 0),
                    paneId: pressedPane,
                    col: cell.col,
                    row: cell.row,
                    event: event,
                    allowOptionBypass: false
                )
            {
                model.sendBytes(mouseBytes, toPane: pressedPane)
            }
        }

        if let paneId = selectingPaneId,
            let sel = selectionByPane[paneId],
            sel.anchor == sel.focus
        {
            // Single click clears trivial 1-cell selection.
            selectionByPane.removeValue(forKey: paneId)
            syncLayoutToRenderer()
        }
        selectingPaneId = nil
        selectionAnchor = nil
    }

    public override func rightMouseDown(with event: NSEvent) {
        forwardSecondaryMousePress(button: 2, event: event)
    }

    public override func rightMouseUp(with event: NSEvent) {
        forwardSecondaryMouseRelease(button: 2, event: event)
    }

    public override func otherMouseDown(with event: NSEvent) {
        forwardSecondaryMousePress(button: 1, event: event)
    }

    public override func otherMouseUp(with event: NSEvent) {
        forwardSecondaryMouseRelease(button: 1, event: event)
    }

    public override func mouseMoved(with event: NSEvent) {
        guard window?.isKeyWindow == true,
            let layout = model.windowLayout,
            let focusedPane = model.focusedPaneId
        else { return }
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero
        guard
            let hit = PaneLayoutGeometry.hitTestPane(
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            ),
            hit.paneId == focusedPane,
            let mouseBytes = encodeRemoteMouse(
                .move,
                paneId: hit.paneId,
                col: hit.col,
                row: hit.row,
                event: event
            )
        else { return }
        model.sendBytes(mouseBytes, toPane: hit.paneId)
    }

    public override func scrollWheel(with event: NSEvent) {
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero

        let rawDeltaY =
            event.hasPreciseScrollingDeltas
            ? event.scrollingDeltaY : event.scrollingDeltaY * cellSize.height
        scrollWheelAccumulatorY += rawDeltaY
        let stepLines = Int(trunc(scrollWheelAccumulatorY / max(1, cellSize.height)))
        guard stepLines != 0 else { return }
        scrollWheelAccumulatorY -= CGFloat(stepLines) * cellSize.height

        if let layout = model.windowLayout,
            let hit = PaneLayoutGeometry.hitTestPane(
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            )
        {
            let kind: TerminalMouseEventKind = stepLines > 0 ? .wheelUp : .wheelDown
            if let bytes = encodeRemoteMouse(
                kind,
                paneId: hit.paneId,
                col: hit.col,
                row: hit.row,
                event: event
            ) {
                for _ in 0..<min(abs(stepLines), 8) {
                    model.sendBytes(bytes, toPane: hit.paneId)
                }
                return
            }
        }

        // Primary screen local scrollback (scrolling up moves farther into history).
        model.adjustScrollback(deltaRows: stepLines)
    }

    // MARK: - Private helpers

    private func forwardSecondaryMousePress(button: Int, event: NSEvent) {
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero
        guard let layout = model.windowLayout,
            let hit = PaneLayoutGeometry.hitTestPane(
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            ),
            let bytes = encodeRemoteMouse(
                .press(button: button),
                paneId: hit.paneId,
                col: hit.col,
                row: hit.row,
                event: event
            )
        else { return }
        remoteSecondaryPressedPaneByButton[button] = hit.paneId
        model.sendBytes(bytes, toPane: hit.paneId)
    }

    private func forwardSecondaryMouseRelease(button: Int, event: NSEvent) {
        guard let pressedPane = remoteSecondaryPressedPaneByButton.removeValue(forKey: button),
            let layout = model.windowLayout
        else { return }
        let pt = convert(event.locationInWindow, from: nil)
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let offset = metalHost?.scrollOffset ?? .zero
        guard
            let cell = clampedCell(
                for: pressedPane,
                at: pt,
                in: layout,
                cellSize: cellSize,
                scrollOffset: offset
            ),
            let bytes = encodeRemoteMouse(
                .release(button: button),
                paneId: pressedPane,
                col: cell.col,
                row: cell.row,
                event: event,
                allowOptionBypass: false
            )
        else { return }
        model.sendBytes(bytes, toPane: pressedPane)
    }

    private func clampedCell(
        for paneId: UInt64,
        at viewportPoint: CGPoint,
        in layout: VtWindowLayout,
        cellSize: CGSize,
        scrollOffset: CGPoint
    ) -> (row: Int, col: Int)? {
        guard
            let pane = PaneLayoutGeometry.placedPanes(in: layout, cellSize: cellSize)
                .first(where: { $0.paneId == paneId })
        else { return nil }
        let contentPt = CGPoint(
            x: viewportPoint.x + scrollOffset.x,
            y: viewportPoint.y + scrollOffset.y
        )
        let rawCol = Int(floor((contentPt.x - pane.frame.minX) / max(1, cellSize.width)))
        let rawRow = Int(floor((contentPt.y - pane.frame.minY) / max(1, cellSize.height)))
        let col = max(0, min(max(0, pane.columns - 1), rawCol))
        let row = max(0, min(max(0, pane.rows - 1), rawRow))
        return (row, col)
    }

    private func encodeRemoteMouse(
        _ kind: TerminalMouseEventKind,
        paneId: UInt64,
        col: Int,
        row: Int,
        event: NSEvent,
        allowOptionBypass: Bool = true
    ) -> Data? {
        // Holding Option temporarily bypasses remote mouse tracking for local selection.
        if allowOptionBypass && event.modifierFlags.contains(.option) {
            return nil
        }
        let tracking = effectiveMouseTracking(forPane: paneId)
        let sgr =
            model.windowLayout?.panes.first(where: { $0.id == paneId })?.mouseMode?.sgr ?? true
        return TerminalInputEncoder.encodeMouseEvent(
            kind,
            col: col,
            row: row,
            modifiers: extractModifiers(from: event),
            tracking: tracking,
            sgr: sgr
        )
    }

    private func effectiveMouseTracking(forPane paneId: UInt64) -> VtMouseTracking {
        // Live VtRenderSnapshot is authoritative once seeded; only consult capture-time layout
        // metadata before the first snapshot arrives.
        if let snap = model.paneSnapshots[paneId] {
            return snap.mouseTracking
        }
        switch model.windowLayout?.panes.first(where: { $0.id == paneId })?.mouseMode?.tracking {
        case .press: return .click
        case .drag: return .drag
        case .motion: return .move
        default: return .none
        }
    }

    /// Enables `.mouseMoved` strictly on a key window whose active pane requested motion tracking;
    /// removes it in all other cases to maintain zero background pointer wakeups.
    private func refreshMouseMovedTrackingArea() {
        let needsMoveTracking: Bool
        if window?.isKeyWindow == true, let paneId = model.focusedPaneId {
            needsMoveTracking = effectiveMouseTracking(forPane: paneId) == .move
        } else {
            needsMoveTracking = false
        }

        if needsMoveTracking {
            if mouseMoveTrackingArea == nil {
                let area = NSTrackingArea(
                    rect: .zero,
                    options: [.mouseMoved, .activeInKeyWindow, .inVisibleRect],
                    owner: self,
                    userInfo: nil
                )
                addTrackingArea(area)
                mouseMoveTrackingArea = area
            }
        } else if let existing = mouseMoveTrackingArea {
            removeTrackingArea(existing)
            mouseMoveTrackingArea = nil
        }
    }

    private func syncScrollbackToRenderer(interactive: Bool = true) {
        guard let metalHost, let layout = model.windowLayout else { return }
        let focusedId = model.focusedPaneId
        let offset = model.scrollbackOffsetRows
        for pane in layout.panes where pane.visible {
            if pane.id == focusedId, offset > 0, let snap = model.paneSnapshots[pane.id],
                !snap.altScreen
            {
                let visibleRows = Int(snap.rows)
                let count = min(offset, visibleRows)
                let fromBottom = max(0, offset - visibleRows)
                let rows = model.scrollbackSlice(
                    paneId: pane.id,
                    fromBottom: UInt32(fromBottom),
                    count: UInt32(count)
                )
                metalHost.updateScrollback(
                    forPane: pane.id,
                    rows: rows,
                    offsetRows: offset,
                    interactive: interactive
                )
            } else {
                metalHost.updateScrollback(
                    forPane: pane.id,
                    rows: [],
                    offsetRows: 0,
                    interactive: interactive
                )
            }
        }
    }

    private func syncLayoutToRenderer() {
        guard let metalHost, let layout = model.windowLayout else { return }
        let cellSize = CGSize(width: cellMetrics.cellWidth, height: cellMetrics.cellHeight)
        let placed = PaneLayoutGeometry.placedPanes(in: layout, cellSize: cellSize)
        let dividers = PaneLayoutGeometry.placedDividers(in: layout, cellSize: cellSize)
        let focusedId = model.focusedPaneId

        let rendererPanes = placed.map { pane in
            PlacedTerminalPane(
                paneId: pane.paneId,
                origin: pane.frame.origin,
                isFocused: pane.paneId == focusedId,
                selection: selectionByPane[pane.paneId]
            )
        }
        let activeBorder = placed.first(where: { $0.paneId == focusedId })?.frame
        metalHost.updateLayout(
            panes: rendererPanes,
            dividerRects: dividers.map(\.visualRect),
            activePaneBorderRect: activeBorder
        )
        syncScrollbackToRenderer()
    }

    private func clearSelection() {
        if !selectionByPane.isEmpty {
            selectionByPane.removeAll()
            syncLayoutToRenderer()
        }
    }

    private func extractModifiers(from event: NSEvent) -> HardwareKeyModifiers {
        let flags = event.modifierFlags
        let raw = flags.rawValue
        let hasLeftOpt = (raw & 0x0000_0020) != 0
        let hasRightOpt = (raw & 0x0000_0040) != 0
        let fallbackLeftOpt = flags.contains(.option) && !hasLeftOpt && !hasRightOpt
        return HardwareKeyModifiers(
            shift: flags.contains(.shift),
            control: flags.contains(.control),
            leftOption: hasLeftOpt || fallbackLeftOpt,
            rightOption: hasRightOpt,
            command: flags.contains(.command)
        )
    }
}

extension TntmuxTerminalView: SessionWindowModelDelegate {
    public func sessionWindowModelDidUpdateState(_ model: SessionWindowModel) {
        syncLayoutToRenderer()
        refreshMouseMovedTrackingArea()
    }

    public func sessionWindowModel(
        _ model: SessionWindowModel,
        didReceivePaneSnapshot snapshot: VtRenderSnapshot,
        forPane paneId: UInt64
    ) {
        metalHost?.applySnapshot(snapshot, forPane: paneId)
        if paneId == model.focusedPaneId && model.scrollbackOffsetRows > 0 {
            syncScrollbackToRenderer(interactive: false)
        }
        refreshMouseMovedTrackingArea()
    }

    public func sessionWindowModel(
        _ model: SessionWindowModel,
        didRequestClipboardWrite text: String,
        fromPane paneId: UInt64
    ) {
        guard
            ClipboardGate.shouldAcceptRemoteWrite(
                text: text,
                paneId: paneId,
                focusedPaneId: model.focusedPaneId,
                windowIsVisible: isWindowVisible,
                windowIsKey: window?.isKeyWindow ?? false
            )
        else { return }

        // Write string and ConcealedType atomically on a single NSPasteboardItem so clipboard
        // history managers never observe an unconcealed transient state.
        let item = NSPasteboardItem()
        item.setString(text, forType: .string)
        item.setData(
            Data(),
            forType: NSPasteboard.PasteboardType(ClipboardGate.concealedPasteboardType)
        )
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.writeObjects([item])
    }

    public func sessionWindowModel(_ model: SessionWindowModel, didRingBellInPane paneId: UInt64) {
        if window?.isKeyWindow == true {
            NSSound.beep()
        }
    }
}
