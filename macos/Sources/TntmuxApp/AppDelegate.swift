import AppKit
import SwiftUI
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var flavor: BundleFlavor = .dev
    private var coreService: DesktopCoreService?
    private var coreErrorMessage: String?
    private var mainWindow: NSWindow?

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Standalone windows per tmux window; never merge windows into native macOS tabs.
        NSWindow.allowsAutomaticWindowTabbing = false

        flavor = BundleFlavor.from(bundleIdentifier: Bundle.main.bundleIdentifier)
        installMainMenu()

        let paths = AppPaths.standard(flavor: flavor)
        do {
            coreService = try DesktopCoreService(paths: paths)
        } catch {
            coreErrorMessage = String(describing: error)
        }

        openStatusWindow()
        NSApp.activate()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        // Closing the last window keeps TNTmux available in the Dock with zero active SSH leases.
        false
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool)
        -> Bool
    {
        if !flag {
            openStatusWindow()
        }
        return true
    }

    func applicationWillTerminate(_ notification: Notification) {
        coreService?.shutdown()
        coreService = nil
    }

    private func installMainMenu() {
        let mainMenu = NSMenu()
        let appItem = NSMenuItem()
        mainMenu.addItem(appItem)

        let appMenu = NSMenu()
        let aboutTitle =
            flavor.isAlpha ? "About \(flavor.displayName) (Alpha)" : "About \(flavor.displayName)"
        appMenu.addItem(
            withTitle: aboutTitle,
            action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)),
            keyEquivalent: ""
        )
        appMenu.addItem(.separator())
        appMenu.addItem(
            withTitle: "Quit \(flavor.displayName)",
            action: #selector(NSApplication.terminate(_:)),
            keyEquivalent: "q"
        )
        appItem.submenu = appMenu

        let windowItem = NSMenuItem()
        mainMenu.addItem(windowItem)
        let windowMenu = NSMenu(title: "Window")
        windowMenu.addItem(
            withTitle: "Close Window",
            action: #selector(NSWindow.performClose(_:)),
            keyEquivalent: "w"
        )
        windowMenu.addItem(
            withTitle: "Minimize",
            action: #selector(NSWindow.performMiniaturize(_:)),
            keyEquivalent: "m"
        )
        windowItem.submenu = windowMenu

        NSApp.mainMenu = mainMenu
        NSApp.windowsMenu = windowMenu
    }

    private func openStatusWindow() {
        if let existing = mainWindow {
            existing.makeKeyAndOrderFront(nil)
            return
        }

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 520, height: 300),
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.tabbingMode = .disallowed
        window.isReleasedWhenClosed = false
        window.title = flavor.isAlpha ? "\(flavor.displayName) (Alpha)" : flavor.displayName
        window.center()

        let rootView = AlphaStatusView(
            flavor: flavor,
            cellStride: Int(vtCellStride()),
            coreReady: coreService != nil,
            coreError: coreErrorMessage
        )
        window.contentView = NSHostingView(rootView: rootView)
        window.makeKeyAndOrderFront(nil)
        mainWindow = window
    }
}

private struct AlphaStatusView: View {
    let flavor: BundleFlavor
    let cellStride: Int
    let coreReady: Bool
    let coreError: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Text(flavor.displayName)
                    .font(.title2.bold())
                if flavor.isAlpha {
                    Text("ALPHA")
                        .font(.caption.bold())
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.accentColor.opacity(0.18))
                        .clipShape(RoundedRectangle(cornerRadius: 4))
                }
            }

            Text("Bundle ID: \(flavor.bundleIdentifier)")
                .font(.callout.monospaced())
            Text("VT cell stride: \(cellStride) bytes")
                .font(.callout.monospaced())

            if coreReady {
                Label("Rust desktop core initialized", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.green)
            } else {
                Label(
                    "Core initialization failed: \(coreError ?? "unknown error")",
                    systemImage: "exclamationmark.triangle.fill"
                )
                .foregroundStyle(.orange)
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }
}
