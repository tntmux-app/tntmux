import CryptoKit
import Foundation
import TntmuxModel

/// Validated HTTPS Sentry DSN parsed into Envelope endpoint components.
public struct SentryDsn: Sendable, Equatable {
    public static let clientName = "tntmux-macos/1.0"

    public let publicKey: String
    public let host: String
    public let port: Int?
    public let pathPrefix: String
    public let projectId: String

    public var authority: String {
        if let port { return "\(host):\(port)" }
        return host
    }

    public var envelopeUrl: URL? {
        URL(string: "https://\(authority)\(pathPrefix)/api/\(projectId)/envelope/")
    }

    public var authHeader: String {
        "Sentry sentry_version=7, sentry_client=\(Self.clientName), sentry_key=\(publicKey)"
    }

    public var dsnString: String {
        "https://\(publicKey)@\(authority)\(pathPrefix)/\(projectId)"
    }

    /// Parses and strictly validates an HTTPS Sentry DSN (`https://<key>@<host>[:<port>][/<path>]/<id>`).
    public static func parse(_ raw: String) -> SentryDsn? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
            let components = URLComponents(string: trimmed),
            components.scheme?.lowercased() == "https",
            components.query == nil,
            components.fragment == nil,
            let host = components.host, !host.isEmpty,
            let user = components.user, !user.isEmpty
        else { return nil }

        let publicKey = String(user.prefix { $0 != ":" })
        guard !publicKey.isEmpty,
            publicKey.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) })
        else { return nil }

        if let port = components.port, !(1...65535).contains(port) {
            return nil
        }

        let segments = components.path.split(separator: "/").map(String.init)
        guard let projectId = segments.last,
            !projectId.isEmpty,
            projectId.allSatisfy({ $0.isASCII && $0.isNumber })
        else { return nil }

        let prefixSegments = segments.dropLast()
        for seg in prefixSegments {
            guard seg != ".", seg != "..",
                seg.allSatisfy({
                    $0.isASCII
                        && ($0.isLetter || $0.isNumber || $0 == "." || $0 == "_" || $0 == "~"
                            || $0 == "-")
                })
            else { return nil }
        }
        let prefix = prefixSegments.isEmpty ? "" : "/" + prefixSegments.joined(separator: "/")

        return SentryDsn(
            publicKey: publicKey,
            host: host,
            port: components.port,
            pathPrefix: prefix,
            projectId: projectId
        )
    }
}

/// Result of uploading one Tier 1 crash envelope to Sentry.
public enum SentryUploadResult: Sendable, Equatable {
    case sent
    case rateLimited(retryAfterSeconds: Int?)
    case failed(String)
}

/// Injectable HTTP transport abstraction for testing Sentry envelope uploads without network I/O.
public protocol SentryTransport: Sendable {
    func post(endpointUrl: URL, authHeader: String, envelopeBytes: Data) async -> SentryUploadResult
}

private final class NoRedirectSessionDelegate: NSObject, URLSessionTaskDelegate, Sendable {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        // Never follow redirects from a Sentry ingestion endpoint.
        completionHandler(nil)
    }
}

/// Thread-safe `URLSession` transport with 10-second timeouts, redirects disabled, and clean
/// invalidation on teardown.
public final class UrlSessionSentryTransport: SentryTransport, Sendable {
    private let session: URLSession

    public init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 10
        config.timeoutIntervalForResource = 10
        config.httpShouldSetCookies = false
        config.urlCache = nil
        self.session = URLSession(
            configuration: config,
            delegate: NoRedirectSessionDelegate(),
            delegateQueue: nil
        )
    }

    deinit {
        session.finishTasksAndInvalidate()
    }

    public func post(endpointUrl: URL, authHeader: String, envelopeBytes: Data) async
        -> SentryUploadResult
    {
        var request = URLRequest(url: endpointUrl)
        request.httpMethod = "POST"
        request.httpBody = envelopeBytes
        request.setValue("application/x-sentry-envelope", forHTTPHeaderField: "Content-Type")
        request.setValue(authHeader, forHTTPHeaderField: "X-Sentry-Auth")
        request.setValue(SentryDsn.clientName, forHTTPHeaderField: "User-Agent")

        do {
            let (_, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                return .failed("Non-HTTP response")
            }
            if (200..<300).contains(http.statusCode) {
                return .sent
            }
            if http.statusCode == 429 {
                let retry = http.value(forHTTPHeaderField: "Retry-After").flatMap {
                    Int($0.trimmingCharacters(in: .whitespacesAndNewlines))
                }
                return .rateLimited(retryAfterSeconds: retry)
            }
            return .failed("HTTP \(http.statusCode)")
        } catch {
            return .failed(error.localizedDescription)
        }
    }
}

/// Zero-SDK macOS Sentry Envelope client targeting TNTmux's shared `tntmux` Sentry project.
///
/// Uploads strictly sanitized Tier 1 crash reports only on explicit click or user opt-in, including
/// structured native stack frames and Mach-O `debug_meta.images` for server-side symbolication.
public final class SentryClient: Sendable {
    public static let maxEnvelopeBytes = 128 * 1024

    private let transport: SentryTransport

    public init(transport: SentryTransport = UrlSessionSentryTransport()) {
        self.transport = transport
    }

    /// Returns numeric macOS version (`major.minor.patch`) suitable for Sentry `contexts.os.version`
    /// and Support reports.
    public static func numericOsVersionString() -> String {
        let v = ProcessInfo.processInfo.operatingSystemVersion
        return "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)"
    }

