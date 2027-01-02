import Foundation
import TntmuxFFI
import TntmuxModel
import XCTest

final class ModelAndCellTests: XCTestCase {
    func testBundleFlavorSideBySideNamespaces() {
        let release = BundleFlavor.from(bundleIdentifier: "com.tntmux")
        let dev = BundleFlavor.from(bundleIdentifier: "com.tntmux.dev")
        let fallback = BundleFlavor.from(bundleIdentifier: nil)

        XCTAssertEqual(release, .release)
        XCTAssertEqual(dev, .dev)
        XCTAssertEqual(fallback, .dev)

        XCTAssertNotEqual(release.bundleIdentifier, dev.bundleIdentifier)
        XCTAssertNotEqual(release.displayName, dev.displayName)
        XCTAssertNotEqual(release.appSupportDirectoryName, dev.appSupportDirectoryName)
        XCTAssertNotEqual(release.keychainService, dev.keychainService)
        XCTAssertTrue(release.isAlpha)
        XCTAssertTrue(dev.isAlpha)
    }

    func testPackedCellDecodeRowSupportsAsciiWideEmojiAndFlags() {
        XCTAssertEqual(PackedCell.stride, 80)

        var data = Data()
        // Cell 0: 'A' with bold + curly underline (style 3 -> bits 1..2 = 0b11) + explicit RGB.
        appendPackedCell(
            into: &data,
            codepoints: [0x41],
            fgRGB: 0x0011_2233,
            bgRGB: 0x0044_5566,
            flags: CellFlags.bold.rawValue | (3 << 1) | CellFlags.italic.rawValue,
            width: 1
        )
        // Cell 1: Family ZWJ emoji sequence across multiple UTF-32 codepoints, width 2.
        appendPackedCell(
            into: &data,
            codepoints: [0x1F469, 0x200D, 0x1F4BB],
            fgRGB: 0,
            bgRGB: 0,
            flags: CellFlags.defaultFg.rawValue | CellFlags.defaultBg.rawValue,
            width: 2
        )
        // Cell 2: Wide trailing continuation cell, width 0.
        appendPackedCell(into: &data, codepoints: [], fgRGB: 0, bgRGB: 0, flags: 0, width: 0)
        // Trailing truncated bytes must be ignored without crashing.
        data.append(contentsOf: [0xFF, 0xAA, 0x55])

        let decoded = PackedCell.decodeRow(data)
        XCTAssertEqual(decoded.count, 3)

        XCTAssertEqual(decoded[0].text, "A")
        XCTAssertEqual(decoded[0].fgRGB, 0x0011_2233)
        XCTAssertEqual(decoded[0].bgRGB, 0x0044_5566)
        XCTAssertTrue(decoded[0].flags.contains(.bold))
        XCTAssertTrue(decoded[0].flags.contains(.italic))
        XCTAssertEqual(decoded[0].flags.underlineStyle, 3)
        XCTAssertEqual(decoded[0].width, 1)

        XCTAssertEqual(decoded[1].text, "\u{1F469}\u{200D}\u{1F4BB}")
        XCTAssertTrue(decoded[1].flags.contains(.defaultFg))
        XCTAssertTrue(decoded[1].flags.contains(.defaultBg))
        XCTAssertEqual(decoded[1].width, 2)

        XCTAssertEqual(decoded[2].text, "")
        XCTAssertEqual(decoded[2].width, 0)
    }

