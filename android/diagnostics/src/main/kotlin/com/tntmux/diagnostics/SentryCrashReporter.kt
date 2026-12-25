package com.tntmux.diagnostics

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val SENTRY_CLIENT = "tntmux-android/1.0"
private const val SENTRY_CONNECT_TIMEOUT_MS = 10_000
private const val SENTRY_READ_TIMEOUT_MS = 10_000
private const val MAX_SENTRY_TRACE_CHARS = 24 * 1024
private const val MAX_SENTRY_ENVELOPE_BYTES = 128 * 1024

private val ASCII_ALNUM = Regex("""^[A-Za-z0-9]+$""")
private val ASCII_DIGITS = Regex("""^[0-9]+$""")
private val SAFE_PATH_SEGMENT = Regex("""^[A-Za-z0-9._~-]+$""")
private val JAVA_FRAME_PATTERN = Regex("""^at\s+([^\s(]+)\.([^.(\s]+)\(([^:)]+)(?::(-?\d+))?\)$""")
private val NATIVE_BUILD_ID_SUFFIX = Regex("""\s+\(BuildId:\s*([0-9a-fA-F]+)\)$""")
private val NATIVE_FRAME_PATTERN =
    Regex("""^#\d+\s+pc\s+([0-9a-fA-F]+)(?:\s+([^\s(]+))?(?:\s+\((.+)\))?$""")
private val FUNC_OFFSET_SUFFIX = Regex("""\+\d+$""")
private val VERSION_PATTERN = Regex("""^(.+?)\s+\(code\s+(\d+)\)$""")
private val CRASH_ID_TIMESTAMP = Regex("""^(\d{13})-""")
private val HEX_CHARS = Regex("""^[0-9a-fA-F]+$""")

/** Validated HTTPS Sentry or GlitchTip DSN parsed into its Envelope upload components. */
class SentryDsn(
    private val publicKey: String,
    private val host: String,
    private val port: Int?,
    private val pathPrefix: String,
    private val projectId: String,
) {
    private val authority: String
        get() = if (port != null) "$host:$port" else host

    /** Full Sentry Envelope upload endpoint URL. */
    val envelopeUrl: String
        get() = "https://$authority$pathPrefix/api/$projectId/envelope/"

    /** `X-Sentry-Auth` header carrying only the public write-only DSN key. */
    val authHeader: String
        get() = "Sentry sentry_version=7, sentry_client=$SENTRY_CLIENT, sentry_key=$publicKey"

    /** Normalized DSN string echoed inside the envelope header. */
    val dsnString: String
        get() = "https://$publicKey@$authority$pathPrefix/$projectId"
}

/**
 * Parses and strictly validates an HTTPS Sentry DSN
 * (`https://<key>@<host>[:<port>][/<path>]/<id>`). Returns null when blank, non-HTTPS, or
 * malformed.
 */
fun parseSentryDsn(raw: String): SentryDsn? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true)) return null
    if (uri.query != null || uri.fragment != null) return null
    val host = uri.host ?: return null
    val rawPort = uri.port
    if (rawPort != -1 && rawPort !in 1..65535) return null
    val rawUser = uri.rawUserInfo ?: return null
    val publicKey = rawUser.substringBefore(':')
    if (!ASCII_ALNUM.matches(publicKey)) return null
    val segments = uri.rawPath.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return null
    val projectId = segments.last()
    if (!ASCII_DIGITS.matches(projectId)) return null
    val prefixSegments = segments.dropLast(1)
    if (
        prefixSegments.any {
            it == "." || it == ".." || !SAFE_PATH_SEGMENT.matches(it)
        }
    ) {
        return null
    }
    val prefix = if (prefixSegments.isNotEmpty()) "/" + prefixSegments.joinToString("/") else ""
    return SentryDsn(
        publicKey = publicKey,
        host = host,
        port = rawPort.takeIf { it > 0 },
        pathPrefix = prefix,
        projectId = projectId,
    )
}

/** Result of uploading one sanitized Tier 1 crash report to Sentry. */
sealed interface SentryUploadResult {
    /** The server accepted the crash envelope. */
    data object Sent : SentryUploadResult

    /** The endpoint asked the client to back off (HTTP 429). */
    data class RateLimited(val retryAfterSeconds: Int?) : SentryUploadResult

    /** Network, TLS, or HTTP error prevented upload. */
    data class Failed(val message: String) : SentryUploadResult
}

