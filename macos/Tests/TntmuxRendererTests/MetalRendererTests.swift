import CoreGraphics
import Foundation
import Metal
import TntmuxFFI
import TntmuxModel
import TntmuxRenderer
import XCTest

final class MetalRendererTests: XCTestCase {
    func testShaderStructLayoutsMatchMetalAlignment() {
        XCTAssertEqual(MemoryLayout<TerminalUniforms>.stride, 16)
        XCTAssertEqual(MemoryLayout<BackgroundInstance>.stride, 32)
        XCTAssertEqual(MemoryLayout<GlyphInstance>.stride, 64)
        XCTAssertEqual(MemoryLayout<DecorationInstance>.stride, 48)
    }

    func testThemeResolvesDefaultReverseAndConcealFlags() {
        let theme = TerminalTheme.default
        let plain = PackedCell(
            text: "a",
            fgRGB: 0x00FF_0000,
            bgRGB: 0x0000_FF00,
            flags: [.defaultFg, .defaultBg],
            width: 1
        )
        let plainRes = theme.resolveColors(for: plain, reverseVideo: false)
        XCTAssertEqual(plainRes.fg, theme.foreground)
        XCTAssertEqual(plainRes.bg, theme.background)
        XCTAssertTrue(plainRes.isDefaultBackground)

        let revRes = theme.resolveColors(for: plain, reverseVideo: true)
        XCTAssertEqual(revRes.fg, theme.background)
        XCTAssertEqual(revRes.bg, theme.foreground)
        XCTAssertFalse(revRes.isDefaultBackground)

        // Cell reverse XOR screen reverse cancels back to normal polarity.
        let cellRev = PackedCell(
            text: "b",
            fgRGB: 0x0011_2233,
            bgRGB: 0x0044_5566,
            flags: [.reverse],
            width: 1
        )
        let cancelled = theme.resolveColors(for: cellRev, reverseVideo: true)
        XCTAssertEqual(cancelled.fg, TerminalTheme.rgba(rgb: 0x0011_2233))
        XCTAssertEqual(cancelled.bg, TerminalTheme.rgba(rgb: 0x0044_5566))

        let concealed = PackedCell(
            text: "s",
            fgRGB: 0x00FF_FFFF,
            bgRGB: 0x0010_2030,
            flags: [.conceal],
            width: 1
        )
        let concealedRes = theme.resolveColors(for: concealed, reverseVideo: false)
        XCTAssertEqual(concealedRes.fg, concealedRes.bg)
    }

    func testCursorBlinkTogglesForFifteenSecondsThenHoldsSolid() {
        var blink = CursorBlinkStateMachine()
        XCTAssertFalse(blink.running)

        XCTAssertTrue(blink.observe(visible: true, blinks: true, sequence: 1))
        XCTAssertTrue(blink.running)
        XCTAssertTrue(blink.shown)

        // Re-observing the same sequence does not restart ticks.
        XCTAssertFalse(blink.observe(visible: true, blinks: true, sequence: 1))

        for step in 1..<CursorBlinkStateMachine.maxToggles {
            blink.tick()
            XCTAssertEqual(blink.shown, step % 2 == 0)
            XCTAssertTrue(blink.running)
        }

        // Final toggle transitions to solid and stops timer wakeups.
        blink.tick()
        XCTAssertTrue(blink.shown)
        XCTAssertFalse(blink.running)

        // Additional ticks while stopped are no-ops.
        blink.tick()
        XCTAssertTrue(blink.shown)
        XCTAssertFalse(blink.running)

        // New snapshot restarts the 15-second blink window.
        XCTAssertTrue(blink.observe(visible: true, blinks: true, sequence: 2))
        XCTAssertTrue(blink.running)

        // Losing visibility or blink stops immediately.
        XCTAssertFalse(blink.observe(visible: true, blinks: false, sequence: 2))
        XCTAssertFalse(blink.running)
        XCTAssertTrue(blink.shown)
    }