    /// Derives a deterministic 32-hex UUIDv4 `event_id` from `crashId` matching Android's
    /// `sentryEventIdForCrash`.
    public static func eventId(forCrashId crashId: String) -> String {
        let digest = Array(SHA256.hash(data: Data("tntmux-crash-v1:\(crashId)".utf8)))
        var uuid = Array(digest.prefix(16))
        uuid[6] = (uuid[6] & 0x0F) | 0x40
        uuid[8] = (uuid[8] & 0x3F) | 0x80
        return uuid.map { String(format: "%02x", $0) }.joined()
    }

    /// Builds a UTF-8 Sentry Envelope payload for one sanitized Tier 1 [`CrashReportRecord`].
    public static func buildEnvelope(
        dsn: SentryDsn,
        report: CrashReportRecord,
        flavor: BundleFlavor,
        osVersion: String,
        automatic: Bool,
        sentAt: Date = Date()
    ) throws -> Data {
        let eventId = Self.eventId(forCrashId: report.id)
        let sentAtString = DiagnosticReportsScanner.normalizeTimestamp(nil, fallback: sentAt)
        let eventTimestamp = DiagnosticReportsScanner.normalizeTimestamp(
            report.timestampIso8601,
            fallback: sentAt
        )
        let release = "com.tntmux.macos@\(report.appVersion)+\(report.buildNumber)"

        let sanitizedSummary = DiagnosticsSanitizer.sanitize(report.summary, maxChars: 256)
        let sanitizedTrace = DiagnosticsSanitizer.sanitize(report.traceText, maxChars: 24 * 1024)

        let debugImagesPayload: [[String: Any]] = report.debugImages.prefix(32).map { img in
            [
                "type": img.type,
                "debug_id": img.debugId,
                "image_addr": img.imageAddr,
                "image_size": img.imageSize,
                "code_file": DiagnosticsSanitizer.sanitize(
                    URL(fileURLWithPath: img.codeFile).lastPathComponent,
                    maxChars: 128
                ),
            ]
        }

        var eventPayload: [String: Any] = [
            "event_id": eventId,
            "timestamp": eventTimestamp,
            "platform": "cocoa",
            "level": "fatal",
            "release": release,
            "environment": flavor == .release ? "production" : "development",
            "message": [
                "formatted": "\(sanitizedSummary)\n\n\(sanitizedTrace)",
            ],
            "tags": [
                "kind": report.kind,
                "flavor": flavor.rawValue,
                "alpha": flavor.isAlpha ? "true" : "false",
                "send_mode": automatic ? "auto" : "manual",
            ],
            "contexts": [
                "os": [
                    "name": "macOS",
                    "version": osVersion,
                ],
                "app": [
                    "app_identifier": flavor.bundleIdentifier,
                    "app_version": report.appVersion,
                    "app_build": report.buildNumber,
                ],
            ],
            "debug_meta": [
                "images": debugImagesPayload,
            ],
        ]

        // Sentry Symbolicator symbolicates structured `exception.values[].stacktrace.frames`
        // ordered oldest-first with `instruction_addr` matching `debug_meta.images`.
        if !report.frames.isEmpty {
            let sentryFrames: [[String: Any]] = report.frames.reversed().map { frame in
                var entry: [String: Any] = [
                    "instruction_addr": frame.instructionAddr,
                    "package": DiagnosticsSanitizer.sanitize(frame.imageName, maxChars: 128),
                ]
                if let symbol = frame.symbol, !symbol.isEmpty {
                    entry["function"] = DiagnosticsSanitizer.sanitize(symbol, maxChars: 256)
                }
                return entry
            }
            eventPayload["exception"] = [
                "values": [
                    [
                        "type": report.kind == "rust_panic" ? "RustPanic" : "MacOSCrash",
                        "value": sanitizedSummary,
                        "stacktrace": [
                            "frames": sentryFrames,
                        ],
                    ],
                ],
            ]
        }

        let eventBytes = try JSONSerialization.data(
            withJSONObject: eventPayload,
            options: [.sortedKeys, .withoutEscapingSlashes]
        )

        let envelopeHeader: [String: Any] = [
            "event_id": eventId,
            "dsn": dsn.dsnString,
            "sent_at": sentAtString,
        ]
        let itemHeader: [String: Any] = [
            "type": "event",
            "content_type": "application/json",
            "length": eventBytes.count,
        ]

        let envHeaderBytes = try JSONSerialization.data(
            withJSONObject: envelopeHeader,
            options: [.sortedKeys, .withoutEscapingSlashes]
        )
        let itemHeaderBytes = try JSONSerialization.data(
            withJSONObject: itemHeader,
            options: [.sortedKeys, .withoutEscapingSlashes]
        )

        var out = Data()
        out.append(envHeaderBytes)
        out.append(0x0A)
        out.append(itemHeaderBytes)
        out.append(0x0A)
        out.append(eventBytes)
        out.append(0x0A)
        return out
    }

    /// Uploads `report` using `dsn` and returns the structured upload result.
    public func send(
        dsn: SentryDsn,
        report: CrashReportRecord,
        flavor: BundleFlavor,
        osVersion: String,
        automatic: Bool
    ) async -> SentryUploadResult {
        guard let url = dsn.envelopeUrl else {
            return .failed("Invalid Sentry URL")
        }
        let envelope: Data
        do {
            envelope = try Self.buildEnvelope(
                dsn: dsn,
                report: report,
                flavor: flavor,
                osVersion: osVersion,
                automatic: automatic
            )
        } catch {
            return .failed("Failed to encode crash envelope")
        }
        guard envelope.count <= Self.maxEnvelopeBytes else {
            return .failed("Envelope exceeds \(Self.maxEnvelopeBytes) bytes")
        }
        return await transport.post(
            endpointUrl: url,
            authHeader: dsn.authHeader,
            envelopeBytes: envelope
        )
    }
}
