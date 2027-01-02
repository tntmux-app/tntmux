import Foundation

/// Pure state machine driving TNTmux's 5-second occluded-window output pause grace and
/// system sleep/wake recovery (ADR 0007).
public struct OcclusionPauseStateMachine: Sendable, Equatable {
    public static let defaultPauseGraceSeconds: Double = 5.0

    public enum Phase: Sendable, Equatable {
        case streaming
        case pauseGrace(deadlineSeconds: Double)
        case pausedForOcclusion
        /// Core is asleep or completing `suspend()`; ignore early `.becameVisible` notifications
        /// until `systemDidWake` confirms the core is ready to reconnect.
        case suspendedForSleep
        /// Core has finished waking, but this window was occluded/minimized on wake; the next
        /// `.becameVisible` triggers reconnect.
        case awaitingVisibilityAfterWake
    }

    public enum Event: Sendable, Equatable {
        case becameVisible
        case becameOccluded
        case timerFired
        case systemWillSleep
        case systemDidWake(isVisible: Bool)
    }

    public enum Command: Sendable, Equatable {
        case schedulePauseTimer(delaySeconds: Double)
        case cancelPauseTimer
        case pauseOutput
        case resumeOutput
        case reconnectAfterWake
    }

    public private(set) var phase: Phase = .streaming
    public let pauseGraceSeconds: Double

    public init(pauseGraceSeconds: Double = OcclusionPauseStateMachine.defaultPauseGraceSeconds) {
        self.pauseGraceSeconds = max(0, pauseGraceSeconds)
    }

    public mutating func handle(_ event: Event, now: Double) -> [Command] {
        switch event {
        case .becameOccluded:
            switch phase {
            case .streaming:
                if pauseGraceSeconds <= 0 {
                    phase = .pausedForOcclusion
                    return [.pauseOutput]
                }
                phase = .pauseGrace(deadlineSeconds: now + pauseGraceSeconds)
                return [.schedulePauseTimer(delaySeconds: pauseGraceSeconds)]
            case .pauseGrace, .pausedForOcclusion, .suspendedForSleep, .awaitingVisibilityAfterWake:
                return []
            }

        case .becameVisible:
            switch phase {
            case .streaming, .suspendedForSleep:
                return []
            case .pauseGrace:
                phase = .streaming
                return [.cancelPauseTimer]
            case .pausedForOcclusion:
                phase = .streaming
                return [.resumeOutput]
            case .awaitingVisibilityAfterWake:
                phase = .streaming
                return [.reconnectAfterWake]
            }

        case .timerFired:
            guard case .pauseGrace(let deadline) = phase else { return [] }
            guard now >= deadline else {
                return [.schedulePauseTimer(delaySeconds: deadline - now)]
            }
            phase = .pausedForOcclusion
            return [.pauseOutput]

        case .systemWillSleep:
            let hadTimer: Bool
            if case .pauseGrace = phase { hadTimer = true } else { hadTimer = false }
            phase = .suspendedForSleep
            return hadTimer ? [.cancelPauseTimer] : []

        case .systemDidWake(let isVisible):
            guard phase == .suspendedForSleep else { return [] }
            if isVisible {
                phase = .streaming
                return [.reconnectAfterWake]
            } else {
                phase = .awaitingVisibilityAfterWake
                return []
            }
        }
    }
}