    func testSelectionNormalizationAndRowSpans() {
        let reversed = TerminalSelectionRange(
            anchor: TerminalCellPoint(row: 4, col: 10),
            focus: TerminalCellPoint(row: 2, col: 3)
        )
        XCTAssertEqual(reversed.start, TerminalCellPoint(row: 2, col: 3))
        XCTAssertEqual(reversed.end, TerminalCellPoint(row: 4, col: 10))
        XCTAssertNil(reversed.columnSpan(onRow: 1, totalColumns: 80))
        XCTAssertEqual(reversed.columnSpan(onRow: 2, totalColumns: 80), 3...79)
        XCTAssertEqual(reversed.columnSpan(onRow: 3, totalColumns: 80), 0...79)
        XCTAssertEqual(reversed.columnSpan(onRow: 4, totalColumns: 80), 0...10)
        XCTAssertNil(reversed.columnSpan(onRow: 5, totalColumns: 80))
    }

    func testCoreTextRasterizerHandlesAsciiBoldItalicCjkBoxDrawingAndColorEmoji() {
        let rasterizer = CoreTextGlyphRasterizer(fontSizePoints: 14.0, backingScale: 2.0)
        XCTAssertGreaterThan(rasterizer.metrics.cellWidth, 4.0)
        XCTAssertGreaterThan(rasterizer.metrics.cellHeight, 8.0)

        let ascii = rasterizer.rasterize(GlyphKey(text: "A"))
        XCTAssertFalse(ascii.isEmpty)
        XCTAssertFalse(ascii.isColor)
        XCTAssertEqual(ascii.bytesPerRow, ascii.width)

        let boldItalic = rasterizer.rasterize(GlyphKey(text: "W", bold: true, italic: true))
        XCTAssertFalse(boldItalic.isEmpty)
        XCTAssertFalse(boldItalic.isColor)

        let space = rasterizer.rasterize(GlyphKey(text: " "))
        XCTAssertTrue(space.isEmpty)

        // Box drawing fills edge-to-edge seamlessly horizontally.
        let hline = rasterizer.rasterize(GlyphKey(text: "─"))
        XCTAssertFalse(hline.isEmpty)
        XCTAssertFalse(hline.isColor)
        let midRow = (hline.height - 2) / 2
        XCTAssertEqual(hline.pixels[midRow * hline.width], 255)
        XCTAssertEqual(hline.pixels[midRow * hline.width + (hline.width - 1)], 255)

        // Wide CJK glyph uses 2x cell width.
        let cjk = rasterizer.rasterize(GlyphKey(text: "漢", cellWidthUnits: 2))
        XCTAssertFalse(cjk.isEmpty)
        XCTAssertGreaterThan(cjk.width, ascii.width)

        // Apple Color Emoji rasterizes into the 4-byte BGRA8 color lane.
        let emoji = rasterizer.rasterize(GlyphKey(text: "🚀", cellWidthUnits: 2))
        XCTAssertFalse(emoji.isEmpty)
        XCTAssertTrue(emoji.isColor)
        XCTAssertEqual(emoji.bytesPerRow, emoji.width * 4)
    }

    func testShelfAtlasPackerAndHeadlessAtlasEviction() {
        var packer = ShelfAtlasPacker(atlasWidth: 64, atlasHeight: 64, padding: 1)
        let a = packer.allocate(width: 30, height: 30)
        let b = packer.allocate(width: 30, height: 30)
        let c = packer.allocate(width: 30, height: 30)
        let d = packer.allocate(width: 30, height: 30)
        let overflow = packer.allocate(width: 30, height: 30)
        XCTAssertNotNil(a)
        XCTAssertNotNil(b)
        XCTAssertNotNil(c)
        XCTAssertNotNil(d)
        XCTAssertNil(overflow)

        // Small 64x64 headless atlas forces an eviction cleanly and bumps atlasVersion.
        let atlas = CoreTextGlyphAtlas(
            device: nil,
            fontSizePoints: 14.0,
            backingScale: 2.0,
            atlasDimension: 64
        )
        let initialVersion = atlas.atlasVersion
        for code in 0x21..<0x7E {
            let text = String(UnicodeScalar(code)!)
            _ = atlas.entry(for: GlyphKey(text: text))
        }
        XCTAssertGreaterThan(atlas.evictionCount, 0)
        XCTAssertGreaterThan(atlas.atlasVersion, initialVersion)

        // Oversized glyphs larger than a page cache `.empty` without thrashing eviction.
        let tinyAtlas = CoreTextGlyphAtlas(
            device: nil,
            fontSizePoints: 72.0,
            backingScale: 2.0,
            atlasDimension: 64
        )
        let firstOversized = tinyAtlas.entry(for: GlyphKey(text: "W", cellWidthUnits: 2))
        XCTAssertTrue(firstOversized.isEmpty)
        XCTAssertEqual(tinyAtlas.evictionCount, 0)
        let secondOversized = tinyAtlas.entry(for: GlyphKey(text: "W", cellWidthUnits: 2))
        XCTAssertTrue(secondOversized.isEmpty)
        XCTAssertEqual(tinyAtlas.evictionCount, 0)
    }

