import Foundation

/// Tier 1 diagnostic text sanitizer stripping user paths, private hostnames, IP addresses, and
/// SSH/Tailscale secret markers before local crash persistence or Sentry upload.
public enum DiagnosticsSanitizer {
    private nonisolated(unsafe) static let patterns: [(regex: NSRegularExpression, replacement: String)] = {
        let specs: [(String, String)] = [
            // macOS and POSIX home directory paths.
            (#"/Users/[^/\s:,;)\"']+"#, "<home>"),
            (#"/home/[^/\s:,;)\"']+"#, "<home>"),
            // Tailscale MagicDNS hostnames (two or more labels before `.ts.net`).
            (#"(?i)\b(?:[A-Za-z0-9-]+\.)+ts\.net\b"#, "<tailnet-host>"),
            // IPv4 addresses.
            (#"\b(?:\d{1,3}\.){3}\d{1,3}\b"#, "<ip>"),
            // IPv6 addresses (full 8-group and :: compressed forms; avoids matching HH:MM:SS,
            // file:line:col locations, and Rust/C++ module paths).
            (
                #"(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}(?![0-9A-Fa-f:])"#,
                "<ip>"
            ),
            (
                #"(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{1,4}:){2,7}:(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4}){0,5})?(?![0-9A-Fa-f:])"#,
                "<ip>"
            ),
            (
                #"(?<![0-9A-Fa-f:])(?:(?=[0-9A-Fa-f]{0,3}\d)[0-9A-Fa-f]{1,4})::(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4}){0,5})?(?![0-9A-Fa-f:])"#,
                "<ip>"
            ),
            (
                #"(?<![0-9A-Fa-f:])::(?:[0-9A-Fa-f]{1,4}:){0,6}(?=[0-9A-Fa-f]{0,3}\d)[0-9A-Fa-f]{1,4}(?![0-9A-Fa-f:])"#,
                "<ip>"
            ),
            // Tailscale auth / API keys.
            (#"(?i)\btskey-[A-Za-z0-9-]+\b"#, "<redacted-key>"),
            // PuTTY private key headers.
            (#"(?i)\bputty-user-key-file-\S+"#, "<redacted-key>"),
            // OpenSSH public key lines.
            (
                #"(?i)\b(?:ssh-ed25519|ssh-rsa|ssh-dss|ecdsa-sha2-nistp\d+|sk-ssh-ed25519@\S+|sk-ecdsa-sha2-\S+)\s+[A-Za-z0-9+/=]+"#,
                "<redacted-pubkey>"
            ),
            // PEM private key blocks.
            (#"(?i)-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----"#, "<redacted-pem>"),
        ]
        return specs.compactMap { pattern, replacement in
            (try? NSRegularExpression(pattern: pattern)).map { ($0, replacement) }
        }
    }()

    /// Sanitizes `raw` to Tier 1 privacy boundaries and bounds output length to `maxChars`.
    public static func sanitize(_ raw: String, maxChars: Int = 24 * 1024) -> String {
        var text = raw.replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        for (regex, replacement) in patterns {
            let range = NSRange(location: 0, length: (text as NSString).length)
            text = regex.stringByReplacingMatches(
                in: text,
                options: [],
                range: range,
                withTemplate: replacement
            )
        }
        // Strip non-whitespace C0/DEL/C1 control characters.
        var cleaned = String()
        cleaned.reserveCapacity(min(text.count, maxChars))
        var count = 0
        for scalar in text.unicodeScalars {
            if count >= maxChars {
                cleaned.append("…")
                break
            }
            let v = scalar.value
            let allowed =
                (v >= 0x20 && v != 0x7F && !(0x80...0x9F).contains(v))
                || v == 0x0A
                || v == 0x09
            if allowed {
                cleaned.unicodeScalars.append(scalar)
                count += 1
            }
        }
        return cleaned
    }
}
