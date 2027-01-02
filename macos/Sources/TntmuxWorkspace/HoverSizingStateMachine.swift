import Foundation
import TntmuxModel

/// Per-window sizing override exposed in the View menu (ADR 0010).
public enum WindowSizingOverride: String, Sendable, Equatable, Codable, CaseIterable {
    /// Follow the global [`WindowSizingPolicy`] setting.
    case followPolicy
    /// Keep tmux resized to this window while visible.
    case fitToWindow
    /// Never claim size; passively follow tmux's current size (`claim_window` on edits).
    case followWindowSize
}

/// Active state of [`HoverSizingStateMachine`] (ADR 0010).
public enum HoverSizingState: Sendable, Equatable {
    /// Passively showing tmux's current size without releasing any previously set size or
    /// blocking another session from resizing the window.
    case following
    case hoverDebounce(deadlineSeconds: Double)
    case pinnedByHover
    case pinnedByFocus
}

/// Inputs driving [`HoverSizingStateMachine`].
public enum HoverSizingEvent: Sendable, Equatable {
    case pointerEntered(isTopMost: Bool, isInteractionSuppressed: Bool)
    case pointerExited
    case occlusionExposed(pointerInside: Bool, isTopMost: Bool, isInteractionSuppressed: Bool)
    case windowBecameKey
    case windowResignedKey
    case windowMinimized
    case windowOccluded
    case displaySlept
    case screenLocked
    case systemWillSleep
    case systemDidWake(isVisible: Bool, isKey: Bool)
    case windowClosed
    case appWillTerminate
    case policyChanged(WindowSizingPolicy)
    case overrideChanged(WindowSizingOverride)
    case timerFired
}

/// Side effects emitted by [`HoverSizingStateMachine`] for the window controller to execute.
public enum HoverSizingCommand: Sendable, Equatable {
    case acquirePin
    case releasePin
    case scheduleTimer(delaySeconds: Double)
    case cancelTimer
}

/// Pure, deterministic ADR 0010 hover-and-focus window sizing state machine.
///
/// Hovering or focusing a window resizes tmux to fit the window. Leaving hover, resigning key,
/// minimizing, occluding, display sleep, or screen lock yields active sizing without sending
/// `window-size latest`, so the window keeps its size when no other session is active while
/// allowing another session to resize it and reclaiming on the next hover or focus. Explicit
/// **Follow window size**, system sleep, window close, and app quit release back to
/// `window-size latest`.
public struct HoverSizingStateMachine: Sendable, Equatable {
    public private(set) var state: HoverSizingState = .following
    public private(set) var policy: WindowSizingPolicy
    public private(set) var overrideMode: WindowSizingOverride
    public var hoverDebounceSeconds: Double

    public private(set) var isVisible: Bool = true
    public private(set) var isKey: Bool = false
    public private(set) var isHovered: Bool = false
    /// Whether this window is currently actively driving tmux size (hovered, key, or always-pinned).
    public private(set) var isPinHeld: Bool = false
    /// Whether this window has claimed remote tmux size and has not yet released it with
    /// `window-size latest`.
    public private(set) var hasClaimedRemoteSize: Bool = false

    public init(
        policy: WindowSizingPolicy = .hoverAndFocus,
        overrideMode: WindowSizingOverride = .followPolicy,
        hoverDebounceMillis: Int = 200
    ) {
        self.policy = policy
        self.overrideMode = overrideMode
        self.hoverDebounceSeconds = max(0, Double(hoverDebounceMillis) / 1000.0)
    }

    /// Processes `event` at monotonic timestamp `now` and returns ordered side-effect commands.
    public mutating func handle(_ event: HoverSizingEvent, now: Double) -> [HoverSizingCommand] {
        switch event {
        case .pointerEntered(let isTopMost, let isInteractionSuppressed):
            guard isVisible, isTopMost, !isInteractionSuppressed else {
                let wasHovered = isHovered
                isHovered = false
                return wasHovered ? evaluateHoverExited() : []
            }
            isHovered = true
            return evaluateHoverEntered(now: now)

        case .pointerExited:
            isHovered = false
            return evaluateHoverExited()

        case .occlusionExposed(let pointerInside, let isTopMost, let isInteractionSuppressed):
            isVisible = true
            let validHover = pointerInside && isTopMost && !isInteractionSuppressed
            if overrideMode != .followWindowSize && (shouldAlwaysPinWhileVisible || isKey) {
                isHovered = validHover
                return pinImmediately(as: isKey ? .pinnedByFocus : .pinnedByHover)
            }
            if validHover {
                isHovered = true
                return evaluateHoverEntered(now: now)
            }
            isHovered = false
            return []

        case .windowBecameKey:
            isVisible = true
            isKey = true
            guard overrideMode != .followWindowSize else { return [] }
            return pinImmediately(as: .pinnedByFocus)

        case .windowResignedKey:
            isKey = false
            return evaluateFocusLost()

        case .windowMinimized, .windowOccluded:
            isVisible = false
            isKey = false
            isHovered = false
            return yieldWithoutReleasing()

        case .displaySlept, .screenLocked:
            isKey = false
            isHovered = false
            return yieldWithoutReleasing()

        case .systemWillSleep:
            isKey = false
            isHovered = false
            return releaseImmediately()

        case .systemDidWake(let visible, let key):
            isVisible = visible
            isKey = key
            isHovered = false
            guard visible, overrideMode != .followWindowSize else { return [] }
            if key || overrideMode == .fitToWindow
                || (overrideMode == .followPolicy && policy == .alwaysPinned)
            {
                return pinImmediately(as: key ? .pinnedByFocus : .pinnedByHover)
            }
            return []

        case .windowClosed, .appWillTerminate:
            isVisible = false
            isKey = false
            isHovered = false
            return releaseImmediately()

        case .policyChanged(let newPolicy):
            policy = newPolicy
            return reconcilePolicyAndOverride(now: now)

        case .overrideChanged(let newOverride):
            overrideMode = newOverride
            return reconcilePolicyAndOverride(now: now)

        case .timerFired:
            switch state {
            case .hoverDebounce(let deadline):
                guard now >= deadline else {
                    return [.scheduleTimer(delaySeconds: deadline - now)]
                }
                guard isVisible, isHovered, allowsBackgroundHover else {
                    state = .following
                    return []
                }
                return pinImmediately(as: .pinnedByHover, cancelPendingTimer: false)

            case .following, .pinnedByHover, .pinnedByFocus:
                return []
            }
        }
    }

