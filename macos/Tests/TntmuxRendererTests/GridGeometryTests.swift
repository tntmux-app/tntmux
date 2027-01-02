import CoreGraphics
import TntmuxRenderer
import XCTest

final class GridGeometryTests: XCTestCase {
    func testGridSizeClampsToTmuxBounds() {
        let metrics = CellMetrics(cellWidth: 8, cellHeight: 16, baselineOffset: 12)

        let tiny = TerminalGridGeometry.gridSize(
            forContentSize: CGSize(width: 4, height: 10),
            metrics: metrics
        )
        XCTAssertEqual(tiny, TerminalGridSize(columns: 2, rows: 2))

        let huge = TerminalGridGeometry.gridSize(
            forContentSize: CGSize(width: 20_000, height: 20_000),
            metrics: metrics
        )
        XCTAssertEqual(huge, TerminalGridSize(columns: 512, rows: 256))

        let normal = TerminalGridGeometry.gridSize(
            forContentSize: CGSize(width: 645, height: 389),
            metrics: metrics
        )
        XCTAssertEqual(normal, TerminalGridSize(columns: 80, rows: 24))

        let infinite = TerminalGridGeometry.gridSize(
            forContentSize: CGRect.infinite.size,
            metrics: metrics
        )
        XCTAssertEqual(infinite, TerminalGridSize(columns: 512, rows: 256))
    }

    func testFollowingViewportUnscaledSmallerAndLargerGrids() {
        let metrics = CellMetrics(cellWidth: 10, cellHeight: 20, baselineOffset: 15)

        // Remote grid smaller than viewport: top-left aligned with dark fill, zero overflow.
        let smaller = TerminalGridGeometry.followingViewport(
            remoteGrid: TerminalGridSize(columns: 80, rows: 24),
            viewportSize: CGSize(width: 1000, height: 600),
            metrics: metrics
        )
        XCTAssertEqual(smaller.contentSize, CGSize(width: 800, height: 480))
        XCTAssertFalse(smaller.requiresHorizontalScroll)
        XCTAssertFalse(smaller.requiresVerticalScroll)
        XCTAssertEqual(smaller.trailingFillWidth, 200)
        XCTAssertEqual(smaller.bottomFillHeight, 120)

        // Remote grid larger than viewport: clips with scrollable overflow, zero fill.
        let larger = TerminalGridGeometry.followingViewport(
            remoteGrid: TerminalGridSize(columns: 120, rows: 40),
            viewportSize: CGSize(width: 1000, height: 600),
            metrics: metrics
        )
        XCTAssertEqual(larger.contentSize, CGSize(width: 1200, height: 800))
        XCTAssertTrue(larger.requiresHorizontalScroll)
        XCTAssertTrue(larger.requiresVerticalScroll)
        XCTAssertEqual(larger.horizontalOverflow, 200)
        XCTAssertEqual(larger.verticalOverflow, 200)
        XCTAssertEqual(larger.trailingFillWidth, 0)
        XCTAssertEqual(larger.bottomFillHeight, 0)
    }
}
