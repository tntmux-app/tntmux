import Foundation
import MachO

/// One Mach-O binary image entry included in Sentry's `debug_meta.images` so Sentry Symbolicator
/// resolves Swift and statically linked Rust stack frames.
public struct MachODebugImage: Sendable, Equatable, Codable {
    public let type: String
    /// Sentry Mach-O `debug_id` (`XXXXXXXX-XXXX-XXXX-XXXX-XXXXXXXXXXXX`).
    public let debugId: String
    /// Hex load address (`0x...`).
    public let imageAddr: String
    /// Image `__TEXT` segment virtual size in bytes.
    public let imageSize: UInt64
    /// Basename-only image path (never containing `/Users/...`).
    public let codeFile: String

    public init(
        type: String = "macho",
        debugId: String,
        imageAddr: String,
        imageSize: UInt64,
        codeFile: String
    ) {
        self.type = type
        self.debugId = debugId
        self.imageAddr = imageAddr
        self.imageSize = imageSize
        self.codeFile = codeFile
    }
}

/// Reads loaded Mach-O images and `LC_UUID` load commands from the current process for Sentry
/// symbolication without third-party crash SDKs.
public enum MachOImageCollector {
    /// Collects up to `maxImages` Mach-O images loaded in the current process, placing the main
    /// executable first.
    public static func collectCurrentProcessImages(maxImages: Int = 32) -> [MachODebugImage] {
        let count = Int(_dyld_image_count())
        guard count > 0, maxImages > 0 else { return [] }

        var images: [MachODebugImage] = []
        images.reserveCapacity(min(count, maxImages))

        for index in 0..<count {
            if images.count >= maxImages { break }
            guard let headerPtr = _dyld_get_image_header(UInt32(index)),
                let namePtr = _dyld_get_image_name(UInt32(index))
            else { continue }

            let fullPath = String(cString: namePtr)
            let rawBase = URL(fileURLWithPath: fullPath).lastPathComponent
            let baseName = DiagnosticsSanitizer.sanitize(rawBase, maxChars: 128)
            guard let parsed = parseMachOHeader(headerPtr: headerPtr) else { continue }
            let addrHex = String(format: "0x%llx", UInt64(UInt(bitPattern: headerPtr)))

            images.append(
                MachODebugImage(
                    type: "macho",
                    debugId: parsed.uuidString,
                    imageAddr: addrHex,
                    imageSize: parsed.textVmSize,
                    codeFile: baseName
                )
            )
        }
        return images
    }

    /// Formats a 32-hex Mach-O UUID string into hyphenated canonical Sentry `debug_id` format.
    public static func formatMachOUuid(_ rawHex: String) -> String? {
        let clean = rawHex.replacingOccurrences(of: "-", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .uppercased()
        guard clean.count == 32,
            clean.allSatisfy({ ("0"..."9").contains($0) || ("A"..."F").contains($0) })
        else { return nil }
        let idx8 = clean.index(clean.startIndex, offsetBy: 8)
        let idx12 = clean.index(idx8, offsetBy: 4)
        let idx16 = clean.index(idx12, offsetBy: 4)
        let idx20 = clean.index(idx16, offsetBy: 4)
        return
            "\(clean[..<idx8])-\(clean[idx8..<idx12])-\(clean[idx12..<idx16])-\(clean[idx16..<idx20])-\(clean[idx20...])"
    }

    private static func parseMachOHeader(
        headerPtr: UnsafePointer<mach_header>
    ) -> (uuidString: String, textVmSize: UInt64)? {
        guard headerPtr.pointee.magic == MH_MAGIC_64 else { return nil }
        let rawHeader = UnsafeRawPointer(headerPtr)
        let header64 = rawHeader.loadUnaligned(as: mach_header_64.self)
        let ncmds = Int(header64.ncmds)
        let totalCmdBytes = Int(header64.sizeofcmds)
        guard ncmds > 0, totalCmdBytes >= MemoryLayout<load_command>.size else { return nil }

        let cmdsBase = rawHeader.advanced(by: MemoryLayout<mach_header_64>.stride)
        var offset = 0
        var uuidString: String?
        var textVmSize: UInt64 = 0

        for _ in 0..<ncmds {
            guard offset + MemoryLayout<load_command>.size <= totalCmdBytes else { break }
            let cmdPtr = cmdsBase.advanced(by: offset)
            let cmd = cmdPtr.loadUnaligned(as: load_command.self)
            let cmdSize = Int(cmd.cmdsize)
            guard cmdSize >= MemoryLayout<load_command>.size,
                cmdSize <= totalCmdBytes - offset
            else { break }

            if cmd.cmd == LC_UUID && cmdSize >= MemoryLayout<uuid_command>.size {
                let uuidCmd = cmdPtr.loadUnaligned(as: uuid_command.self)
                let bytes = withUnsafeBytes(of: uuidCmd.uuid) { Array($0) }
                let hex = bytes.map { String(format: "%02X", $0) }.joined()
                uuidString = formatMachOUuid(hex)
            } else if cmd.cmd == LC_SEGMENT_64
                && cmdSize >= MemoryLayout<segment_command_64>.size
            {
                let seg = cmdPtr.loadUnaligned(as: segment_command_64.self)
                let segName = withUnsafeBytes(of: seg.segname) { raw -> String in
                    let bytes = raw.prefix { $0 != 0 }
                    return String(decoding: bytes, as: UTF8.self)
                }
                if segName == "__TEXT" {
                    textVmSize = seg.vmsize
                }
            }

            offset += cmdSize
        }

        guard let uuidString else { return nil }
        return (uuidString, textVmSize)
    }
}
