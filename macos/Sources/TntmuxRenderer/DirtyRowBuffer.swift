import CoreGraphics
import Foundation
import simd
import TntmuxFFI
import TntmuxModel

/// Flattened screen-space Metal instance arrays emitted for one frame.
public struct FrameInstanceBatch: Sendable, Equatable {
    public var backgrounds: [BackgroundInstance]
    public var glyphs: [GlyphInstance]
    public var decorations: [DecorationInstance]

    public init(
        backgrounds: [BackgroundInstance] = [],
        glyphs: [GlyphInstance] = [],
        decorations: [DecorationInstance] = []
    ) {
        self.backgrounds = backgrounds
        self.glyphs = glyphs
        self.decorations = decorations
    }
}

/// Per-pane GPU row-slot buffer implementing zero-reupload full-width scroll rotation.
///
/// Each live row's instances are stored relative to `y = 0` inside its assigned GPU slot
/// (`snapshot.rowSlots[row]`). On incremental updates and scrolls, only slots present in
/// `snapshot.dirtyRows` are rebuilt; unchanged and scrolled rows reuse their existing slot data.
public final class DirtyRowBuffer {
    private struct RowSlotData {
        var rawPackedCells: Data = Data()
        var backgrounds: [BackgroundInstance] = []
        var glyphs: [GlyphInstance] = []
        var decorations: [DecorationInstance] = []
    }

    public private(set) var rows: Int = 0
    public private(set) var cols: Int = 0
    public private(set) var rowSlots: [UInt16] = []
    public private(set) var lastGeneration: UInt64 = 0
    public private(set) var lastAtlasVersion: UInt64 = 0
    public private(set) var lastReverseVideo: Bool = false
    public private(set) var cursor: VtCursorSnapshot = VtCursorSnapshot(
        row: 0,
        col: 0,
        visible: true,
        blink: false,
        shape: .block
    )

    /// Diagnostic counters verifying incremental dirty-row reuse in unit tests.
    public private(set) var lastRebuiltRowCount: Int = 0
    public private(set) var lastReusedRowCount: Int = 0
    public private(set) var totalRebuiltRows: Int = 0
    public private(set) var totalApplies: Int = 0

    private var slots: [RowSlotData] = []
    private var rowLinks: [Int: [VtLinkSpan]] = [:]
    private var scrollbackOverlaySlots: [RowSlotData] = []
    private var scrollbackOffsetRows: Int = 0

    public var hasScrollbackOverlay: Bool {
        scrollbackOffsetRows > 0 || !scrollbackOverlaySlots.isEmpty
    }

    public init() {}

