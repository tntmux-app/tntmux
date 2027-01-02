import AppKit
import Foundation

/// Thread-safe holder removing NotificationCenter observers cleanly from `stop()` or `deinit`
/// without violating Swift 6 `@MainActor` isolation rules in `nonisolated deinit`.
private final class ObserverBag: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [(center: NotificationCenter, token: NSObjectProtocol)] = []

    func add(center: NotificationCenter, token: NSObjectProtocol) {
        lock.withLock {
            entries.append((center, token))
        }
    }

    func removeAll() {
        let removed = lock.withLock { () -> [(center: NotificationCenter, token: NSObjectProtocol)] in
            let current = entries
            entries.removeAll()
            return current
        }
        for entry in removed {
            entry.center.removeObserver(entry.token)
        }
    }

    deinit {
        removeAll()
    }
}

/// Observes macOS display sleep, screen lock, and system sleep/wake notifications so TNTmux
/// yields active sizing on display sleep/screen lock, releases pins and suspends SSH connections
/// on system sleep, and reconnects visible windows quickly after wake (ADR 0007, ADR 0010).
@MainActor
final class PowerAndOcclusionMonitor {
    struct Handlers {
        let onDisplaySlept: @MainActor () -> Void
        let onScreenLocked: @MainActor () -> Void
        let onSystemWillSleep: @MainActor () -> Void
        let onSystemDidWake: @MainActor () -> Void
    }

    private let handlers: Handlers
    private let observerBag = ObserverBag()

    init(handlers: Handlers) {
        self.handlers = handlers
        installObservers()
    }

    func stop() {
        observerBag.removeAll()
    }

    private func installObservers() {
        let wsCenter = NSWorkspace.shared.notificationCenter
        observerBag.add(
            center: wsCenter,
            token: wsCenter.addObserver(
                forName: NSWorkspace.screensDidSleepNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    self?.handlers.onDisplaySlept()
                }
            }
        )
        observerBag.add(
            center: wsCenter,
            token: wsCenter.addObserver(
                forName: NSWorkspace.willSleepNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    self?.handlers.onSystemWillSleep()
                }
            }
        )
        observerBag.add(
            center: wsCenter,
            token: wsCenter.addObserver(
                forName: NSWorkspace.didWakeNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    self?.handlers.onSystemDidWake()
                }
            }
        )

        let distCenter = DistributedNotificationCenter.default()
        observerBag.add(
            center: distCenter,
            token: distCenter.addObserver(
                forName: Notification.Name("com.apple.screenIsLocked"),
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    self?.handlers.onScreenLocked()
                }
            }
        )
    }
}
