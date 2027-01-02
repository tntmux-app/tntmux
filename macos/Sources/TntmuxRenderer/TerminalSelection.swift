import Foundation

/// Zero-based terminal grid cell coordinate.
public struct TerminalCellPoint: Sendable, Equatable, Comparable {
    public let row: Int
    public let col: Int

    public init(row: Int, col: Int) {
        self.row = row
        self.col = col
    }

    public static func < (lhs: TerminalCellPoint, rhs: TerminalCellPoint) -> Bool {
        if lhs.row != rhs.row {
            return lhs.row < rhs.row
        }
        return lhs.col < rhs.col
    }
}

/// Inclusive cell-range text selection inside one pane.
public struct TerminalSelectionRange: Sendable, Equatable {
    public let anchor: TerminalCellPoint
    public let focus: TerminalCellPoint

    public init(anchor: TerminalCellPoint, focus: TerminalCellPoint) {
        self.anchor = anchor
        self.focus = focus
    }

    /// Lower endpoint in reading order.
    public var start: TerminalCellPoint {
        min(anchor, focus)
    }

    /// Upper endpoint in reading order.
    public var end: TerminalCellPoint {
        max(anchor, focus)
    }

    /// Returns whether `(row, col)` falls inside the inclusive selection span.
    public func contains(row: Int, col: Int) -> Bool {
        let point = TerminalCellPoint(row: row, col: col)
        return point >= start && point <= end
    }

    /// Returns the inclusive column range `[firstCol, lastCol]` selected on `row`, if any.
    public func columnSpan(onRow row: Int, totalColumns: Int) -> ClosedRange<Int>? {
        guard totalColumns > 0 else { return nil }
        let s = start
        let e = end
        guard row >= s.row && row <= e.row else { return nil }
        let firstCol = row == s.row ? max(0, s.col) : 0
        let lastCol = row == e.row ? min(totalColumns - 1, e.col) : totalColumns - 1
        guard firstCol <= lastCol else { return nil }
        return firstCol...lastCol
    }
}
