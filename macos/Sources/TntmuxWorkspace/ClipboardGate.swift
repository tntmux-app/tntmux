import Foundation

/// Enforces ADR 0008 safety rules for remote OSC 52 clipboard writes on macOS.
///
/// Only accepts live writes originating from the currently focused pane of a visible, key-focused
/// window, bounded to 256 Ki characters. All accepted writes must be placed on `NSPasteboard`
/// alongside `org.nspasteboard.ConcealedType` so clipboard history tools do not record terminal
/// secrets.
public enum ClipboardGate {
    public static let maxCharacters: Int = 256 * 1024
    public static let concealedPasteboardType = "org.nspasteboard.ConcealedType"

    public static func shouldAcceptRemoteWrite(
        text: String,
        paneId: UInt64,
        focusedPaneId: UInt64?,
        windowIsVisible: Bool,
        windowIsKey: Bool
    ) -> Bool {
        guard windowIsVisible, windowIsKey else { return false }
        guard let focusedPaneId, paneId == focusedPaneId else { return false }
        guard !text.isEmpty, text.unicodeScalars.count <= maxCharacters else { return false }
        return true
    }
}
