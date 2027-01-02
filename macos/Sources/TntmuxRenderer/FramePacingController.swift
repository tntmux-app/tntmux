import Foundation

/// Pure demand-driven frame pacing scheduler for macOS terminal windows.
///
/// Guarantees zero frame draws while idle or occluded, immediate draws during active interaction or
/// when a window is key/hovered, and an optional 30 fps output cap for unfocused visible windows.
public struct FramePacingController: Sendable, Equatable {
    public enum RenderDecision: Sendable, Equatable {
        /// No dirty content or window is occluded; do not schedule a GPU pass.
        case idle
        /// Render immediately on the next coalesced runloop turn.
        case renderNow
        /// Defer rendering by `delaySeconds` to honor the unfocused output-rate cap.
        case deferRender(delaySeconds: Double)
    }

    public static let unfocusedCapIntervalSeconds: Double = 1.0 / 30.0

    public var isVisible: Bool
    public var isKeyOrHovered: Bool
    public var capUnfocusedOutputTo30Fps: Bool

    public private(set) var needsRender: Bool = false
    public private(set) var lastRenderTimestamp: Double?
    public private(set) var renderedFrameCount: Int = 0

    public init(
        isVisible: Bool = true,
        isKeyOrHovered: Bool = true,
        capUnfocusedOutputTo30Fps: Bool = true
    ) {
        self.isVisible = isVisible
        self.isKeyOrHovered = isKeyOrHovered
        self.capUnfocusedOutputTo30Fps = capUnfocusedOutputTo30Fps
    }

    /// Marks the surface dirty and returns whether to render now, defer, or stay idle.
    public mutating func markNeedsRender(now: Double, interactive: Bool = false) -> RenderDecision {
        needsRender = true
        return evaluate(now: now, interactive: interactive)
    }

    /// Evaluates the current pending state without adding new dirtiness.
    public func evaluate(now: Double, interactive: Bool = false) -> RenderDecision {
        guard isVisible, needsRender else {
            return .idle
        }
        if interactive || isKeyOrHovered || !capUnfocusedOutputTo30Fps {
            return .renderNow
        }
        guard let last = lastRenderTimestamp else {
            return .renderNow
        }
        let elapsed = max(0, now - last)
        if elapsed >= Self.unfocusedCapIntervalSeconds {
            return .renderNow
        }
        return .deferRender(delaySeconds: Self.unfocusedCapIntervalSeconds - elapsed)
    }

    /// Records that a Metal frame was actually encoded and presented at `now`.
    public mutating func didRender(at now: Double) {
        needsRender = false
        lastRenderTimestamp = now
        renderedFrameCount += 1
    }
}