    /// Applies `snapshot` into this pane's slot table, rebuilding only changed slots.
    ///
    /// Pass `atlasVersion` as an expression (such as `atlas.atlasVersion`); if `resolveGlyph`
    /// triggers an atlas eviction mid-apply, `DirtyRowBuffer` automatically rebuilds retained rows
    /// from their cached packed bytes so no slot retains stale UV coordinates.
    public func apply(
        snapshot: VtRenderSnapshot,
        metrics: CellMetrics,
        theme: TerminalTheme,
        atlasVersion: @autoclosure () -> UInt64,
        resolveGlyph: (GlyphKey) -> GlyphAtlasEntry
    ) {
        let initialAtlasVersion = atlasVersion()
        let newRows = Int(snapshot.rows)
        let newCols = Int(snapshot.cols)
        let geometryChanged = newRows != rows || newCols != cols
        let appearanceChanged =
            initialAtlasVersion != lastAtlasVersion || snapshot.reverseVideo != lastReverseVideo

        if snapshot.fullRedraw || geometryChanged {
            rows = newRows
            cols = newCols
            slots = Array(repeating: RowSlotData(), count: max(0, newRows))
        }

        rowSlots =
            snapshot.rowSlots.count == newRows
            ? snapshot.rowSlots
            : (0..<newRows).map { UInt16($0) }

        var newLinksByRow: [Int: [VtLinkSpan]] = [:]
        for link in snapshot.links {
            newLinksByRow[Int(link.row), default: []].append(link)
        }
        rowLinks = newLinksByRow

        var dirtySlotSet = Set<Int>()
        var rebuilt = 0
        for dirtyRow in snapshot.dirtyRows {
            let slotIndex = Int(dirtyRow.slot)
            guard slotIndex >= 0, slotIndex < slots.count else { continue }
            let packed = Data(dirtyRow.cellsPacked)
            slots[slotIndex] = buildSlot(
                packedBytes: packed,
                cols: newCols,
                metrics: metrics,
                theme: theme,
                reverseVideo: snapshot.reverseVideo,
                resolveGlyph: resolveGlyph
            )
            dirtySlotSet.insert(slotIndex)
            rebuilt += 1
        }

        let afterDirtyAtlasVersion = atlasVersion()
        let evictedDuringDirty = afterDirtyAtlasVersion != initialAtlasVersion

        if evictedDuringDirty {
            // Re-build every slot (including rows built before the eviction) against the fresh
            // atlas page so every UV points into the active texture.
            rebuilt = 0
            for slotIndex in 0..<slots.count {
                let packed = slots[slotIndex].rawPackedCells
                guard !packed.isEmpty else { continue }
                slots[slotIndex] = buildSlot(
                    packedBytes: packed,
                    cols: newCols,
                    metrics: metrics,
                    theme: theme,
                    reverseVideo: snapshot.reverseVideo,
                    resolveGlyph: resolveGlyph
                )
                rebuilt += 1
            }
        } else if appearanceChanged && !snapshot.fullRedraw && !geometryChanged {
            // Atlas UVs or screen-wide reverse video changed before this incremental snapshot:
            // rebuild the remaining retained slots from their cached packed bytes.
            for slotIndex in 0..<slots.count where !dirtySlotSet.contains(slotIndex) {
                let packed = slots[slotIndex].rawPackedCells
                guard !packed.isEmpty else { continue }
                slots[slotIndex] = buildSlot(
                    packedBytes: packed,
                    cols: newCols,
                    metrics: metrics,
                    theme: theme,
                    reverseVideo: snapshot.reverseVideo,
                    resolveGlyph: resolveGlyph
                )
                rebuilt += 1
            }
        }

        lastGeneration = snapshot.generation
        lastAtlasVersion = atlasVersion()
        lastReverseVideo = snapshot.reverseVideo
        cursor = snapshot.cursor
        lastRebuiltRowCount = rebuilt
        lastReusedRowCount = max(0, newRows - rebuilt)
        totalRebuiltRows += rebuilt
        totalApplies += 1
    }

    /// Rebuilds every retained row slot from its cached packed cells (for example, after a font
    /// size change, backing-scale change, or atlas page eviction).
    public func rebuildAllSlots(
        metrics: CellMetrics,
        theme: TerminalTheme,
        atlasVersion: @autoclosure () -> UInt64,
        resolveGlyph: (GlyphKey) -> GlyphAtlasEntry
    ) {
        var rebuilt = 0
        for slotIndex in 0..<slots.count {
            let packed = slots[slotIndex].rawPackedCells
            guard !packed.isEmpty else { continue }
            slots[slotIndex] = buildSlot(
                packedBytes: packed,
                cols: cols,
                metrics: metrics,
                theme: theme,
                reverseVideo: lastReverseVideo,
                resolveGlyph: resolveGlyph
            )
            rebuilt += 1
        }
        lastAtlasVersion = atlasVersion()
        lastRebuiltRowCount = rebuilt
        lastReusedRowCount = max(0, rows - rebuilt)
        totalRebuiltRows += rebuilt
        if !scrollbackOverlaySlots.isEmpty {
            for idx in 0..<scrollbackOverlaySlots.count {
                let packed = scrollbackOverlaySlots[idx].rawPackedCells
                guard !packed.isEmpty else { continue }
                scrollbackOverlaySlots[idx] = buildSlot(
                    packedBytes: packed,
                    cols: cols,
                    metrics: metrics,
                    theme: theme,
                    reverseVideo: lastReverseVideo,
                    resolveGlyph: resolveGlyph
                )
            }
        }
    }