    func testDirtyRowBufferReusesUnchangedSlotsAcrossScrollRotation() {
        let atlas = CoreTextGlyphAtlas(device: nil, fontSizePoints: 13.0, backingScale: 2.0)
        let buffer = DirtyRowBuffer()

        let row0Bytes = makePackedRow(text: "row0", cols: 4)
        let row1Bytes = makePackedRow(text: "row1", cols: 4)
        let row2Bytes = makePackedRow(text: "row2", cols: 4)
        let row3Bytes = makePackedRow(text: "row3", cols: 4)

        // Initial full frame populates all 4 slots.
        let fullSnapshot = makeSnapshot(
            generation: 1,
            rows: 4,
            cols: 4,
            fullRedraw: true,
            rowSlots: [0, 1, 2, 3],
            dirtyRows: [
                VtSnapshotRow(row: 0, slot: 0, softWrapped: false, cellsPacked: row0Bytes),
                VtSnapshotRow(row: 1, slot: 1, softWrapped: false, cellsPacked: row1Bytes),
                VtSnapshotRow(row: 2, slot: 2, softWrapped: false, cellsPacked: row2Bytes),
                VtSnapshotRow(row: 3, slot: 3, softWrapped: false, cellsPacked: row3Bytes),
            ]
        )
        buffer.apply(
            snapshot: fullSnapshot,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }
        XCTAssertEqual(buffer.lastRebuiltRowCount, 4)
        XCTAssertEqual(buffer.lastReusedRowCount, 0)

        // Full-width scroll up by 1 line: row slots rotate [1, 2, 3, 0] and ONLY slot 0 (bottom
        // row 3) is dirty. Rows 0, 1, 2 reuse their slots with zero rebuilds.
        let newBottomBytes = makePackedRow(text: "row4", cols: 4, underlineStyle: 3, strike: true)
        let scrollSnapshot = makeSnapshot(
            generation: 2,
            rows: 4,
            cols: 4,
            fullRedraw: false,
            rowSlots: [1, 2, 3, 0],
            dirtyRows: [
                VtSnapshotRow(row: 3, slot: 0, softWrapped: false, cellsPacked: newBottomBytes),
            ]
        )
        buffer.apply(
            snapshot: scrollSnapshot,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        XCTAssertEqual(buffer.lastRebuiltRowCount, 1)
        XCTAssertEqual(buffer.lastReusedRowCount, 3)
        XCTAssertEqual(buffer.rowSlots, [1, 2, 3, 0])

        var batch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &batch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: TerminalSelectionRange(
                anchor: TerminalCellPoint(row: 1, col: 0),
                focus: TerminalCellPoint(row: 1, col: 3)
            ),
            cursorShown: true,
            isFocusedPane: true
        )
        // 4 rows x 4 non-space glyphs = 16 glyph quads.
        XCTAssertEqual(batch.glyphs.count, 16)
        // Selection highlight on row 1 produced a background quad.
        XCTAssertGreaterThanOrEqual(batch.backgrounds.count, 1)
        // Curly underline (4) + strikethrough (4) + block cursor (1) = 9 decorations.
        XCTAssertEqual(batch.decorations.count, 9)
    }

