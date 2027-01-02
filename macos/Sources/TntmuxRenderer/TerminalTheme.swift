import Foundation
import simd
import TntmuxModel

/// Color theme for terminal panes, cursor, selection, and pane chrome.
public struct TerminalTheme: Sendable, Equatable {
    public var background: SIMD4<Float>
    public var foreground: SIMD4<Float>
    public var cursorColor: SIMD4<Float>
    public var selectionColor: SIMD4<Float>
    public var dividerColor: SIMD4<Float>
    public var activePaneBorderColor: SIMD4<Float>
    public var linkUnderlineColor: SIMD4<Float>

    public init(
        background: SIMD4<Float> = TerminalTheme.rgba(rgb: TerminalPalette.defaultBackgroundRGB),
        foreground: SIMD4<Float> = TerminalTheme.rgba(rgb: TerminalPalette.defaultForegroundRGB),
        cursorColor: SIMD4<Float> = TerminalTheme.rgba(rgb: 0x6CB4FF),
        selectionColor: SIMD4<Float> = SIMD4<Float>(0.24, 0.45, 0.78, 0.42),
        dividerColor: SIMD4<Float> = TerminalTheme.rgba(rgb: 0x2B2F3A),
        activePaneBorderColor: SIMD4<Float> = TerminalTheme.rgba(rgb: 0x4D8DFF),
        linkUnderlineColor: SIMD4<Float> = TerminalTheme.rgba(rgb: 0x6CB4FF)
    ) {
        self.background = background
        self.foreground = foreground
        self.cursorColor = cursorColor
        self.selectionColor = selectionColor
        self.dividerColor = dividerColor
        self.activePaneBorderColor = activePaneBorderColor
        self.linkUnderlineColor = linkUnderlineColor
    }

    /// Default dark terminal palette shared across macOS windows regardless of system light/dark
    /// chrome appearance.
    public static let `default` = TerminalTheme()

    /// Converts a packed `0x00RRGGBB` color to normalized RGBA floats.
    public static func rgba(rgb: UInt32, alpha: Float = 1.0) -> SIMD4<Float> {
        let r = Float((rgb >> 16) & 0xFF) / 255.0
        let g = Float((rgb >> 8) & 0xFF) / 255.0
        let b = Float(rgb & 0xFF) / 255.0
        return SIMD4<Float>(r, g, b, alpha)
    }

    /// Resolves effective foreground and background RGBA colors for one terminal cell.
    ///
    /// Applies `FLAG_DEFAULT_FG`, `FLAG_DEFAULT_BG`, per-cell `FLAG_REVERSE`, screen-wide
    /// `reverseVideo` (XOR with per-cell reverse), and `FLAG_CONCEAL`.
    public func resolveColors(
        for cell: PackedCell,
        reverseVideo: Bool
    ) -> (fg: SIMD4<Float>, bg: SIMD4<Float>, isDefaultBackground: Bool) {
        var fg =
            cell.flags.contains(.defaultFg)
            ? foreground
            : Self.rgba(rgb: cell.fgRGB)
        var bg =
            cell.flags.contains(.defaultBg)
            ? background
            : Self.rgba(rgb: cell.bgRGB)

        let effectiveReverse = cell.flags.contains(.reverse) != reverseVideo
        if effectiveReverse {
            swap(&fg, &bg)
        }
        if cell.flags.contains(.conceal) {
            fg = bg
        }
        let isDefaultBg =
            !effectiveReverse && cell.flags.contains(.defaultBg)
        return (fg, bg, isDefaultBg)
    }
}