    /// Configures a local scrollback history overlay (`offsetRows > 0`) displayed above the top of
    /// the live screen; pass `offsetRows == 0` to return to live rendering with zero overhead.
    public func setScrollbackOverlay(
        rows historyRows: [VtScrollbackRow],
        offsetRows: Int,
        metrics: CellMetrics,
        theme: TerminalTheme,
        atlasVersion: @autoclosure () -> UInt64,
        resolveGlyph: (GlyphKey) -> GlyphAtlasEntry
    ) {
        let clampedOffset = max(0, offsetRows)
        guard clampedOffset > 0, !historyRows.isEmpty, rows > 0 else {
            scrollbackOffsetRows = 0
            scrollbackOverlaySlots.removeAll(keepingCapacity: false)
            return
        }
        let visibleHistory = min(rows, historyRows.count)
        scrollbackOffsetRows = clampedOffset
        scrollbackOverlaySlots = (0..<visibleHistory).map { idx in
            buildSlot(
                packedBytes: Data(historyRows[idx].cellsPacked),
                cols: cols,
                metrics: metrics,
                theme: theme,
                reverseVideo: lastReverseVideo,
                resolveGlyph: resolveGlyph
            )
        }
        lastAtlasVersion = atlasVersion()
    }

    /// Emits screen-space background, glyph, and decoration instances for this pane.
    public func appendInstances(
        into batch: inout FrameInstanceBatch,
        paneOrigin: CGPoint,
        metrics: CellMetrics,
        theme: TerminalTheme,
        selection: TerminalSelectionRange?,
        cursorShown: Bool,
        isFocusedPane: Bool
    ) {
        let originX = Float(paneOrigin.x)
        let cellW = Float(metrics.cellWidth)
        let cellH = Float(metrics.cellHeight)
        let strokePt = Float(max(0.5, 1.0 / metrics.backingScale))

        // Screen-wide reverse video paints the full pane background in the foreground tone.
        if lastReverseVideo && rows > 0 && cols > 0 {
            batch.backgrounds.append(
                BackgroundInstance(
                    rect: SIMD4<Float>(
                        originX,
                        Float(paneOrigin.y),
                        Float(cols) * cellW,
                        Float(rows) * cellH
                    ),
                    color: theme.foreground
                )
            )
        }

        let overlayCount = scrollbackOffsetRows > 0 ? min(rows, scrollbackOverlaySlots.count) : 0
        for row in 0..<rows {
            let rowY = Float(paneOrigin.y) + Float(row) * cellH
            let slot: RowSlotData
            let liveRowIndex: Int?
            if row < overlayCount {
                slot = scrollbackOverlaySlots[row]
                liveRowIndex = nil
            } else {
                let shiftedLiveRow = row - overlayCount
                guard shiftedLiveRow >= 0, shiftedLiveRow < rowSlots.count else { continue }
                let slotIndex = Int(rowSlots[shiftedLiveRow])
                guard slotIndex >= 0, slotIndex < slots.count else { continue }
                slot = slots[slotIndex]
                liveRowIndex = shiftedLiveRow
            }

            for var bg in slot.backgrounds {
                bg.rect.x += originX
                bg.rect.y += rowY
                batch.backgrounds.append(bg)
            }

            if let selection, let span = selection.columnSpan(onRow: row, totalColumns: cols) {
                let x = originX + Float(span.lowerBound) * cellW
                let w = Float(span.upperBound - span.lowerBound + 1) * cellW
                batch.backgrounds.append(
                    BackgroundInstance(
                        rect: SIMD4<Float>(x, rowY, w, cellH),
                        color: theme.selectionColor
                    )
                )
            }

            for var glyph in slot.glyphs {
                glyph.rect.x += originX
                glyph.rect.y += rowY
                batch.glyphs.append(glyph)
            }

            for var deco in slot.decorations {
                deco.rect.x += originX
                deco.rect.y += rowY
                batch.decorations.append(deco)
            }

            if let liveRowIndex, let links = rowLinks[liveRowIndex] {
                for link in links {
                    let startCol = max(0, min(cols, Int(link.startCol)))
                    let endCol = max(startCol, min(cols, Int(link.endCol)))
                    guard endCol > startCol else { continue }
                    let x = originX + Float(startCol) * cellW
                    let w = Float(endCol - startCol) * cellW
                    let underlineY = rowY + cellH - strokePt
                    batch.decorations.append(
                        DecorationInstance(
                            rect: SIMD4<Float>(x, underlineY, w, strokePt),
                            color: theme.linkUnderlineColor,
                            params: SIMD4<Float>(1, cellW, strokePt, Float(metrics.backingScale))
                        )
                    )
                }
            }
        }

        if overlayCount == 0 && cursor.visible && cursorShown && Int(cursor.row) < rows
            && Int(cursor.col) < cols
        {
            appendCursor(
                into: &batch,
                paneOrigin: paneOrigin,
                metrics: metrics,
                theme: theme,
                isFocusedPane: isFocusedPane
            )
        }
    }