    func testDirtyRowBufferHandlesReverseVideoXorBackgroundCoalescingLinksAndCursors() {
        let atlas = CoreTextGlyphAtlas(device: nil, fontSizePoints: 13.0, backingScale: 2.0)
        let buffer = DirtyRowBuffer()

        // Row 0 on a reverse-video screen: cols 0..1 have cell `.reverse` + `.defaultBg`
        // (XOR cancels reverse -> must emit explicit dark theme.background run coalesced into
        // ONE quad, NOT vanish against the full-pane theme.foreground background); cols 2..3 are
        // normal default cells (no explicit bg quad needed).
        var row0 = Data()
        row0.append(
            makeCell(
                scalar: 0x52,
                flags: CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue
                    | CellFlags.reverse.rawValue
            )
        )
        row0.append(
            makeCell(
                scalar: 0x56,
                flags: CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue
                    | CellFlags.reverse.rawValue
            )
        )
        row0.append(
            makeCell(
                scalar: 0x4E,
                flags: CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue
            )
        )
        row0.append(
            makeCell(
                scalar: 0x4F,
                flags: CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue
            )
        )

        let snap = VtRenderSnapshot(
            generation: 1,
            rows: 1,
            cols: 4,
            fullRedraw: true,
            rowSlots: [0],
            dirtyRows: [VtSnapshotRow(row: 0, slot: 0, softWrapped: false, cellsPacked: row0)],
            cursor: VtCursorSnapshot(row: 0, col: 0, visible: true, blink: false, shape: .block),
            altScreen: false,
            reverseVideo: true,
            mouseTracking: .none,
            focusReporting: false,
            title: "",
            iconName: "",
            bellCount: 0,
            scrollbackLen: 0,
            links: [VtLinkSpan(row: 0, startCol: 0, endCol: 2, id: nil, uri: "https://example.com")],
            promptMarks: []
        )
        buffer.apply(
            snapshot: snap,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        var unfocusedBatch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &unfocusedBatch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: true,
            isFocusedPane: false
        )
        // Full-pane reverse fill + ONE coalesced dark background run for cols 0..1.
        XCTAssertEqual(unfocusedBatch.backgrounds.count, 2)
        XCTAssertEqual(unfocusedBatch.backgrounds[0].color, TerminalTheme.default.foreground)
        XCTAssertEqual(unfocusedBatch.backgrounds[1].color, TerminalTheme.default.background)
        XCTAssertEqual(
            unfocusedBatch.backgrounds[1].rect.z,
            Float(atlas.cellMetrics.cellWidth) * 2.0,
            accuracy: 0.01
        )
        // 1 OSC 8 link underline + 4 hollow-block cursor edges (non-overlapping corners).
        XCTAssertEqual(unfocusedBatch.decorations.count, 5)
        let topEdge = unfocusedBatch.decorations[1]
        let leftEdge = unfocusedBatch.decorations[3]
        XCTAssertGreaterThan(leftEdge.rect.y, topEdge.rect.y)

        // Verify underline and bar cursor shapes.
        let underlineSnap = VtRenderSnapshot(
            generation: 2,
            rows: 1,
            cols: 4,
            fullRedraw: false,
            rowSlots: [0],
            dirtyRows: [],
            cursor: VtCursorSnapshot(row: 0, col: 1, visible: true, blink: false, shape: .underline),
            altScreen: false,
            reverseVideo: true,
            mouseTracking: .none,
            focusReporting: false,
            title: "",
            iconName: "",
            bellCount: 0,
            scrollbackLen: 0,
            links: [],
            promptMarks: []
        )
        buffer.apply(
            snapshot: underlineSnap,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }
        var underlineBatch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &underlineBatch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: true,
            isFocusedPane: true
        )
        XCTAssertEqual(underlineBatch.decorations.count, 1)
        XCTAssertEqual(
            underlineBatch.decorations[0].rect.z,
            Float(atlas.cellMetrics.cellWidth),
            accuracy: 0.01
        )

