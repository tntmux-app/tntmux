import Foundation
import TntmuxFFI
import TntmuxModel

/// `libvterm` special key codes matching `VTermKey` in `vterm_keycodes.h`.
public enum VTermKeyCode {
    public static let none: UInt32 = 0
    public static let enter: UInt32 = 1
    public static let tab: UInt32 = 2
    public static let backspace: UInt32 = 3
    public static let escape: UInt32 = 4
    public static let up: UInt32 = 5
    public static let down: UInt32 = 6
    public static let left: UInt32 = 7
    public static let right: UInt32 = 8
    public static let insert: UInt32 = 9
    public static let delete: UInt32 = 10
    public static let home: UInt32 = 11
    public static let end: UInt32 = 12
    public static let pageUp: UInt32 = 13
    public static let pageDown: UInt32 = 14
    public static let function0: UInt32 = 256

    public static func function(_ n: Int) -> UInt32 {
        function0 + UInt32(max(1, min(24, n)))
    }
}

/// `libvterm` modifier bitmask matching `VTermModifier` in `vterm_keycodes.h`.
public struct VTermModifiers: OptionSet, Sendable, Equatable {
    public let rawValue: UInt32

    public init(rawValue: UInt32) {
        self.rawValue = rawValue
    }

    public static let shift = VTermModifiers(rawValue: 0x01)
    public static let alt = VTermModifiers(rawValue: 0x02)
    public static let ctrl = VTermModifiers(rawValue: 0x04)
}

/// AppKit-free representation of modifier keys held during a hardware key press.
public struct HardwareKeyModifiers: Sendable, Equatable {
    public var shift: Bool
    public var control: Bool
    public var leftOption: Bool
    public var rightOption: Bool
    public var command: Bool

    public init(
        shift: Bool = false,
        control: Bool = false,
        leftOption: Bool = false,
        rightOption: Bool = false,
        command: Bool = false
    ) {
        self.shift = shift
        self.control = control
        self.leftOption = leftOption
        self.rightOption = rightOption
        self.command = command
    }

    /// Returns whether Option should act as Meta (`ESC`-prefixed) for the configured per-side
    /// preferences.
    public func optionActsAsMeta(
        leftBehavior: OptionKeyBehavior,
        rightBehavior: OptionKeyBehavior
    ) -> Bool {
        (leftOption && leftBehavior == .meta) || (rightOption && rightBehavior == .meta)
    }
}

/// AppKit-free hardware key event translated by [`TerminalInputEncoder`].
public struct HardwareKeyEvent: Sendable, Equatable {
    /// macOS Carbon virtual key code (`NSEvent.keyCode`).
    public var keyCode: UInt16
    /// Unmodified characters (`NSEvent.charactersIgnoringModifiers`).
    public var charactersIgnoringModifiers: String
    /// Effective characters (`NSEvent.characters`).
    public var characters: String
    public var modifiers: HardwareKeyModifiers

    public init(
        keyCode: UInt16,
        charactersIgnoringModifiers: String = "",
        characters: String = "",
        modifiers: HardwareKeyModifiers = HardwareKeyModifiers()
    ) {
        self.keyCode = keyCode
        self.charactersIgnoringModifiers = charactersIgnoringModifiers
        self.characters = characters
        self.modifiers = modifiers
    }
}

/// Result of translating a hardware key event before IME text input.
public enum EncodedKeyAction: Sendable, Equatable {
    /// Reserved for macOS `Cmd` menu shortcuts; do not send to remote tmux.
    case passToAppMenu
    /// Hand to `NSTextInputClient` (`interpretKeyEvents`) for normal typing, dead keys, Option
    /// accented characters, and CJK IME composition.
    case passToTextInput
    /// Encode via `SessionHandle.paneEncodeKey(paneId:key:modifiers:)`.
    case vtermKey(key: UInt32, modifiers: UInt32)
    /// Encode via `SessionHandle.paneEncodeUnichar(paneId:codepoint:modifiers:)`.
    case vtermUnichar(codepoint: UInt32, modifiers: UInt32)
    /// Send raw bytes directly via `SessionHandle.sendBytes`.
    case rawBytes(Data)
}

/// Remote mouse event kinds for SGR/X10 protocol encoding.
public enum TerminalMouseEventKind: Sendable, Equatable {
    case press(button: Int)
    case release(button: Int)
    case drag(button: Int)
    case move
    case wheelUp
    case wheelDown
}

/// Translates macOS hardware key events and mouse interactions into `libvterm` / SGR / X10 inputs.
public enum TerminalInputEncoder {
    /// Translates a hardware key event given the user's per-side Option key preferences.
    public static func classify(
        _ event: HardwareKeyEvent,
        leftOption: OptionKeyBehavior,
        rightOption: OptionKeyBehavior
    ) -> EncodedKeyAction {
        if event.modifiers.command {
            return .passToAppMenu
        }

        let altMeta = event.modifiers.optionActsAsMeta(
            leftBehavior: leftOption,
            rightBehavior: rightOption
        )
        var vmods = VTermModifiers()
        if event.modifiers.shift { vmods.insert(.shift) }
        if altMeta { vmods.insert(.alt) }
        if event.modifiers.control { vmods.insert(.ctrl) }

        if let specialKey = specialVTermKey(forKeyCode: event.keyCode) {
            return .vtermKey(key: specialKey, modifiers: vmods.rawValue)
        }

        // Control chords (Ctrl+A..Z, Ctrl+Space, Ctrl+[\]^_, Ctrl+/).
        if event.modifiers.control {
            if let ctrlBytes = encodeControlKey(
                characters: event.charactersIgnoringModifiers,
                altMeta: altMeta
            ) {
                return .rawBytes(ctrlBytes)
            }
            if let scalar = event.charactersIgnoringModifiers.unicodeScalars.first {
                return .vtermUnichar(codepoint: scalar.value, modifiers: vmods.rawValue)
            }
        }

        // Option-as-Meta sends ESC + unmodified UTF-8 character (bypassing macOS Option dead keys).
        if altMeta {
            let base = event.charactersIgnoringModifiers
            if !base.isEmpty {
                var bytes = Data([0x1B])
                bytes.append(contentsOf: base.utf8)
                return .rawBytes(bytes)
            }
        }

        return .passToTextInput
    }