    private func appendCursor(
        into batch: inout FrameInstanceBatch,
        paneOrigin: CGPoint,
        metrics: CellMetrics,
        theme: TerminalTheme,
        isFocusedPane: Bool
    ) {
        let cellW = Float(metrics.cellWidth)
        let cellH = Float(metrics.cellHeight)
        let x = Float(paneOrigin.x) + Float(cursor.col) * cellW
        let y = Float(paneOrigin.y) + Float(cursor.row) * cellH
        let stroke = Float(max(1.5, 2.0 / metrics.backingScale))
        let color = isFocusedPane ? theme.cursorColor : SIMD4<Float>(
            theme.cursorColor.x,
            theme.cursorColor.y,
            theme.cursorColor.z,
            0.45
        )
        let solidParams = SIMD4<Float>(0, cellW, stroke, Float(metrics.backingScale))

        switch cursor.shape {
        case .block:
            if isFocusedPane {
                let blockColor = SIMD4<Float>(color.x, color.y, color.z, 0.55)
                batch.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, y, cellW, cellH),
                        color: blockColor,
                        params: solidParams
                    )
                )
            } else {
                // Hollow block outline with non-overlapping corners when pane is unfocused.
                let sideHeight = max(0, cellH - stroke * 2.0)
                batch.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, y, cellW, stroke),
                        color: color,
                        params: solidParams
                    )
                )
                batch.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, y + cellH - stroke, cellW, stroke),
                        color: color,
                        params: solidParams
                    )
                )
                if sideHeight > 0 {
                    batch.decorations.append(
                        DecorationInstance(
                            rect: SIMD4<Float>(x, y + stroke, stroke, sideHeight),
                            color: color,
                            params: solidParams
                        )
                    )
                    batch.decorations.append(
                        DecorationInstance(
                            rect: SIMD4<Float>(x + cellW - stroke, y + stroke, stroke, sideHeight),
                            color: color,
                            params: solidParams
                        )
                    )
                }
            }
        case .underline:
            let h = max(stroke, 2.0)
            batch.decorations.append(
                DecorationInstance(
                    rect: SIMD4<Float>(x, y + cellH - h, cellW, h),
                    color: color,
                    params: solidParams
                )
            )
        case .bar:
            let w = max(stroke, 2.0)
            batch.decorations.append(
                DecorationInstance(
                    rect: SIMD4<Float>(x, y, w, cellH),
                    color: color,
                    params: solidParams
                )
            )
        }
    }

    private func buildSlot(
        packedBytes: Data,
        cols: Int,
        metrics: CellMetrics,
        theme: TerminalTheme,
        reverseVideo: Bool,
        resolveGlyph: (GlyphKey) -> GlyphAtlasEntry
    ) -> RowSlotData {
        let cells = PackedCell.decodeRow(packedBytes)
        let count = min(cells.count, cols)
        let cellW = Float(metrics.cellWidth)
        let cellH = Float(metrics.cellHeight)
        let scale = Float(metrics.backingScale)
        let stroke = Float(max(0.5, 1.0 / metrics.backingScale))

        var slot = RowSlotData(rawPackedCells: packedBytes)
        slot.glyphs.reserveCapacity(count)

        var bgRunStart: Int?
        var bgRunColor: SIMD4<Float> = .zero
        let basePaneBg = reverseVideo ? theme.foreground : theme.background

        func flushBgRun(endCol: Int) {
            guard let start = bgRunStart, endCol > start else { return }
            slot.backgrounds.append(
                BackgroundInstance(
                    rect: SIMD4<Float>(
                        Float(start) * cellW,
                        0,
                        Float(endCol - start) * cellW,
                        cellH
                    ),
                    color: bgRunColor
                )
            )
            bgRunStart = nil
        }

        for col in 0..<count {
            let cell = cells[col]
            let (fg, bg, _) = theme.resolveColors(
                for: cell,
                reverseVideo: reverseVideo
            )
            let needsExplicitBg = bg != basePaneBg
            if needsExplicitBg {
                if bgRunStart == nil {
                    bgRunStart = col
                    bgRunColor = bg
                } else if bg != bgRunColor {
                    flushBgRun(endCol: col)
                    bgRunStart = col
                    bgRunColor = bg
                }
            } else {
                flushBgRun(endCol: col)
            }

            // Skip trailing half of a wide glyph (`width == 0`); its leading cell drew both columns.
            if cell.width == 0 {
                continue
            }

            let spanCols = min(cell.width >= 2 ? 2 : 1, count - col)
            let x = Float(col) * cellW
            let spanW = Float(spanCols) * cellW

            if !cell.text.isEmpty && cell.text != " " && !cell.flags.contains(.conceal) {
                let key = GlyphKey(
                    text: cell.text,
                    bold: cell.flags.contains(.bold),
                    italic: cell.flags.contains(.italic),
                    cellWidthUnits: UInt8(spanCols)
                )
                let entry = resolveGlyph(key)
                if !entry.isEmpty {
                    let uv = SIMD4<Float>(
                        Float(entry.uvRect.minX),
                        Float(entry.uvRect.minY),
                        Float(entry.uvRect.maxX),
                        Float(entry.uvRect.maxY)
                    )
                    slot.glyphs.append(
                        GlyphInstance(
                            rect: SIMD4<Float>(x, 0, spanW, cellH),
                            uvRect: uv,
                            fgColor: fg,
                            isColor: entry.isColor
                        )
                    )
                }
            }

            let underline = cell.flags.underlineStyle
            if underline == 1 {
                slot.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, cellH - stroke, spanW, stroke),
                        color: fg,
                        params: SIMD4<Float>(1, cellW, stroke, scale)
                    )
                )
            } else if underline == 2 {
                let bottomY = cellH - stroke
                let upperY = max(0, bottomY - stroke * 2.0)
                slot.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, bottomY, spanW, stroke),
                        color: fg,
                        params: SIMD4<Float>(2, cellW, stroke, scale)
                    )
                )
                slot.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, upperY, spanW, stroke),
                        color: fg,
                        params: SIMD4<Float>(2, cellW, stroke, scale)
                    )
                )
            } else if underline == 3 {
                let waveH = max(stroke * 3.0, 3.0)
                slot.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, cellH - waveH, spanW, waveH),
                        color: fg,
                        params: SIMD4<Float>(3, cellW, stroke, scale)
                    )
                )
            }

            if cell.flags.contains(.strike) {
                let strikeY = cellH * 0.5 - stroke * 0.5
                slot.decorations.append(
                    DecorationInstance(
                        rect: SIMD4<Float>(x, strikeY, spanW, stroke),
                        color: fg,
                        params: SIMD4<Float>(0, cellW, stroke, scale)
                    )
                )
            }
        }

        flushBgRun(endCol: count)
        return slot
    }
}
