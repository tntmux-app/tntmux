import CoreGraphics
import Foundation
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import XCTest

final class InputAndLayoutTests: XCTestCase {
    func testTerminalInputEncoderClassifiesCommandSpecialCtrlAndOptionAsMeta() {
        // Command shortcuts belong to native macOS menus.
        let cmdC = HardwareKeyEvent(
            keyCode: 8,
            charactersIgnoringModifiers: "c",
            characters: "c",
            modifiers: HardwareKeyModifiers(command: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(cmdC, leftOption: .meta, rightOption: .macOS),
            .passToAppMenu
        )

        // Special navigation key with Shift+Ctrl maps to VTermKey + modifiers.
        let ctrlShiftUp = HardwareKeyEvent(
            keyCode: 126,
            modifiers: HardwareKeyModifiers(shift: true, control: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(ctrlShiftUp, leftOption: .meta, rightOption: .macOS),
            .vtermKey(
                key: VTermKeyCode.up,
                modifiers: VTermModifiers.shift.rawValue | VTermModifiers.ctrl.rawValue
            )
        )

        // Ctrl+C emits ETX (0x03); Ctrl+Space emits NUL (0x00).
        let ctrlC = HardwareKeyEvent(
            keyCode: 8,
            charactersIgnoringModifiers: "c",
            modifiers: HardwareKeyModifiers(control: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(ctrlC, leftOption: .meta, rightOption: .macOS),
            .rawBytes(Data([0x03]))
        )
        let ctrlSpace = HardwareKeyEvent(
            keyCode: 49,
            charactersIgnoringModifiers: " ",
            modifiers: HardwareKeyModifiers(control: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(ctrlSpace, leftOption: .meta, rightOption: .macOS),
            .rawBytes(Data([0x00]))
        )

        // Left Option as Meta emits ESC + unmodified char; Right Option as macOS passes to IME.
        let leftOptB = HardwareKeyEvent(
            keyCode: 11,
            charactersIgnoringModifiers: "b",
            characters: "∫",
            modifiers: HardwareKeyModifiers(leftOption: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(leftOptB, leftOption: .meta, rightOption: .macOS),
            .rawBytes(Data([0x1B, UInt8(ascii: "b")]))
        )

        let rightOptE = HardwareKeyEvent(
            keyCode: 14,
            charactersIgnoringModifiers: "e",
            characters: "´",
            modifiers: HardwareKeyModifiers(rightOption: true)
        )
        XCTAssertEqual(
            TerminalInputEncoder.classify(rightOptE, leftOption: .meta, rightOption: .macOS),
            .passToTextInput
        )
    }

    func testMouseEventEncodingSgrAndX10AndTrackingGating() {
        let noMods = HardwareKeyModifiers()

        // Tracking .none suppresses all mouse events.
        XCTAssertNil(
            TerminalInputEncoder.encodeMouseEvent(
                .press(button: 0),
                col: 4,
                row: 2,
                modifiers: noMods,
                tracking: .none,
                sgr: true
            )
        )

        // Tracking .click allows press/release/wheel, suppresses drag/move.
        let sgrPress = TerminalInputEncoder.encodeMouseEvent(
            .press(button: 0),
            col: 4,
            row: 2,
            modifiers: noMods,
            tracking: .click,
            sgr: true
        )
        XCTAssertEqual(sgrPress, Data("\u{1B}[<0;5;3M".utf8))
        let sgrRelease = TerminalInputEncoder.encodeMouseEvent(
            .release(button: 0),
            col: 4,
            row: 2,
            modifiers: noMods,
            tracking: .click,
            sgr: true
        )
        XCTAssertEqual(sgrRelease, Data("\u{1B}[<0;5;3m".utf8))
        XCTAssertNil(
            TerminalInputEncoder.encodeMouseEvent(
                .move,
                col: 4,
                row: 2,
                modifiers: noMods,
                tracking: .click,
                sgr: true
            )
        )

        // Move tracking allows motion reports (button 35).
        let sgrMove = TerminalInputEncoder.encodeMouseEvent(
            .move,
            col: 0,
            row: 0,
            modifiers: noMods,
            tracking: .move,
            sgr: true
        )
        XCTAssertEqual(sgrMove, Data("\u{1B}[<35;1;1M".utf8))

        // Legacy X10 encoding emits 6-byte CSI M and refuses coordinates > 223.
        let x10 = TerminalInputEncoder.encodeMouseEvent(
            .wheelUp,
            col: 1,
            row: 2,
            modifiers: noMods,
            tracking: .click,
            sgr: false
        )
        let expectedX10: [UInt8] = [0x1B, 0x5B, 0x4D, 64 + 32, 2 + 32, 3 + 32]
        XCTAssertEqual(x10, Data(expectedX10))
        XCTAssertNil(
            TerminalInputEncoder.encodeMouseEvent(
                .press(button: 0),
                col: 250,
                row: 1,
                modifiers: noMods,
                tracking: .click,
                sgr: false
            )
        )
    }

    func testTmuxPrefixTableHandlesArmDoublePrefixCommandsAndPassthrough() {
        var table = TmuxPrefixTable()
        XCTAssertFalse(table.isArmed)

        // Normal bytes pass straight through.
        XCTAssertEqual(
            table.handleInput(bytes: Data("a".utf8)),
            .sendBytes(Data("a".utf8))
        )

        // Ctrl+B arms, followed by '%' splits beside.
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .armed)
        XCTAssertTrue(table.isArmed)
        XCTAssertEqual(table.handleInput(bytes: Data("%".utf8)), .command(.splitBeside))
        XCTAssertFalse(table.isArmed)

        // Double Ctrl+B sends literal 0x02.
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .armed)
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .sendBytes(Data([0x02])))

        // Prefix + Arrow focuses directional pane.
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .armed)
        XCTAssertEqual(
            table.handleInput(bytes: Data("\u{1B}[C".utf8), specialKey: VTermKeyCode.right),
            .command(.focusDirection(.right))
        )

        // Prefix + Escape cancels locally.
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .armed)
        XCTAssertEqual(
            table.handleInput(bytes: Data([0x1B]), specialKey: VTermKeyCode.escape),
            .canceled
        )

        // Prefix + unknown key forwards prefix + key to remote tmux/app.
        XCTAssertEqual(table.handleInput(bytes: Data([0x02])), .armed)
        XCTAssertEqual(
            table.handleInput(bytes: Data("q".utf8)),
            .sendBytes(Data([0x02, UInt8(ascii: "q")]))
        )
    }

