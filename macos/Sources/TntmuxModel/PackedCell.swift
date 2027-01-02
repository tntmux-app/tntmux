import Foundation
import TntmuxFFI

/// Bit flags matching `tntmux_vt::vterm_sys::FLAG_*` (`c/vterm_shim.h`).
public struct CellFlags: OptionSet, Sendable, Equatable {
    public let rawValue: UInt32

    public init(rawValue: UInt32) {
        self.rawValue = rawValue
    }

    public static let bold = CellFlags(rawValue: 1 << 0)
    public static let italic = CellFlags(rawValue: 1 << 3)
    public static let blink = CellFlags(rawValue: 1 << 4)
    public static let reverse = CellFlags(rawValue: 1 << 5)
    public static let conceal = CellFlags(rawValue: 1 << 6)
    public static let strike = CellFlags(rawValue: 1 << 7)
    public static let doubleWidthLine = CellFlags(rawValue: 1 << 12)
    public static let small = CellFlags(rawValue: 1 << 15)
    public static let defaultFg = CellFlags(rawValue: 1 << 18)
    public static let defaultBg = CellFlags(rawValue: 1 << 19)

    /// 2-bit underline style (`0` none, `1` single, `2` double, `3` curly).
    public var underlineStyle: UInt8 {
        UInt8((rawValue >> 1) & 0x3)
    }
}

/// One decoded terminal cell unpacked from Rust's fixed-stride little-endian `cellsPacked` row.
public struct PackedCell: Sendable, Equatable {
    /// Expected fixed byte stride reported by Rust (`vtCellStride()`, 80 bytes).
    public static let stride: Int = Int(vtCellStride())
    /// Maximum zero-terminated UTF-32 codepoints per cell (`VTERM_MAX_CHARS_PER_CELL = 16`).
    public static let maxCodepoints: Int = 16

    public let text: String
    public let fgRGB: UInt32
    public let bgRGB: UInt32
    public let flags: CellFlags
    /// Display column width (`0` trailing half of wide glyph, `1` narrow, `2` wide).
    public let width: UInt8

    public init(
        text: String,
        fgRGB: UInt32,
        bgRGB: UInt32,
        flags: CellFlags,
        width: UInt8
    ) {
        self.text = text
        self.fgRGB = fgRGB
        self.bgRGB = bgRGB
        self.flags = flags
        self.width = width
    }

    /// Decodes every complete cell in `bytes` without throwing on truncated trailing bytes.
    public static func decodeRow(_ bytes: Data) -> [PackedCell] {
        let cellStride = Self.stride
        guard cellStride >= 80, bytes.count >= cellStride else {
            return []
        }
        let count = bytes.count / cellStride
        var cells: [PackedCell] = []
        cells.reserveCapacity(count)

        bytes.withUnsafeBytes { raw in
            for idx in 0..<count {
                let base = idx * cellStride
                var scalars = String.UnicodeScalarView()
                for cpIdx in 0..<Self.maxCodepoints {
                    let cp = readUInt32LE(raw, offset: base + cpIdx * 4)
                    if cp == 0 {
                        break
                    }
                    if let scalar = UnicodeScalar(cp) {
                        scalars.append(scalar)
                    }
                }
                let fg = readUInt32LE(raw, offset: base + 64)
                let bg = readUInt32LE(raw, offset: base + 68)
                let flagsRaw = readUInt32LE(raw, offset: base + 72)
                let width = raw[base + 76]
                cells.append(
                    PackedCell(
                        text: String(scalars),
                        fgRGB: fg,
                        bgRGB: bg,
                        flags: CellFlags(rawValue: flagsRaw),
                        width: width
                    )
                )
            }
        }
        return cells
    }

    private static func readUInt32LE(_ buffer: UnsafeRawBufferPointer, offset: Int) -> UInt32 {
        UInt32(buffer[offset])
            | (UInt32(buffer[offset + 1]) << 8)
            | (UInt32(buffer[offset + 2]) << 16)
            | (UInt32(buffer[offset + 3]) << 24)
    }
}
