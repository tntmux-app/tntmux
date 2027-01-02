import CoreGraphics
import Foundation
import TntmuxFFI

/// Point-space geometry of one visible tmux pane inside a standalone macOS window.
public struct PlacedPaneGeometry: Sendable, Equatable {
    public let paneId: UInt64
    public let frame: CGRect
    public let columns: Int
    public let rows: Int
    public let cellX: Int
    public let cellY: Int
}

/// Point-space geometry of one draggable tmux pane divider.
public struct PlacedDividerGeometry: Sendable, Equatable {
    public let divider: PaneDivider
    public let visualRect: CGRect
}

/// Pure AppKit-free pane layout, hit-testing, divider drag displacement, and directional focus math.
public enum PaneLayoutGeometry {
    /// Computes point-space rectangles for all visible panes in `window` at native `cellSize`.
    public static func placedPanes(
        in window: VtWindowLayout,
        cellSize: CGSize
    ) -> [PlacedPaneGeometry] {
        let cellW = max(1, cellSize.width)
        let cellH = max(1, cellSize.height)
        return window.panes.filter(\.visible).map { pane in
            let frame = CGRect(
                x: CGFloat(pane.x) * cellW,
                y: CGFloat(pane.y) * cellH,
                width: CGFloat(pane.width) * cellW,
                height: CGFloat(pane.height) * cellH
            )
            return PlacedPaneGeometry(
                paneId: pane.id,
                frame: frame,
                columns: Int(pane.width),
                rows: Int(pane.height),
                cellX: Int(pane.x),
                cellY: Int(pane.y)
            )
        }
    }

    /// Computes point-space divider bar rectangles for `window.dividers` at native `cellSize`.
    public static func placedDividers(
        in window: VtWindowLayout,
        cellSize: CGSize
    ) -> [PlacedDividerGeometry] {
        let cellW = max(1, cellSize.width)
        let cellH = max(1, cellSize.height)
        return window.dividers.map { divider in
            let rect: CGRect
            if divider.vertical {
                // Vertical separator occupies 1 column (`divider.x`) across `divider.length` rows.
                let barW = max(1.0, min(cellW, 2.0))
                let centerX = (CGFloat(divider.x) + 0.5) * cellW - barW * 0.5
                rect = CGRect(
                    x: centerX,
                    y: CGFloat(divider.y) * cellH,
                    width: barW,
                    height: CGFloat(divider.length) * cellH
                )
            } else {
                // Horizontal separator occupies 1 row (`divider.y`) across `divider.length` cols.
                let barH = max(1.0, min(cellH, 2.0))
                let centerY = (CGFloat(divider.y) + 0.5) * cellH - barH * 0.5
                rect = CGRect(
                    x: CGFloat(divider.x) * cellW,
                    y: centerY,
                    width: CGFloat(divider.length) * cellW,
                    height: barH
                )
            }
            return PlacedDividerGeometry(divider: divider, visualRect: rect)
        }
    }

    /// Hit-tests `viewportPoint` (top-left origin) against visible panes, accounting for
    /// `scrollOffset`, and returns `(paneId, row, col)` clamped to the pane's cell grid.
    public static func hitTestPane(
        at viewportPoint: CGPoint,
        in window: VtWindowLayout,
        cellSize: CGSize,
        scrollOffset: CGPoint = .zero
    ) -> (paneId: UInt64, row: Int, col: Int)? {
        let contentPoint = CGPoint(
            x: viewportPoint.x + scrollOffset.x,
            y: viewportPoint.y + scrollOffset.y
        )
        let cellW = max(1, cellSize.width)
        let cellH = max(1, cellSize.height)
        for pane in placedPanes(in: window, cellSize: cellSize) {
            if pane.frame.contains(contentPoint) {
                let rawCol = Int(floor((contentPoint.x - pane.frame.minX) / cellW))
                let rawRow = Int(floor((contentPoint.y - pane.frame.minY) / cellH))
                let col = max(0, min(max(0, pane.columns - 1), rawCol))
                let row = max(0, min(max(0, pane.rows - 1), rawRow))
                return (pane.paneId, row, col)
            }
        }
        return nil
    }

    /// Hit-tests `viewportPoint` against draggable dividers expanded by `hitSlop` points.
    public static func hitTestDivider(
        at viewportPoint: CGPoint,
        in window: VtWindowLayout,
        cellSize: CGSize,
        scrollOffset: CGPoint = .zero,
        hitSlop: CGFloat = 5.0
    ) -> PaneDivider? {
        let contentPoint = CGPoint(
            x: viewportPoint.x + scrollOffset.x,
            y: viewportPoint.y + scrollOffset.y
        )
        for item in placedDividers(in: window, cellSize: cellSize) where item.divider.available {
            let expanded = item.visualRect.insetBy(dx: -hitSlop, dy: -hitSlop)
            if expanded.contains(contentPoint) {
                return item.divider
            }
        }
        return nil
    }

    /// Converts a drag delta in points into an exact tmux `resize_divider` cell displacement.
    ///
    /// Returns `0` until the pointer crosses at least one full cell step along the divider's axis,
    /// and clamps large displacements to `±65535` (matching `InvalidArgumentReason.invalidDisplacement`).
    public static func dividerDisplacementCells(
        for divider: PaneDivider,
        dragDelta: CGPoint,
        cellSize: CGSize
    ) -> Int32 {
        let step = divider.vertical ? max(1, cellSize.width) : max(1, cellSize.height)
        let axisDelta = divider.vertical ? dragDelta.x : dragDelta.y
        let rawCells = Int(trunc(axisDelta / step))
        let clamped = max(-65_535, min(65_535, rawCells))
        return Int32(clamped)
    }

    /// Finds the nearest visible neighbor pane in `direction` from `currentPaneId`.
    public static func neighborPane(
        from currentPaneId: UInt64,
        direction: PaneDirection,
        in window: VtWindowLayout
    ) -> UInt64? {
        let visible = window.panes.filter(\.visible)
        guard let current = visible.first(where: { $0.id == currentPaneId }) else {
            return visible.first?.id
        }
        let curCenterX = Double(current.x) + Double(current.width) * 0.5
        let curCenterY = Double(current.y) + Double(current.height) * 0.5

        var bestId: UInt64?
        var bestScore = Double.infinity

        for candidate in visible where candidate.id != current.id {
            let candCenterX = Double(candidate.x) + Double(candidate.width) * 0.5
            let candCenterY = Double(candidate.y) + Double(candidate.height) * 0.5
            let dx = candCenterX - curCenterX
            let dy = candCenterY - curCenterY

            let matchesDirection: Bool
            let primaryDist: Double
            let orthogonalDist: Double
            switch direction {
            case .left:
                matchesDirection = candidate.x + candidate.width <= current.x
                primaryDist = abs(dx)
                orthogonalDist = abs(dy)
            case .right:
                matchesDirection = candidate.x >= current.x + current.width
                primaryDist = abs(dx)
                orthogonalDist = abs(dy)
            case .up:
                matchesDirection = candidate.y + candidate.height <= current.y
                primaryDist = abs(dy)
                orthogonalDist = abs(dx)
            case .down:
                matchesDirection = candidate.y >= current.y + current.height
                primaryDist = abs(dy)
                orthogonalDist = abs(dx)
            }
            guard matchesDirection else { continue }
            let score = primaryDist + orthogonalDist * 2.0
            if score < bestScore {
                bestScore = score
                bestId = candidate.id
            }
        }
        return bestId
    }
}
