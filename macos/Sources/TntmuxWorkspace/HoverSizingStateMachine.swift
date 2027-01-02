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
    case following
    case hoverDebounce(deadlineSeconds: Double)
    case pinnedByHover
    case pinnedByFocus
    case releaseGrace(deadlineSeconds: Double)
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
/// Uses an injectable monotonic timestamp (`now: Double`) with zero real sleeps or timers inside
/// so unit tests exercise every hover, hit-test, focus, occlusion, sleep, screen-lock, policy, and
/// override transition deterministically.
public struct HoverSizingStateMachine: Sendable, Equatable {
    public private(set) var state: HoverSizingState = .following
    public private(set) var policy: WindowSizingPolicy
    public private(set) var overrideMode: WindowSizingOverride
    public var hoverDebounceSeconds: Double
    public var releaseGraceSeconds: Double

    public private(set) var isVisible: Bool = true
    public private(set) var isKey: Bool = false
    public private(set) var isHovered: Bool = false
    public private(set) var isPinHeld: Bool = false

    public init(
        policy: WindowSizingPolicy = .hoverAndFocus,
        overrideMode: WindowSizingOverride = .followPolicy,
        hoverDebounceMillis: Int = 200,
        releaseGraceSeconds: Int = 10
    ) {
        self.policy = policy
        self.overrideMode = overrideMode
        self.hoverDebounceSeconds = max(0, Double(hoverDebounceMillis) / 1000.0)
        self.releaseGraceSeconds = max(0, Double(releaseGraceSeconds))
    }

    /// Processes `event` at monotonic timestamp `now` and returns ordered side-effect commands.
    public mutating func handle(_ event: HoverSizingEvent, now: Double) -> [HoverSizingCommand] {
        switch event {
        case .pointerEntered(let isTopMost, let isInteractionSuppressed):
            guard isVisible, isTopMost, !isInteractionSuppressed else {
                let wasHovered = isHovered
                isHovered = false
                return wasHovered ? evaluateHoverExited(now: now) : []
            }
            isHovered = true
            return evaluateHoverEntered(now: now)

        case .pointerExited:
            isHovered = false
            return evaluateHoverExited(now: now)

        case .occlusionExposed(let pointerInside, let isTopMost, let isInteractionSuppressed):
            isVisible = true
            if overrideMode == .fitToWindow || (overrideMode == .followPolicy && policy == .alwaysPinned) {
                isHovered = pointerInside && isTopMost && !isInteractionSuppressed
                return pinImmediately(as: isKey ? .pinnedByFocus : .pinnedByHover)
            }
            if pointerInside && isTopMost && !isInteractionSuppressed {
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
            return evaluateFocusLost(now: now)

        case .windowMinimized, .windowOccluded:
            isVisible = false
            isKey = false
            isHovered = false
            return releaseImmediately()

        case .displaySlept, .screenLocked, .systemWillSleep:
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

            case .releaseGrace(let deadline):
                guard now >= deadline else {
                    return [.scheduleTimer(delaySeconds: deadline - now)]
                }
                if shouldHoldPinNow {
                    state = isKey ? .pinnedByFocus : .pinnedByHover
                    return []
                }
                return releaseImmediately(cancelPendingTimer: false)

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
        case .releaseGrace:
            // Returning hover during grace cancels the release with zero tmux traffic.
            state = .pinnedByHover
            return [.cancelTimer]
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

    private mutating func evaluateHoverExited(now: Double) -> [HoverSizingCommand] {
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
            return enterReleaseGrace(now: now)
        case .pinnedByFocus, .releaseGrace, .following:
            return []
        }
    }

    private mutating func evaluateFocusLost(now: Double) -> [HoverSizingCommand] {
        switch state {
        case .pinnedByFocus:
            if shouldHoldPinNow {
                state = .pinnedByHover
                return []
            }
            return enterReleaseGrace(now: now)
        case .pinnedByHover, .hoverDebounce, .releaseGrace, .following:
            return []
        }
    }

    private mutating func reconcilePolicyAndOverride(now: Double) -> [HoverSizingCommand] {
        if overrideMode == .followWindowSize {
            return releaseImmediately()
        }
        if !isVisible {
            return releaseImmediately()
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
            case .releaseGrace:
                state = .pinnedByHover
                return [.cancelTimer]
            case .following, .hoverDebounce:
                return evaluateHoverEntered(now: now)
            }
        }
        // Neither key nor allowed hover holds the pin.
        switch state {
        case .hoverDebounce:
            state = .following
            return [.cancelTimer]
        case .pinnedByHover, .pinnedByFocus:
            return enterReleaseGrace(now: now)
        case .releaseGrace, .following:
            return []
        }
    }

    private mutating func pinImmediately(
        as target: HoverSizingState,
        cancelPendingTimer: Bool = true
    ) -> [HoverSizingCommand] {
        var commands: [HoverSizingCommand] = []
        if cancelPendingTimer {
            switch state {
            case .hoverDebounce, .releaseGrace:
                commands.append(.cancelTimer)
            default:
                break
            }
        }
        state = target
        if !isPinHeld {
            isPinHeld = true
            commands.append(.acquirePin)
        }
        return commands
    }

    private mutating func enterReleaseGrace(now: Double) -> [HoverSizingCommand] {
        guard isPinHeld else {
            state = .following
            return []
        }
        if releaseGraceSeconds <= 0 {
            return releaseImmediately()
        }
        state = .releaseGrace(deadlineSeconds: now + releaseGraceSeconds)
        return [.scheduleTimer(delaySeconds: releaseGraceSeconds)]
    }

    private mutating func releaseImmediately(cancelPendingTimer: Bool = true)
        -> [HoverSizingCommand]
    {
        var commands: [HoverSizingCommand] = []
        if cancelPendingTimer {
            switch state {
            case .hoverDebounce, .releaseGrace:
                commands.append(.cancelTimer)
            default:
                break
            }
        }
        state = .following
        if isPinHeld {
            isPinHeld = false
            commands.append(.releasePin)
        }
        return commands
    }
}