/** Minimal HTTP transport abstraction for posting a Sentry envelope off the main thread. */
fun interface SentryTransport {
    fun post(endpointUrl: String, authHeader: String, envelopeBytes: ByteArray): SentryUploadResult
}

/** Standard `HttpURLConnection` transport with bounded timeouts and redirects off. */
object HttpSentryTransport : SentryTransport {
    override fun post(
        endpointUrl: String,
        authHeader: String,
        envelopeBytes: ByteArray,
    ): SentryUploadResult {
        var connection: HttpURLConnection? = null
        return try {
            val http =
                (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    instanceFollowRedirects = false
                    connectTimeout = SENTRY_CONNECT_TIMEOUT_MS
                    readTimeout = SENTRY_READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-sentry-envelope")
                    setRequestProperty("X-Sentry-Auth", authHeader)
                    setRequestProperty("User-Agent", SENTRY_CLIENT)
                    setFixedLengthStreamingMode(envelopeBytes.size)
                }
            connection = http
            http.outputStream.use { it.write(envelopeBytes) }
            val code = http.responseCode
            when {
                code / 100 == 2 -> SentryUploadResult.Sent
                code == 429 ->
                    SentryUploadResult.RateLimited(
                        http.getHeaderField("Retry-After")?.trim()?.toIntOrNull(),
                    )
                else -> SentryUploadResult.Failed("HTTP $code")
            }
        } catch (error: Exception) {
            SentryUploadResult.Failed(error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }
}

/**
 * Zero-SDK Sentry Envelope client. Uploads strictly sanitized Tier 1 crash reports from
 * [CrashStore] without third-party SDK dependencies, background threads, or Tier 2 setup details.
 */
class SentryCrashReporter(
    private val transport: SentryTransport = HttpSentryTransport,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Builds and uploads one Tier 1 crash envelope for [crashId]. Must run off the main thread. */
    fun send(
        dsn: SentryDsn,
        crashId: String,
        crashReportText: String,
        environment: DiagnosticEnvironment?,
        automatic: Boolean,
    ): SentryUploadResult {
        val payloadBytes =
            buildSentryEnvelope(
                dsn = dsn,
                crashId = crashId,
                crashReportText = crashReportText,
                environment = environment,
                automatic = automatic,
                sentAtMs = clock(),
            )
        if (payloadBytes.size > MAX_SENTRY_ENVELOPE_BYTES) {
            return SentryUploadResult.Failed("Envelope too large")
        }
        return transport.post(dsn.envelopeUrl, dsn.authHeader, payloadBytes)
    }
}

/**
 * Derives a deterministic 32-hex UUIDv4 Sentry `event_id` from [crashId] so retries of the same
 * local crash file deduplicate cleanly on the server.
 */
internal fun sentryEventIdForCrash(crashId: String): String {
    val digest =
        MessageDigest.getInstance("SHA-256").digest("tntmux-crash-v1:$crashId".toByteArray())
    val uuid = digest.copyOf(16)
    uuid[6] = ((uuid[6].toInt() and 0x0f) or 0x40).toByte()
    uuid[8] = ((uuid[8].toInt() and 0x3f) or 0x80).toByte()
    return buildString(32) {
        for (byte in uuid) {
            append(String.format(Locale.ROOT, "%02x", byte.toInt() and 0xff))
        }
    }
}

/**
 * Converts a GNU ELF BuildId hex string (>= 32 hex chars) into Sentry Symbolicator's little-endian
 * UUID-0 `debug_id` format.
 */
internal fun elfDebugId(codeId: String): String? {
    val hex = codeId.trim().lowercase(Locale.ROOT)
    if (hex.length < 32 || !HEX_CHARS.matches(hex)) return null
    val bytes = ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    val ordered =
        byteArrayOf(
            bytes[3],
            bytes[2],
            bytes[1],
            bytes[0],
            bytes[5],
            bytes[4],
            bytes[7],
            bytes[6],
            bytes[8],
            bytes[9],
            bytes[10],
            bytes[11],
            bytes[12],
            bytes[13],
            bytes[14],
            bytes[15],
        )
    fun hexSlice(range: IntRange): String =
        range.joinToString("") { String.format(Locale.ROOT, "%02x", ordered[it].toInt() and 0xff) }
    return "${hexSlice(0..3)}-${hexSlice(4..5)}-${hexSlice(6..7)}-${hexSlice(8..9)}-${hexSlice(10..15)}-0"
}

/** Builds a UTF-8 Sentry Envelope payload from one sanitized Tier 1 [CrashStore] report. */
fun buildSentryEnvelope(
    dsn: SentryDsn,
    crashId: String,
    crashReportText: String,
    environment: DiagnosticEnvironment?,
    automatic: Boolean,
    sentAtMs: Long,
): ByteArray {
    val parsed = parseStoredCrashReport(crashReportText)
    val eventId = sentryEventIdForCrash(crashId)
    val sentAt = Instant.ofEpochMilli(sentAtMs.coerceAtLeast(0L)).toString()
    val timestamp = resolveEventTimestamp(parsed.timestamp, crashId, sentAt)
    val kind = parsed.kind.ifEmpty { "crash" }
    val isNative = kind == "native"
    val (reportVersion, reportCode) = parseVersionHeader(parsed.version)
    val versionName = reportVersion.ifEmpty { environment?.versionName.orEmpty() }
    val versionCode = reportCode ?: environment?.versionCode?.takeIf { it > 0L }
    val release =
        when {
            versionName.isNotEmpty() && versionCode != null ->
                "com.tntmux@$versionName+$versionCode"
            versionName.isNotEmpty() -> "com.tntmux@$versionName"
            else -> null
        }
    val apiLabel = parsed.androidApi.ifEmpty { environment?.let { "API ${it.sdkInt}" }.orEmpty() }
    val archs = parsed.abis.ifEmpty { environment?.supportedAbis.orEmpty() }

    val nativePayload = if (isNative) buildNativeExceptionAndImages(parsed) else null
    val exceptionValues =
        when {
            isNative -> nativePayload!!.first
            kind == "jvm" -> buildJvmExceptionValues(parsed)
            else -> buildExitExceptionValues(kind, parsed)
        }
    val debugImages = nativePayload?.second

    val eventJson = buildJsonObject {
        put("event_id", eventId)
        put("timestamp", timestamp)
        put("platform", if (isNative) "native" else "java")
        put("level", if (kind == "anr") "error" else "fatal")
        if (release != null) put("release", release)
        if (versionCode != null) put("dist", versionCode.toString())
        put(
            "tags",
            buildJsonObject {
                put("crash_kind", sanitizeDiagnosticText(kind, 24))
                put("report_source", if (automatic) "auto" else "manual")
                if (apiLabel.isNotEmpty()) put("android_api", sanitizeDiagnosticText(apiLabel, 24))
                archs.firstOrNull()?.let { put("abi", sanitizeDiagnosticText(it, 24)) }
            },
        )
        put("exception", buildJsonObject { put("values", exceptionValues) })
        if (debugImages != null && debugImages.isNotEmpty()) {
            put("debug_meta", buildJsonObject { put("images", debugImages) })
        }
        if (parsed.breadcrumbs.isNotEmpty()) {
            put(
                "breadcrumbs",
                buildJsonObject {
                    put(
                        "values",
                        buildJsonArray {
                            for (line in parsed.breadcrumbs) {
                                add(
                                    buildJsonObject {
                                        put("category", "tntmux")
                                        put("level", "info")
                                        put("message", sanitizeDiagnosticText(line, 160))
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
        put(
            "contexts",
            buildJsonObject {
                put(
                    "os",
                    buildJsonObject {
                        put("name", "Android")
                        if (environment != null && environment.androidRelease.isNotEmpty()) {
                            put("version", sanitizeDiagnosticText(environment.androidRelease, 32))
                        }
                        if (apiLabel.isNotEmpty()) {
                            put("build", sanitizeDiagnosticText(apiLabel, 24))
                        }
                    },
                )
                put(
                    "device",
                    buildJsonObject {
                        if (environment != null && environment.deviceModel.isNotEmpty()) {
                            put("model", sanitizeDiagnosticText(environment.deviceModel, 80))
                        }
                        if (archs.isNotEmpty()) {
                            put(
                                "archs",
                                buildJsonArray {
                                    archs.forEach { add(sanitizeDiagnosticText(it, 24)) }
                                },
                            )
                        }
                    },
                )
                if (versionName.isNotEmpty()) {
                    put(
                        "app",
                        buildJsonObject {
                            put("app_version", sanitizeDiagnosticText(versionName, 40))
                            if (versionCode != null) put("app_build", versionCode.toString())
                        },
                    )
                }
                put(
                    "tntmux",
                    buildJsonObject {
                        if (parsed.processState.isNotEmpty()) {
                            put(
                                "process_state",
                                sanitizeDiagnosticText(
                                    parsed.processState,
                                    MAX_PROCESS_STATE_SUMMARY_BYTES,
                                ),
                            )
                        }
                        if (parsed.exitInfo.isNotEmpty()) {
                            put("exit", sanitizeDiagnosticText(parsed.exitInfo, 80))
                        }
                        if (parsed.thread.isNotEmpty()) {
                            put("thread", sanitizeDiagnosticText(parsed.thread, 40))
                        }
                        if (environment != null) {
                            put(
                                "workspace_phase",
                                sanitizeDiagnosticText(environment.workspacePhase, 24),
                            )
                            put("tile_count", environment.tileCount)
                        }
                    },
                )
            },
        )
        if (!isNative && parsed.traceLines.isNotEmpty()) {
            val rawTrace = parsed.traceLines.joinToString("\n")
            val boundedTrace =
                if (rawTrace.length <= MAX_SENTRY_TRACE_CHARS) rawTrace
                else rawTrace.substring(0, MAX_SENTRY_TRACE_CHARS) + "\n[truncated]"
            put("extra", buildJsonObject { put("trace", boundedTrace) })
        }
    }

    val eventString = Json.encodeToString(JsonObject.serializer(), eventJson)
    val eventByteLength = eventString.toByteArray(Charsets.UTF_8).size
    val envelopeHeader = buildJsonObject {
        put("event_id", eventId)
        put("dsn", dsn.dsnString)
        put("sent_at", sentAt)
    }
    val itemHeader = buildJsonObject {
        put("type", "event")
        put("content_type", "application/json")
        put("length", eventByteLength)
    }
    val payload = buildString {
        append(Json.encodeToString(JsonObject.serializer(), envelopeHeader)).append('\n')
        append(Json.encodeToString(JsonObject.serializer(), itemHeader)).append('\n')
        append(eventString).append('\n')
    }
    return payload.toByteArray(Charsets.UTF_8)
}

private class StoredCrashReport(
    val kind: String,
    val summary: String,
    val timestamp: String,
    val version: String,
    val androidApi: String,
    val abis: List<String>,
    val thread: String,
    val exitInfo: String,
    val description: String,
    val processState: String,
    val exceptionLines: List<String>,
    val breadcrumbs: List<String>,
    val traceLines: List<String>,
)

private fun parseStoredCrashReport(text: String): StoredCrashReport {
    var kind = ""
    var summary = ""
    var timestamp = ""
    var version = ""
    var androidApi = ""
    var abis: List<String> = emptyList()
    var thread = ""
    var exitInfo = ""
    var description = ""
    var processState = ""
    val exceptionLines = mutableListOf<String>()
    val breadcrumbs = mutableListOf<String>()
    val traceLines = mutableListOf<String>()
    var section = "header"

    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        when {
            section == "trace" -> traceLines.add(line)
            line == "Exception:" -> section = "exception"
            line.startsWith("Breadcrumbs (") -> section = "breadcrumbs"
            line == "Trace:" -> section = "trace"
            section == "exception" -> exceptionLines.add(line)
            section == "breadcrumbs" -> if (line.isNotBlank()) breadcrumbs.add(line.trim())
            line.startsWith("Kind: ") -> kind = line.removePrefix("Kind: ").trim()
            line.startsWith("Summary: ") -> summary = line.removePrefix("Summary: ").trim()
            line.startsWith("Timestamp: ") -> timestamp = line.removePrefix("Timestamp: ").trim()
            line.startsWith("Version: ") -> version = line.removePrefix("Version: ").trim()
            line.startsWith("Captured-by: ") -> version = line.removePrefix("Captured-by: ").trim()
            line.startsWith("Android: ") -> androidApi = line.removePrefix("Android: ").trim()
            line.startsWith("ABIs: ") ->
                abis =
                    line
                        .removePrefix("ABIs: ")
                        .split(',')
                        .map(String::trim)
                        .filter(String::isNotEmpty)
            line.startsWith("Thread: ") -> thread = line.removePrefix("Thread: ").trim()
            line.startsWith("Exit: ") -> exitInfo = line.removePrefix("Exit: ").trim()
            line.startsWith("Description: ") ->
                description = line.removePrefix("Description: ").trim()
            line.startsWith("Process state: ") ->
                processState = line.removePrefix("Process state: ").trim()
        }
    }
    return StoredCrashReport(
        kind = kind,
        summary = summary,
        timestamp = timestamp,
        version = version,
        androidApi = androidApi,
        abis = abis,
        thread = thread,
        exitInfo = exitInfo,
        description = description,
        processState = processState,
        exceptionLines = exceptionLines,
        breadcrumbs = breadcrumbs,
        traceLines = traceLines,
    )
}

private fun resolveEventTimestamp(
    headerTimestamp: String,
    crashId: String,
    fallback: String,
): String {
    if (headerTimestamp.isNotEmpty() && runCatching { Instant.parse(headerTimestamp) }.isSuccess) {
        return headerTimestamp
    }
    val epochMs = CRASH_ID_TIMESTAMP.find(crashId)?.groupValues?.get(1)?.toLongOrNull()
    return if (epochMs != null) Instant.ofEpochMilli(epochMs).toString() else fallback
}

private fun parseVersionHeader(raw: String): Pair<String, Long?> {
    if (raw.isEmpty()) return "" to null
    val match = VERSION_PATTERN.matchEntire(raw) ?: return raw to null
    return match.groupValues[1].trim() to match.groupValues[2].toLongOrNull()
}

private fun buildJvmExceptionValues(report: StoredCrashReport): JsonArray {
    val entries = mutableListOf<Triple<String, String, List<JsonObject>>>()
    var currentType = ""
    var currentMessage = ""
    var currentFrames = mutableListOf<JsonObject>()

    fun flush() {
        if (currentType.isNotEmpty()) {
            entries.add(Triple(currentType, currentMessage, currentFrames.toList()))
            currentType = ""
            currentMessage = ""
            currentFrames = mutableListOf()
        }
    }

    for (rawLine in report.exceptionLines) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed == "[truncated]" || trimmed.startsWith("... ")) continue
        if (trimmed.startsWith("at ")) {
            parseJavaFrame(trimmed)?.let(currentFrames::add)
            continue
        }
        flush()
        val header = trimmed.removePrefix("Caused by: ")
        val colon = header.indexOf(": ")
        if (colon >= 0) {
            currentType = sanitizeDiagnosticText(header.substring(0, colon), 120)
            currentMessage = sanitizeDiagnosticText(header.substring(colon + 2), 200)
        } else {
            currentType = sanitizeDiagnosticText(header, 120)
            currentMessage = ""
        }
    }
    flush()

    if (entries.isEmpty()) {
        entries.add(
            Triple(
                sanitizeDiagnosticText(report.summary.ifEmpty { "UnexpectedCrash" }, 80),
                sanitizeDiagnosticText(report.description, 200),
                emptyList(),
            ),
        )
    }

    // Sentry expects chained exceptions root-cause first, and stack frames oldest-first.
    return buildJsonArray {
        for ((type, value, frames) in entries.asReversed()) {
            add(
                buildJsonObject {
                    put("type", type)
                    if (value.isNotEmpty()) put("value", value)
                    put(
                        "mechanism",
                        buildJsonObject {
                            put("type", "uncaught_exception")
                            put("handled", false)
                        },
                    )
                    if (frames.isNotEmpty()) {
                        put(
                            "stacktrace",
                            buildJsonObject { put("frames", JsonArray(frames.asReversed())) },
                        )
                    }
                },
            )
        }
    }
}

private fun buildExitExceptionValues(kind: String, report: StoredCrashReport): JsonArray {
    val frames =
        if (kind == "anr") extractPrimaryThreadFrames(report.traceLines)
        else report.traceLines.mapNotNull { parseJavaFrame(it.trim()) }
    val type =
        if (kind == "anr") "ANR"
        else sanitizeDiagnosticText(report.summary.ifEmpty { "ApplicationExitCrash" }, 80)
    val value =
        sanitizeDiagnosticText(
            report.description.ifEmpty { report.summary.ifEmpty { type } },
            200,
        )
    return buildJsonArray {
        add(
            buildJsonObject {
                put("type", type)
                put("value", value)
                put(
                    "mechanism",
                    buildJsonObject {
                        put("type", "application_exit_info")
                        put("handled", false)
                    },
                )
                if (frames.isNotEmpty()) {
                    put(
                        "stacktrace",
                        buildJsonObject { put("frames", JsonArray(frames.asReversed())) },
                    )
                }
            },
        )
    }
}

/**
 * Extracts Java frames from only the `"main"` thread, or the first thread section when absent, so
 * Sentry does not flatten dozens of unrelated threads into one stacktrace.
 */
private fun extractPrimaryThreadFrames(traceLines: List<String>): List<JsonObject> {
    val mainIndex = traceLines.indexOfFirst { it.trimStart().startsWith("\"main\"") }
    val startIndex = if (mainIndex >= 0) mainIndex + 1 else 0
    val frames = mutableListOf<JsonObject>()
    for (i in startIndex until traceLines.size) {
        val trimmed = traceLines[i].trim()
        if (trimmed.isEmpty()) {
            if (frames.isNotEmpty()) break
            continue
        }
        if (trimmed.startsWith("\"") && (mainIndex >= 0 || frames.isNotEmpty())) break
        parseJavaFrame(trimmed)?.let(frames::add)
    }
    return frames
}

private fun buildNativeExceptionAndImages(report: StoredCrashReport): Pair<JsonArray, JsonArray> {
    var signal = ""
    val causes = mutableListOf<String>()
    val imageIndexByKey = LinkedHashMap<Pair<String, String>, Int>()
    val images = mutableListOf<JsonObject>()
    val frames = mutableListOf<JsonObject>()

    for (rawLine in report.traceLines) {
        val trimmed = rawLine.trim()
        when {
            trimmed.startsWith("Signal: ") -> signal = trimmed.removePrefix("Signal: ").trim()
            trimmed.startsWith("Cause: ") -> causes.add(trimmed.removePrefix("Cause: ").trim())
            trimmed.startsWith("#") -> {
                val buildIdMatch = NATIVE_BUILD_ID_SUFFIX.find(trimmed)
                val buildId = buildIdMatch?.groupValues?.get(1)?.lowercase(Locale.ROOT).orEmpty()
                val withoutBuildId =
                    if (buildIdMatch != null) trimmed.substring(0, buildIdMatch.range.first)
                    else trimmed
                val match = NATIVE_FRAME_PATTERN.matchEntire(withoutBuildId) ?: continue
                val relPc = match.groupValues[1].lowercase(Locale.ROOT)
                val fileName = match.groupValues[2]
                val funcSpec = match.groupValues[3]
                val funcName = FUNC_OFFSET_SUFFIX.replace(funcSpec, "")
                val debugId = elfDebugId(buildId)
                val imageIndex =
                    if (fileName.isNotEmpty() && debugId != null) {
                        imageIndexByKey.getOrPut(fileName to buildId) {
                            val idx = images.size
                            images.add(
                                buildJsonObject {
                                    put("type", "elf")
                                    put("code_id", buildId)
                                    put("debug_id", debugId)
                                    put("code_file", fileName)
                                    put("image_addr", "0x0")
                                },
                            )
                            idx
                        }
                    } else {
                        null
                    }
                frames.add(
                    buildJsonObject {
                        put("instruction_addr", "0x$relPc")
                        if (imageIndex != null) put("addr_mode", "rel:$imageIndex")
                        if (fileName.isNotEmpty()) put("package", fileName)
                        if (funcName.isNotEmpty()) put("function", funcName)
                        put(
                            "in_app",
                            fileName.contains("tntmux") || fileName.contains("jni_cb_term"),
                        )
                    },
                )
            }
        }
    }

    val rawSignal = signal.ifEmpty { report.summary.ifEmpty { "NativeCrash" } }
    val type = sanitizeDiagnosticText(rawSignal.substringBefore(' '), 48)
    val value =
        sanitizeDiagnosticText(
            causes.firstOrNull() ?: report.description.ifEmpty { rawSignal },
            200,
        )
    val exceptionValues = buildJsonArray {
        add(
            buildJsonObject {
                put("type", type)
                put("value", value)
                put(
                    "mechanism",
                    buildJsonObject {
                        put("type", "tombstone")
                        put("handled", false)
                    },
                )
                if (frames.isNotEmpty()) {
                    put(
                        "stacktrace",
                        buildJsonObject { put("frames", JsonArray(frames.asReversed())) },
                    )
                }
            },
        )
    }
    return exceptionValues to JsonArray(images)
}

private fun parseJavaFrame(trimmed: String): JsonObject? {
    val match = JAVA_FRAME_PATTERN.matchEntire(trimmed) ?: return null
    val module = sanitizeDiagnosticText(match.groupValues[1], 160)
    val function = sanitizeDiagnosticText(match.groupValues[2], 80)
    val fileName = sanitizeDiagnosticText(match.groupValues[3], 80)
    val lineNo = match.groupValues[4].toIntOrNull()?.takeIf { it > 0 }
    return buildJsonObject {
        put("module", module)
        put("function", function)
        put("filename", fileName)
        if (lineNo != null) put("lineno", lineNo)
        put("in_app", module.startsWith("com.tntmux"))
    }
}