        let barSnap = VtRenderSnapshot(
            generation: 3,
            rows: 1,
            cols: 4,
            fullRedraw: false,
            rowSlots: [0],
            dirtyRows: [],
            cursor: VtCursorSnapshot(row: 0, col: 2, visible: true, blink: false, shape: .bar),
            altScreen: false,
            reverseVideo: true,
            mouseTracking: .none,
            focusReporting: false,
            title: "",
            iconName: "",
            bellCount: 0,
            scrollbackLen: 0,
            links: [],
            promptMarks: []
        )
        buffer.apply(
            snapshot: barSnap,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }
        var barBatch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &barBatch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: true,
            isFocusedPane: true
        )
        XCTAssertEqual(barBatch.decorations.count, 1)
        XCTAssertEqual(
            barBatch.decorations[0].rect.w,
            Float(atlas.cellMetrics.cellHeight),
            accuracy: 0.01
        )
    }

    func testDirtyRowBufferRebuildsUntouchedRowsAfterMidApplyAtlasEviction() {
        let atlas = CoreTextGlyphAtlas(
            device: nil,
            fontSizePoints: 14.0,
            backingScale: 2.0,
            atlasDimension: 128
        )
        let buffer = DirtyRowBuffer()

        // Install a 2x10 full frame using only 'A' and 'B'.
        let snap1 = makeSnapshot(
            generation: 1,
            rows: 2,
            cols: 10,
            fullRedraw: true,
            rowSlots: [0, 1],
            dirtyRows: [
                VtSnapshotRow(
                    row: 0,
                    slot: 0,
                    softWrapped: false,
                    cellsPacked: makePackedRow(text: "AAAA", cols: 10)
                ),
                VtSnapshotRow(
                    row: 1,
                    slot: 1,
                    softWrapped: false,
                    cellsPacked: makePackedRow(text: "BBBB", cols: 10)
                ),
            ]
        )
        buffer.apply(
            snapshot: snap1,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        // Fill the remaining shelves of the 128x128 page right up to the eviction threshold while
        // keeping `atlasVersion` unchanged so the eviction fires inside `buffer.apply(...)`.
        let versionBefore = atlas.atlasVersion
        for code in 0x61..<0x7A {
            if atlas.cachedGlyphCount >= 14 {
                break
            }
            _ = atlas.entry(for: GlyphKey(text: String(UnicodeScalar(code)!)))
        }
        XCTAssertEqual(atlas.atlasVersion, versionBefore)

        // Incremental update touching ONLY row 1 with 10 fresh digits crosses capacity mid-apply.
        let snapIncr = makeSnapshot(
            generation: 2,
            rows: 2,
            cols: 10,
            fullRedraw: false,
            rowSlots: [0, 1],
            dirtyRows: [
                VtSnapshotRow(
                    row: 1,
                    slot: 1,
                    softWrapped: false,
                    cellsPacked: makePackedRow(text: "0123456789", cols: 10)
                ),
            ]
        )
        buffer.apply(
            snapshot: snapIncr,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        XCTAssertGreaterThan(atlas.atlasVersion, versionBefore)
        XCTAssertEqual(buffer.lastAtlasVersion, atlas.atlasVersion)
        XCTAssertEqual(buffer.lastRebuiltRowCount, 2)
        var batch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &batch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: false,
            isFocusedPane: true
        )
        // Row 0 ("AAAA", 4 glyphs) + Row 1 (10 glyphs) = 14 glyphs; row 0 was never blanked.
        XCTAssertEqual(batch.glyphs.count, 14)
    }

    func testDirtyRowBufferRendersScrollbackOverlayAndHidesCursorWhileScrolled() {
        let atlas = CoreTextGlyphAtlas(device: nil, fontSizePoints: 13.0, backingScale: 2.0)
        let buffer = DirtyRowBuffer()

        let liveSnap = makeSnapshot(
            generation: 1,
            rows: 2,
            cols: 4,
            fullRedraw: true,
            rowSlots: [0, 1],
            dirtyRows: [
                VtSnapshotRow(
                    row: 0,
                    slot: 0,
                    softWrapped: false,
                    cellsPacked: makePackedRow(text: "LIVE", cols: 4)
                ),
                VtSnapshotRow(
                    row: 1,
                    slot: 1,
                    softWrapped: false,
                    cellsPacked: makePackedRow(text: "BOTM", cols: 4)
                ),
            ]
        )
        buffer.apply(
            snapshot: liveSnap,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        let historyRow = VtScrollbackRow(
            softWrapped: false,
            cellsPacked: makePackedRow(text: "HIST", cols: 4)
        )
        buffer.setScrollbackOverlay(
            rows: [historyRow],
            offsetRows: 1,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }

        var scrolledBatch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &scrolledBatch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: true,
            isFocusedPane: true
        )
        // Row 0 renders "HIST" (4 glyphs), row 1 renders shifted live row 0 "LIVE" (4 glyphs),
        // and cursor is suppressed while viewing scrollback history.
        XCTAssertEqual(scrolledBatch.glyphs.count, 8)
        XCTAssertEqual(scrolledBatch.decorations.count, 0)

        // Returning to live bottom restores the cursor immediately.
        buffer.setScrollbackOverlay(
            rows: [],
            offsetRows: 0,
            metrics: atlas.cellMetrics,
            theme: .default,
            atlasVersion: atlas.atlasVersion
        ) { atlas.entry(for: $0) }
        var liveBatch = FrameInstanceBatch()
        buffer.appendInstances(
            into: &liveBatch,
            paneOrigin: .zero,
            metrics: atlas.cellMetrics,
            theme: .default,
            selection: nil,
            cursorShown: true,
            isFocusedPane: true
        )
        XCTAssertEqual(liveBatch.decorations.count, 1)
    }

    func testFramePacingZeroIdleRendersAndUnfocusedThirtyFpsCap() {
        var pacing = FramePacingController(
            isVisible: true,
            isKeyOrHovered: false,
            capUnfocusedOutputTo30Fps: true
        )

        // Idle surface produces zero renders.
        XCTAssertEqual(pacing.evaluate(now: 1.0), .idle)
        XCTAssertEqual(pacing.renderedFrameCount, 0)

        // First dirty frame renders immediately.
        XCTAssertEqual(pacing.markNeedsRender(now: 1.0), .renderNow)
        pacing.didRender(at: 1.0)
        XCTAssertEqual(pacing.renderedFrameCount, 1)
        XCTAssertEqual(pacing.evaluate(now: 1.005), .idle)

        // Second dirty frame 10 ms later while unfocused is deferred to 30 fps beat.
        let decision = pacing.markNeedsRender(now: 1.010)
        if case .deferRender(let delay) = decision {
            XCTAssertEqual(delay, (1.0 / 30.0) - 0.010, accuracy: 0.0005)
        } else {
            XCTFail("Expected .deferRender, got \(decision)")
        }

        // Interactive input or becoming key/hovered bypasses the unfocused cap immediately.
        XCTAssertEqual(pacing.evaluate(now: 1.010, interactive: true), .renderNow)

        // Occluded/hidden windows stay idle even when dirty.
        pacing.isVisible = false
        XCTAssertEqual(pacing.evaluate(now: 2.0, interactive: true), .idle)
    }

    @MainActor
    func testMetalPipelineCompilationAndOffscreenRenderWhenGpuAvailable() throws {
        guard let device = MTLCreateSystemDefaultDevice() else {
            throw XCTSkip("No Metal GPU device available on this runner")
        }

        let host = try MetalTerminalLayerHost(
            device: device,
            theme: .default,
            fontSizePoints: 13.0,
            backingScale: 2.0
        )
        host.updateDrawableSize(CGSize(width: 320, height: 160), backingScale: 2.0)
        host.updateWindowState(
            isVisible: true,
            isKey: true,
            isHovered: false,
            capUnfocusedOutputTo30Fps: true
        )

        let row0 = makePackedRow(text: "Hi🚀", cols: 4)
        let snapshot = makeSnapshot(
            generation: 1,
            rows: 1,
            cols: 4,
            fullRedraw: true,
            rowSlots: [0],
            dirtyRows: [VtSnapshotRow(row: 0, slot: 0, softWrapped: false, cellsPacked: row0)]
        )
        host.updateLayout(
            panes: [PlacedTerminalPane(paneId: 1, origin: .zero, isFocused: true)],
            dividerRects: [],
            activePaneBorderRect: nil
        )
        host.applySnapshot(snapshot, forPane: 1)

        let texture = host.renderOffscreen(widthPx: 640, heightPx: 320)
        XCTAssertNotNil(texture)
        XCTAssertEqual(texture?.width, 640)
        XCTAssertEqual(texture?.height, 320)

        if let tex = texture {
            var pixels = [UInt8](repeating: 0, count: 640 * 320 * 4)
            tex.getBytes(
                &pixels,
                bytesPerRow: 640 * 4,
                from: MTLRegionMake2D(0, 0, 640, 320),
                mipmapLevel: 0
            )
            // Verify the top-left rendered area contains non-background pixels (glyphs / cursor).
            let bgB = UInt8(round(TerminalTheme.default.background.z * 255.0))
            let bgG = UInt8(round(TerminalTheme.default.background.y * 255.0))
            let bgR = UInt8(round(TerminalTheme.default.background.x * 255.0))
            var litPixels = 0
            for i in stride(from: 0, to: pixels.count, by: 4) {
                if abs(Int(pixels[i]) - Int(bgB)) > 4
                    || abs(Int(pixels[i + 1]) - Int(bgG)) > 4
                    || abs(Int(pixels[i + 2]) - Int(bgR)) > 4
                {
                    litPixels += 1
                }
            }
            XCTAssertGreaterThan(litPixels, 20)
        }

        host.teardown()
    }

    private func makeCell(
        scalar: UInt32,
        fgRGB: UInt32 = 0,
        bgRGB: UInt32 = 0,
        flags: UInt32,
        width: UInt8 = 1
    ) -> Data {
        var cell = [UInt8](repeating: 0, count: 80)
        writeUInt32LE(scalar, into: &cell, at: 0)
        writeUInt32LE(fgRGB, into: &cell, at: 64)
        writeUInt32LE(bgRGB, into: &cell, at: 68)
        writeUInt32LE(flags, into: &cell, at: 72)
        cell[76] = width
        return Data(cell)
    }

    private func makeSnapshot(
        generation: UInt64,
        rows: UInt16,
        cols: UInt16,
        fullRedraw: Bool,
        rowSlots: [UInt16],
        dirtyRows: [VtSnapshotRow]
    ) -> VtRenderSnapshot {
        VtRenderSnapshot(
            generation: generation,
            rows: rows,
            cols: cols,
            fullRedraw: fullRedraw,
            rowSlots: rowSlots,
            dirtyRows: dirtyRows,
            cursor: VtCursorSnapshot(row: 0, col: 0, visible: true, blink: false, shape: .block),
            altScreen: false,
            reverseVideo: false,
            mouseTracking: .none,
            focusReporting: false,
            title: "",
            iconName: "",
            bellCount: 0,
            scrollbackLen: 0,
            links: [],
            promptMarks: []
        )
    }

    private func makePackedRow(
        text: String,
        cols: Int,
        underlineStyle: UInt32 = 0,
        strike: Bool = false
    ) -> Data {
        var data = Data()
        let scalars = Array(text.unicodeScalars)
        var col = 0
        var idx = 0
        while col < cols {
            var cell = [UInt8](repeating: 0, count: 80)
            var width: UInt8 = 1
            if idx < scalars.count {
                let scalar = scalars[idx]
                idx += 1
                writeUInt32LE(scalar.value, into: &cell, at: 0)
                if scalar.value >= 0x1F300 {
                    width = 2
                }
            }
            var flags: UInt32 = CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue
            flags |= (underlineStyle & 0x3) << 1
            if strike {
                flags |= CellFlags.strike.rawValue
            }
            writeUInt32LE(flags, into: &cell, at: 72)
            cell[76] = width
            data.append(contentsOf: cell)
            col += 1
            if width == 2 && col < cols {
                var trail = [UInt8](repeating: 0, count: 80)
                writeUInt32LE(flags, into: &trail, at: 72)
                trail[76] = 0
                data.append(contentsOf: trail)
                col += 1
            }
        }
        return data
    }

    private func writeUInt32LE(_ value: UInt32, into bytes: inout [UInt8], at offset: Int) {
        bytes[offset] = UInt8(value & 0xFF)
        bytes[offset + 1] = UInt8((value >> 8) & 0xFF)
        bytes[offset + 2] = UInt8((value >> 16) & 0xFF)
        bytes[offset + 3] = UInt8((value >> 24) & 0xFF)
    }
}