    func testSavedHostToCoreHostConfigGuardsDeviceKeyIdAndPasswordFlavor() {
        let reservedHost = SavedHost(
            id: "h-ssh",
            displayName: "Work",
            address: "  work.example.com  ",
            port: 0,
            user: "  alice ",
            authFlavor: .sshKey,
            keyId: " device ",
            identityAgent: "  /tmp/agent.sock  "
        )
        let reservedCore = reservedHost.toCoreHostConfig()
        XCTAssertEqual(reservedCore.name, "work.example.com")
        XCTAssertEqual(reservedCore.port, 22)
        XCTAssertEqual(reservedCore.user, "alice")
        XCTAssertNil(reservedCore.keyId)
        XCTAssertNil(reservedCore.passwordId)
        XCTAssertFalse(reservedCore.allowDeviceKey)
        XCTAssertEqual(reservedCore.identityAgent, "/tmp/agent.sock")

        let blankKeyHost = SavedHost(
            id: "h-blank",
            displayName: "Blank",
            address: "blank.example.com",
            authFlavor: .sshKey,
            keyId: "   "
        )
        XCTAssertNil(blankKeyHost.toCoreHostConfig().keyId)

        let trimmedKeyHost = SavedHost(
            id: "h-trim",
            displayName: "Trim",
            address: "trim.example.com",
            authFlavor: .sshKey,
            keyId: "  my-key  "
        )
        XCTAssertEqual(trimmedKeyHost.toCoreHostConfig().keyId, "my-key")

        let passwordHost = SavedHost(
            id: "h-pass",
            displayName: "Lab",
            address: "lab.example.com",
            port: 2222,
            user: "   ",
            authFlavor: .password,
            passwordSaved: true,
            keyId: "ignored-key"
        )
        let passwordCore = passwordHost.toCoreHostConfig()
        XCTAssertEqual(passwordCore.port, 2222)
        XCTAssertNil(passwordCore.user)
        XCTAssertTrue(passwordCore.allowDeviceKey)
        XCTAssertEqual(passwordCore.passwordId, "h-pass")
        XCTAssertNil(passwordCore.keyId)
    }

    func testTerminalPaletteHasSixteenReadableAnsiSlotsOnDarkBackground() {
        XCTAssertEqual(TerminalPalette.ansi16.count, 16)
        for index in 1..<16 {
            let color = TerminalPalette.ansi16[index]
            XCTAssertGreaterThanOrEqual(
                wcagContrast(color, TerminalPalette.defaultBackgroundRGB),
                4.5,
                "ANSI slot \(index) (#\(String(color, radix: 16))) failed AA contrast on default bg"
            )
            XCTAssertGreaterThanOrEqual(
                wcagContrast(color, 0x000000),
                4.5,
                "ANSI slot \(index) (#\(String(color, radix: 16))) failed AA contrast on pure black"
            )
        }
        // Normal and bright blue remain readable against ANSI black as well.
        XCTAssertGreaterThanOrEqual(
            wcagContrast(TerminalPalette.ansi16[4], TerminalPalette.ansi16[0]),
            4.5
        )
        XCTAssertGreaterThanOrEqual(
            wcagContrast(TerminalPalette.ansi16[12], TerminalPalette.ansi16[0]),
            4.5
        )
    }

    private func wcagContrast(_ c1: UInt32, _ c2: UInt32) -> Double {
        let l1 = relativeLuminance(c1)
        let l2 = relativeLuminance(c2)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    private func relativeLuminance(_ rgb: UInt32) -> Double {
        func linearize(_ channel: UInt32) -> Double {
            let srgb = Double(channel & 0xFF) / 255.0
            return srgb <= 0.03928 ? srgb / 12.92 : pow((srgb + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linearize(rgb >> 16)
            + 0.7152 * linearize(rgb >> 8)
            + 0.0722 * linearize(rgb)
    }

    private func appendPackedCell(
        into data: inout Data,
        codepoints: [UInt32],
        fgRGB: UInt32,
        bgRGB: UInt32,
        flags: UInt32,
        width: UInt8
    ) {
        var cell = [UInt8](repeating: 0, count: 80)
        for (idx, cp) in codepoints.prefix(16).enumerated() {
            writeUInt32LE(cp, into: &cell, at: idx * 4)
        }
        writeUInt32LE(fgRGB, into: &cell, at: 64)
        writeUInt32LE(bgRGB, into: &cell, at: 68)
        writeUInt32LE(flags, into: &cell, at: 72)
        cell[76] = width
        data.append(contentsOf: cell)
    }

    private func writeUInt32LE(_ value: UInt32, into bytes: inout [UInt8], at offset: Int) {
        bytes[offset] = UInt8(value & 0xFF)
        bytes[offset + 1] = UInt8((value >> 8) & 0xFF)
        bytes[offset + 2] = UInt8((value >> 16) & 0xFF)
        bytes[offset + 3] = UInt8((value >> 24) & 0xFF)
    }
}