    /// Maps macOS virtual key codes for non-printable navigation/function keys to `VTermKey`.
    public static func specialVTermKey(forKeyCode keyCode: UInt16) -> UInt32? {
        switch keyCode {
        case 36, 76: return VTermKeyCode.enter
        case 48: return VTermKeyCode.tab
        case 51: return VTermKeyCode.backspace
        case 53: return VTermKeyCode.escape
        case 117: return VTermKeyCode.delete
        case 126: return VTermKeyCode.up
        case 125: return VTermKeyCode.down
        case 123: return VTermKeyCode.left
        case 124: return VTermKeyCode.right
        case 115: return VTermKeyCode.home
        case 119: return VTermKeyCode.end
        case 116: return VTermKeyCode.pageUp
        case 121: return VTermKeyCode.pageDown
        case 114: return VTermKeyCode.insert
        case 122: return VTermKeyCode.function(1)
        case 120: return VTermKeyCode.function(2)
        case 99: return VTermKeyCode.function(3)
        case 118: return VTermKeyCode.function(4)
        case 96: return VTermKeyCode.function(5)
        case 97: return VTermKeyCode.function(6)
        case 98: return VTermKeyCode.function(7)
        case 100: return VTermKeyCode.function(8)
        case 101: return VTermKeyCode.function(9)
        case 109: return VTermKeyCode.function(10)
        case 103: return VTermKeyCode.function(11)
        case 111: return VTermKeyCode.function(12)
        default: return nil
        }
    }

    /// Encodes a mouse event according to the pane's negotiated `MouseMode` (`SGR` or `X10`).
    ///
    /// Coordinates `col` and `row` are zero-based pane cell coordinates. Returns `nil` when the
    /// pane's active tracking level does not subscribe to this event kind.
    public static func encodeMouseEvent(
        _ kind: TerminalMouseEventKind,
        col: Int,
        row: Int,
        modifiers: HardwareKeyModifiers,
        tracking: VtMouseTracking,
        sgr: Bool
    ) -> Data? {
        switch tracking {
        case .none:
            return nil
        case .click:
            switch kind {
            case .drag, .move: return nil
            default: break
            }
        case .drag:
            if case .move = kind { return nil }
        case .move:
            break
        }

        let modBits =
            (modifiers.shift ? 4 : 0)
            | ((modifiers.leftOption || modifiers.rightOption) ? 8 : 0)
            | (modifiers.control ? 16 : 0)

        let cb: Int
        let isRelease: Bool
        switch kind {
        case .press(let button):
            cb = max(0, min(2, button)) | modBits
            isRelease = false
        case .release(let button):
            cb = (sgr ? max(0, min(2, button)) : 3) | modBits
            isRelease = true
        case .drag(let button):
            cb = (max(0, min(2, button)) + 32) | modBits
            isRelease = false
        case .move:
            cb = (3 + 32) | modBits
            isRelease = false
        case .wheelUp:
            cb = 64 | modBits
            isRelease = false
        case .wheelDown:
            cb = 65 | modBits
            isRelease = false
        }

        let col1 = max(1, col + 1)
        let row1 = max(1, row + 1)
        if sgr {
            let suffix = isRelease ? "m" : "M"
            let seq = "\u{1B}[<\(cb);\(col1);\(row1)\(suffix)"
            return Data(seq.utf8)
        }
        // Legacy X10 encoding caps coordinates at 223 (223 + 32 = 255).
        guard col1 <= 223, row1 <= 223 else { return nil }
        return Data([0x1B, 0x5B, 0x4D, UInt8(cb + 32), UInt8(col1 + 32), UInt8(row1 + 32)])
    }

    private static func encodeControlKey(characters: String, altMeta: Bool) -> Data? {
        guard let scalar = characters.unicodeScalars.first else { return nil }
        let value = scalar.value
        let ctrlByte: UInt8?
        switch value {
        case 0x40...0x5F:  // '@', 'A'..'Z', '[', '\', ']', '^', '_'
            ctrlByte = UInt8(value - 0x40)
        case 0x61...0x7A:  // 'a'..'z'
            ctrlByte = UInt8(value - 0x60)
        case 0x20:  // Space -> NUL
            ctrlByte = 0x00
        case 0x2F:  // '/' -> US (0x1F)
            ctrlByte = 0x1F
        case 0x3F:  // '?' -> DEL (0x7F)
            ctrlByte = 0x7F
        default:
            ctrlByte = nil
        }
        guard let byte = ctrlByte else { return nil }
        return altMeta ? Data([0x1B, byte]) : Data([byte])
    }
}