    private var allowsBackgroundHover: Bool {
        switch overrideMode {
        case .followWindowSize:
            return false
        case .fitToWindow:
            return true
        case .followPolicy:
            return policy == .hoverAndFocus || policy == .alwaysPinned
        }
    }

    private var shouldAlwaysPinWhileVisible: Bool {
        switch overrideMode {
        case .fitToWindow:
            return true
        case .followWindowSize:
            return false
        case .followPolicy:
            return policy == .alwaysPinned
        }
    }

    private var shouldHoldPinNow: Bool {
        guard isVisible, overrideMode != .followWindowSize else { return false }
        if shouldAlwaysPinWhileVisible { return true }
        if isKey { return true }
        if isHovered && allowsBackgroundHover { return true }
        return false
    }

    private mutating func evaluateHoverEntered(now: Double) -> [HoverSizingCommand] {
        guard isVisible, allowsBackgroundHover else { return [] }
        switch state {
        case .pinnedByFocus, .pinnedByHover:
            return []
        case .hoverDebounce:
            return []
        case .following:
            if hoverDebounceSeconds <= 0 || shouldAlwaysPinWhileVisible {
                return pinImmediately(as: .pinnedByHover)
            }
            state = .hoverDebounce(deadlineSeconds: now + hoverDebounceSeconds)
            return [.scheduleTimer(delaySeconds: hoverDebounceSeconds)]
        }
    }

    private mutating func evaluateHoverExited() -> [HoverSizingCommand] {
        switch state {
        case .hoverDebounce:
            // Sweeping pointer away before debounce cancels locally with zero tmux traffic.
            state = .following
            return [.cancelTimer]
        case .pinnedByHover:
            if shouldHoldPinNow {
                if isKey { state = .pinnedByFocus }
                return []
            }
            return yieldWithoutReleasing()
        case .pinnedByFocus, .following:
            return []
        }
    }

    private mutating func evaluateFocusLost() -> [HoverSizingCommand] {
        switch state {
        case .pinnedByFocus:
            if shouldHoldPinNow {
                state = .pinnedByHover
                return []
            }
            return yieldWithoutReleasing()
        case .pinnedByHover, .hoverDebounce, .following:
            return []
        }
    }

    private mutating func reconcilePolicyAndOverride(now: Double) -> [HoverSizingCommand] {
        if overrideMode == .followWindowSize {
            return releaseImmediately()
        }
        if !isVisible {
            return yieldWithoutReleasing()
        }
        if shouldAlwaysPinWhileVisible {
            return pinImmediately(as: isKey ? .pinnedByFocus : .pinnedByHover)
        }
        if isKey {
            return pinImmediately(as: .pinnedByFocus)
        }
        if isHovered && allowsBackgroundHover {
            switch state {
            case .pinnedByHover, .pinnedByFocus:
                return []
            case .following, .hoverDebounce:
                return evaluateHoverEntered(now: now)
            }
        }
        // Neither key nor allowed hover holds active sizing; yield without releasing tmux's size.
        return yieldWithoutReleasing()
    }

    private mutating func pinImmediately(
        as target: HoverSizingState,
        cancelPendingTimer: Bool = true
    ) -> [HoverSizingCommand] {
        var commands: [HoverSizingCommand] = []
        if cancelPendingTimer, case .hoverDebounce = state {
            commands.append(.cancelTimer)
        }
        state = target
        if !isPinHeld {
            isPinHeld = true
            hasClaimedRemoteSize = true
            commands.append(.acquirePin)
        }
        return commands
    }

    private mutating func yieldWithoutReleasing() -> [HoverSizingCommand] {
        let cancel: [HoverSizingCommand]
        if case .hoverDebounce = state {
            cancel = [.cancelTimer]
        } else {
            cancel = []
        }
        state = .following
        isPinHeld = false
        return cancel
    }

    private mutating func releaseImmediately(cancelPendingTimer: Bool = true)
        -> [HoverSizingCommand]
    {
        var commands: [HoverSizingCommand] = []
        if cancelPendingTimer, case .hoverDebounce = state {
            commands.append(.cancelTimer)
        }
        state = .following
        isPinHeld = false
        if hasClaimedRemoteSize {
            hasClaimedRemoteSize = false
            commands.append(.releasePin)
        }
        return commands
    }
}
