import CoreGraphics
import Foundation

/// Raster cell dimensions in points for a terminal font at a given display backing scale.
public struct CellMetrics: Sendable, Equatable {
    public let cellWidth: CGFloat
    public let cellHeight: CGFloat
    public let baselineOffset: CGFloat
    public let backingScale: CGFloat

    public init(
        cellWidth: CGFloat,
        cellHeight: CGFloat,
        baselineOffset: CGFloat,
        backingScale: CGFloat = 2.0
    ) {
        self.cellWidth = max(1.0, cellWidth)
        self.cellHeight = max(1.0, cellHeight)
        self.baselineOffset = max(0.0, baselineOffset)
        self.backingScale = max(1.0, backingScale)
    }
}

/// Terminal window dimensions in character cells, clamped to TNTmux's tmux limits.
public struct TerminalGridSize: Sendable, Equatable {
    public static let minColumns = 2
    public static let maxColumns = 512
    public static let minRows = 2
    public static let maxRows = 256

    public let columns: Int
    public let rows: Int

    public init(columns: Int, rows: Int) {
        self.columns = min(max(columns, Self.minColumns), Self.maxColumns)
        self.rows = min(max(rows, Self.minRows), Self.maxRows)
    }
}

/// Unscaled viewport geometry when a passively following window's remote tmux grid differs from
/// the native `NSWindow` content bounds.
public struct FollowingViewport: Sendable, Equatable {
    /// Total pixel-aligned point size of the remote tmux grid at native font metrics.
    public let contentSize: CGSize
    /// Horizontal overflow beyond the visible window width (`0` when the grid fits).
    public let horizontalOverflow: CGFloat
    /// Vertical overflow beyond the visible window height (`0` when the grid fits).
    public let verticalOverflow: CGFloat
    /// Trailing dark fill on the right when the remote grid is narrower than the window.
    public let trailingFillWidth: CGFloat
    /// Bottom dark fill when the remote grid is shorter than the window.
    public let bottomFillHeight: CGFloat

    public var requiresHorizontalScroll: Bool {
        horizontalOverflow > 0
    }

    public var requiresVerticalScroll: Bool {
        verticalOverflow > 0
    }
}

/// Pure cell-grid and `Following`-state viewport math shared by window resize and Metal rendering.
public enum TerminalGridGeometry {
    /// Computes clamped `cols × rows` fitting inside `contentSize` at native `metrics`.
    public static func gridSize(forContentSize contentSize: CGSize, metrics: CellMetrics)
        -> TerminalGridSize
    {
        let width = contentSize.width.isFinite ? max(0, contentSize.width) : CGFloat(TerminalGridSize.maxColumns) * metrics.cellWidth
        let height = contentSize.height.isFinite ? max(0, contentSize.height) : CGFloat(TerminalGridSize.maxRows) * metrics.cellHeight
        let rawCols = floor(width / metrics.cellWidth)
        let rawRows = floor(height / metrics.cellHeight)
        let cols = Int(min(rawCols, CGFloat(TerminalGridSize.maxColumns)))
        let rows = Int(min(rawRows, CGFloat(TerminalGridSize.maxRows)))
        return TerminalGridSize(columns: cols, rows: rows)
    }

    /// Computes unscaled layout metrics for a remote tmux grid drawn at native font size.
    ///
    /// Smaller remote grids align top-left with dark background fill; larger grids clip and expose
    /// positive overflow so scrollbars pan without shrinking cell text.
    public static func followingViewport(
        remoteGrid: TerminalGridSize,
        viewportSize: CGSize,
        metrics: CellMetrics
    ) -> FollowingViewport {
        let gridWidth = CGFloat(remoteGrid.columns) * metrics.cellWidth
        let gridHeight = CGFloat(remoteGrid.rows) * metrics.cellHeight
        let viewWidth = viewportSize.width.isFinite ? max(0, viewportSize.width) : gridWidth
        let viewHeight = viewportSize.height.isFinite ? max(0, viewportSize.height) : gridHeight
        return FollowingViewport(
            contentSize: CGSize(width: gridWidth, height: gridHeight),
            horizontalOverflow: max(0, gridWidth - viewWidth),
            verticalOverflow: max(0, gridHeight - viewHeight),
            trailingFillWidth: max(0, viewWidth - gridWidth),
            bottomFillHeight: max(0, viewHeight - gridHeight)
        )
    }
}
