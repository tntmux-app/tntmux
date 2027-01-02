import Foundation

/// Cursor blink state machine mirroring Android's `TerminalGlCursorBlink`.
///
/// A visible blinking cursor in the focused pane of the key window toggles every 500 ms for
/// 30 periods (15 seconds) after each snapshot, then holds solid so an idle terminal produces zero
/// timer wakeups or GPU frames.
public struct CursorBlinkStateMachine: Sendable, Equatable {
    public static let periodMillis: Int = 500
    public static let maxToggles: Int = 30

    /// Whether the cursor should be drawn in the current frame.
    public private(set) var shown: Bool = true

    /// Whether a blink timer should stay armed (`true` only while visible, blinking, and within
    /// the 15-second active window).
    public var running: Bool {
        visible && blinks && ticks < Self.maxToggles
    }

    private var visible: Bool = false
    private var blinks: Bool = false
    private var sequence: UInt64 = 0
    private var hasObserved: Bool = false
    private var ticks: Int = 0

    public init() {}

    /// Updates blink state after a snapshot or focus change.
    ///
    /// Returns `true` when the blink timer should restart from its first period.
    @discardableResult
    public mutating func observe(visible: Bool, blinks: Bool, sequence: UInt64) -> Bool {
        let key = blinks ? sequence : 0
        if hasObserved && visible == self.visible && blinks == self.blinks && key == self.sequence {
            return false
        }
        hasObserved = true
        self.visible = visible
        self.blinks = blinks
        self.sequence = key
        self.ticks = 0
        self.shown = visible
        return running
    }

    /// Advances one 500 ms blink period; holds solid once `maxToggles` is reached.
    public mutating func tick() {
        guard running else { return }
        ticks += 1
        shown = ticks < Self.maxToggles ? !shown : true
    }

    /// Resets observed state (for example, when a window hides or tears down its layer).
    public mutating func reset() {
        visible = false
        blinks = false
        sequence = 0
        hasObserved = false
        ticks = 0
        shown = true
    }
}
