import Foundation

/// Navigation directions for multi-pane focus shortcuts and prefix chords.
public enum PaneDirection: Sendable, Equatable {
    case up
    case down
    case left
    case right
}

/// High-level local or tmux control-mode command triggered by a tmux prefix chord.
public enum TmuxPrefixCommand: Sendable, Equatable {
    case splitBeside
    case splitBelow
    case zoomActivePane
    case killActivePane
    case nextPane
    case lastPane
    case focusDirection(PaneDirection)
    case swapPrevious
    case swapNext
    case promptRenameWindow
    case newWindow
    case enterScrollback
}

/// Result of feeding one encoded key payload through [`TmuxPrefixTable`].
public enum PrefixDispatchResult: Sendable, Equatable {
    /// Prefix key consumed; awaiting the next key to complete the chord.
    case armed
    /// Prefix canceled (for example via Escape) with nothing sent to remote tmux.
    case canceled
    /// Matched a native TNTmux tmux-control action.
    case command(TmuxPrefixCommand)
    /// Send raw bytes directly to the focused pane.
    case sendBytes(Data)
}

/// Stateful macOS tmux prefix chord handler (default prefix `Ctrl+B`, byte `0x02`).
///
/// Intercepts common pane/window management chords so TNTmux drives them via typed control-mode
/// RPCs instead of raw tmux client commands, while forwarding double-prefix (`Ctrl+B Ctrl+B`) and
/// unrecognized chords cleanly to the remote pane.
public struct TmuxPrefixTable: Sendable, Equatable {
    public var prefixByte: UInt8
    public private(set) var isArmed: Bool = false

    public init(prefixByte: UInt8 = 0x02) {
        self.prefixByte = prefixByte
    }

    public mutating func reset() {
        isArmed = false
    }

    /// Processes a single-byte or multi-byte input payload (and optional special `VTermKeyCode`).
    public mutating func handleInput(
        bytes: Data,
        specialKey: UInt32? = nil
    ) -> PrefixDispatchResult {
        if !isArmed {
            if bytes.count == 1 && bytes[0] == prefixByte {
                isArmed = true
                return .armed
            }
            return .sendBytes(bytes)
        }

        // Disarm after consuming the chord key.
        isArmed = false

        if let specialKey {
            switch specialKey {
            case VTermKeyCode.escape:
                return .canceled
            case VTermKeyCode.up:
                return .command(.focusDirection(.up))
            case VTermKeyCode.down:
                return .command(.focusDirection(.down))
            case VTermKeyCode.left:
                return .command(.focusDirection(.left))
            case VTermKeyCode.right:
                return .command(.focusDirection(.right))
            default:
                var combined = Data([prefixByte])
                combined.append(bytes)
                return .sendBytes(combined)
            }
        }

        if bytes.count == 1 {
            let b = bytes[0]
            if b == prefixByte {
                return .sendBytes(Data([prefixByte]))
            }
            switch b {
            case 0x1B: return .canceled
            case UInt8(ascii: "%"): return .command(.splitBeside)
            case UInt8(ascii: "\""): return .command(.splitBelow)
            case UInt8(ascii: "z"): return .command(.zoomActivePane)
            case UInt8(ascii: "x"): return .command(.killActivePane)
            case UInt8(ascii: "o"): return .command(.nextPane)
            case UInt8(ascii: ";"): return .command(.lastPane)
            case UInt8(ascii: "{"): return .command(.swapPrevious)
            case UInt8(ascii: "}"): return .command(.swapNext)
            case UInt8(ascii: ","): return .command(.promptRenameWindow)
            case UInt8(ascii: "c"): return .command(.newWindow)
            case UInt8(ascii: "["): return .command(.enterScrollback)
            default: break
            }
        }

        var combined = Data([prefixByte])
        combined.append(bytes)
        return .sendBytes(combined)
    }
}