    func testPaneLayoutGeometryHitTestingDividerDisplacementAndNeighbors() {
        let layout = VtWindowLayout(
            id: 1,
            name: "work",
            active: true,
            width: 81,
            height: 24,
            layoutToken: "tok",
            dividers: [
                PaneDivider(id: 7, vertical: true, x: 40, y: 0, length: 24, available: true),
            ],
            panes: [
                VtPaneLayout(
                    id: 10,
                    x: 0,
                    y: 0,
                    width: 40,
                    height: 24,
                    paused: false,
                    visible: true,
                    mouseMode: nil,
                    title: "left",
                    cursor: nil,
                    command: nil,
                    bracketedPaste: true
                ),
                VtPaneLayout(
                    id: 11,
                    x: 41,
                    y: 0,
                    width: 40,
                    height: 24,
                    paused: false,
                    visible: true,
                    mouseMode: nil,
                    title: "right",
                    cursor: nil,
                    command: nil,
                    bracketedPaste: false
                ),
            ]
        )
        let cellSize = CGSize(width: 10, height: 20)

        // Hit-test right pane with scroll offset applied.
        let hit = PaneLayoutGeometry.hitTestPane(
            at: CGPoint(x: 415, y: 45),
            in: layout,
            cellSize: cellSize,
            scrollOffset: CGPoint(x: 20, y: 0)
        )
        XCTAssertEqual(hit?.paneId, 11)
        XCTAssertEqual(hit?.col, 2)
        XCTAssertEqual(hit?.row, 2)

        // Hit-test vertical divider at column 40 (center x = 405).
        let div = PaneLayoutGeometry.hitTestDivider(
            at: CGPoint(x: 406, y: 100),
            in: layout,
            cellSize: cellSize
        )
        XCTAssertEqual(div?.id, 7)

        // Displacement truncates partial cells and clamps extreme drags to ±65535.
        let smallDelta = PaneLayoutGeometry.dividerDisplacementCells(
            for: layout.dividers[0],
            dragDelta: CGPoint(x: 9.5, y: 100),
            cellSize: cellSize
        )
        XCTAssertEqual(smallDelta, 0)
        let threeLeft = PaneLayoutGeometry.dividerDisplacementCells(
            for: layout.dividers[0],
            dragDelta: CGPoint(x: -35, y: 0),
            cellSize: cellSize
        )
        XCTAssertEqual(threeLeft, -3)
        let clampedMax = PaneLayoutGeometry.dividerDisplacementCells(
            for: layout.dividers[0],
            dragDelta: CGPoint(x: 9_999_999, y: 0),
            cellSize: cellSize
        )
        XCTAssertEqual(clampedMax, 65_535)

        // Directional neighbor lookup.
        XCTAssertEqual(
            PaneLayoutGeometry.neighborPane(from: 10, direction: .right, in: layout),
            11
        )
        XCTAssertEqual(
            PaneLayoutGeometry.neighborPane(from: 11, direction: .left, in: layout),
            10
        )
        XCTAssertNil(
            PaneLayoutGeometry.neighborPane(from: 10, direction: .up, in: layout)
        )
    }

    func testClipboardGateEnforcesAdr0008VisibilityKeyFocusAndSizeCap() {
        XCTAssertTrue(
            ClipboardGate.shouldAcceptRemoteWrite(
                text: "hello",
                paneId: 10,
                focusedPaneId: 10,
                windowIsVisible: true,
                windowIsKey: true
            )
        )
        // Background / unfocused window rejected.
        XCTAssertFalse(
            ClipboardGate.shouldAcceptRemoteWrite(
                text: "hello",
                paneId: 10,
                focusedPaneId: 10,
                windowIsVisible: true,
                windowIsKey: false
            )
        )
        // Unfocused pane inside key window rejected.
        XCTAssertFalse(
            ClipboardGate.shouldAcceptRemoteWrite(
                text: "hello",
                paneId: 11,
                focusedPaneId: 10,
                windowIsVisible: true,
                windowIsKey: true
            )
        )
        // Empty and >256 Ki-char payloads rejected.
        XCTAssertFalse(
            ClipboardGate.shouldAcceptRemoteWrite(
                text: "",
                paneId: 10,
                focusedPaneId: 10,
                windowIsVisible: true,
                windowIsKey: true
            )
        )
        let oversized = String(repeating: "x", count: ClipboardGate.maxCharacters + 1)
        XCTAssertFalse(
            ClipboardGate.shouldAcceptRemoteWrite(
                text: oversized,
                paneId: 10,
                focusedPaneId: 10,
                windowIsVisible: true,
                windowIsKey: true
            )
        )
    }

    func testTrustPromptPresentationAttributesSourcesAndRefusesBypass() {
        let firstContact = TntmuxError.HostKeyUnknown(
            contact: HostKeyFirstContact(
                host: "devbox",
                port: 22,
                algorithm: "ssh-rsa",
                fingerprintSha256: "SHA256:abc",
                publicKeyOpenssh: "ssh-rsa AAAA",
                knownOtherAlgorithms: ["ssh-ed25519"]
            ),
            retry: .needsUser
        )
        if case .firstContact(let details) = TrustPromptPresentation.from(error: firstContact) {
            XCTAssertTrue(details.isAlgorithmChangeWarning)
            XCTAssertTrue(details.message.contains("ssh-ed25519"))
        } else {
            XCTFail("Expected firstContact prompt")
        }

        let cases: [(HostKeyTrustSource, String, String)] = [
            (.tailnet, "Tailscale", "Tailscale admin"),
            (.knownHosts, "~/.ssh/known_hosts", "ssh-keygen -R [prod]:2222"),
            (.appPinStore, "TNTmux pin store", "Settings > Host Keys"),
        ]
        for (source, expectedLabel, expectedGuidanceFragment) in cases {
            let err = TntmuxError.HostKeyMismatch(
                host: "prod",
                port: 2222,
                algorithm: "ssh-ed25519",
                expected: ["SHA256:old"],
                got: "SHA256:new",
                source: source,
                retry: .fatal
            )
            if case .terminalBlock(let block) = TrustPromptPresentation.from(error: err) {
                XCTAssertFalse(block.isRevoked)
                XCTAssertFalse(block.canContinueAnyway)
                XCTAssertEqual(block.sourceLabel, expectedLabel)
                XCTAssertTrue(block.guidance.contains(expectedGuidanceFragment))
            } else {
                XCTFail("Expected terminalBlock for \(source)")
            }
        }

        let revoked = TntmuxError.HostKeyRevoked(
            host: "prod",
            port: 22,
            algorithm: "ssh-ed25519",
            fingerprint: "SHA256:bad",
            source: .knownHosts,
            retry: .fatal
        )
        if case .terminalBlock(let block) = TrustPromptPresentation.from(error: revoked) {
            XCTAssertTrue(block.isRevoked)
            XCTAssertFalse(block.canContinueAnyway)
            XCTAssertEqual(block.sourceLabel, "~/.ssh/known_hosts")
        } else {
            XCTFail("Expected terminalBlock for revoked key")
        }
    }
}
