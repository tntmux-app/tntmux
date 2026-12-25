package com.tntmux.diagnostics

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.roundToInt

private const val MAX_DIAGNOSTIC_TEXT_CHARS = 80
private const val SHARE_DIRECTORY = "diagnostics"
private const val SHARE_FILE_NAME = "tntmux-bug-report.txt"
private const val SHARE_TOKEN_BYTES = 16
private const val SHARE_FILE_TTL_MILLIS = 30 * 60_000L

/** Maximum UTF-8 report size shared inline before attaching a transient cache file. */
const val DIAGNOSTIC_SHARE_FILE_THRESHOLD_BYTES = 200 * 1024
private val ANSI_ESCAPE =
    Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\))""")
private val SHARE_TOKEN_RANDOM = SecureRandom()
private val SECRET_MARKERS =
    listOf(
        "-----begin ",
        "tskey-",
        "ssh-rsa ",
        "ssh-ed25519 ",
        "sk-ssh-ed25519",
        "ssh-dss ",
        "ecdsa-sha2-",
        "sk-ecdsa-sha2-",
    )

/** Default PII-free environment header included in every diagnostic and bug report (Tier 1). */
class DiagnosticEnvironment(
    val versionName: String,
    val versionCode: Long,
    val androidRelease: String,
    val sdkInt: Int,
    val deviceModel: String,
    val supportedAbis: List<String>,
    val refreshRateHz: Int?,
    val platformState: PlatformState?,
    val tileCount: Int,
    val workspacePhase: String,
)

/**
 * Export-time-only host metadata included when the user opts in to setup details (Tier 2). Never
 * carries credentials, private keys, Tailscale tokens, or host addresses.
 */
class DiagnosticHostDetail(
    val alias: String,
    val port: Int,
    val authFlavor: String,
)

/**
 * Export-time-only tile metadata included when the user opts in to setup details (Tier 2). Never
 * carries terminal screen text, scrollback, clipboard contents, or keystrokes.
 */
class DiagnosticTileDetail(
    val sessionName: String?,
    val windowName: String?,
    val activeProgram: String?,
    val state: String,
    val grid: String?,
)

/**
 * Export-time-only IME and input preference metadata included when the user opts in (Tier 2). Never
 * carries typed characters or composing text.
 */
class DiagnosticImeDetail(
    val defaultImePackage: String?,
    val keyboardSuggestions: Boolean,
    val keysWithoutKeyboard: Boolean,
    val recognizePrograms: Boolean,
)

/** Opt-in Tier 2 setup details assembled only during bug-report export and never persisted. */
class DiagnosticSetupDetails(
    val hosts: List<DiagnosticHostDetail>,
    val tiles: List<DiagnosticTileDetail>,
    val ime: DiagnosticImeDetail,
)

/** Combines manufacturer and model without duplicating a shared manufacturer prefix. */
internal fun formatDeviceModel(manufacturer: String?, model: String?): String {
    val cleanManufacturer = sanitizeDiagnosticText(manufacturer.orEmpty(), 40)
    val cleanModel = sanitizeDiagnosticText(model.orEmpty(), 60)
    return when {
        cleanModel.isEmpty() -> cleanManufacturer.ifEmpty { "unknown" }
        cleanManufacturer.isEmpty() ||
            cleanModel.startsWith(cleanManufacturer, ignoreCase = true) -> cleanModel
        else -> "$cleanManufacturer $cleanModel"
    }
}

/**
 * Strips escape sequences and control characters, redacts accidental secret-shaped values, and
 * bounds [value] to a single display-safe line.
 */
internal fun sanitizeDiagnosticText(
    value: String,
    maxChars: Int = MAX_DIAGNOSTIC_TEXT_CHARS,
): String {
    val stripped = ANSI_ESCAPE.replace(value, "")
    val out = StringBuilder(stripped.length.coerceAtMost(maxChars + 1))
    var pendingSpace = false
    for (ch in stripped) {
        if (ch.isWhitespace() || ch.code < 0x20 || ch.code in 0x7f..0x9f) {
            if (out.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.append(ch)
        }
    }
    val normalized = out.toString()
    if (normalized.isEmpty()) return ""
    val lower = normalized.lowercase(Locale.ROOT)
    if (SECRET_MARKERS.any { lower.contains(it) }) return "[redacted]"
    if (normalized.length <= maxChars) return normalized
    var cut = (maxChars - 1).coerceAtLeast(0)
    if (cut > 0 && Character.isHighSurrogate(normalized[cut - 1])) cut--
    return normalized.substring(0, cut) + "…"
}

internal fun supportedDiagnosticAbis(): List<String> =
    Build.SUPPORTED_ABIS.orEmpty().map { sanitizeDiagnosticText(it, 24) }.filter { it.isNotEmpty() }

/** Collects the PII-free [DiagnosticEnvironment] for the running app and device. */
fun collectDiagnosticEnvironment(
    context: Context,
    versionName: String?,
    tileCount: Int,
    workspacePhase: String,
    platformState: PlatformState?,
): DiagnosticEnvironment {
    val packageVersion = readPackageVersion(context)
    val resolvedVersionName = versionName ?: packageVersion.first
    val refreshRateHz = readDisplayRefreshRateHz(context)
    return DiagnosticEnvironment(
        versionName = resolvedVersionName,
        versionCode = packageVersion.second,
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
        deviceModel = formatDeviceModel(Build.MANUFACTURER, Build.MODEL),
        supportedAbis = supportedDiagnosticAbis(),
        refreshRateHz = refreshRateHz,
        platformState = platformState,
        tileCount = tileCount.coerceAtLeast(0),
        workspacePhase = workspacePhase,
    )
}

@Suppress("DEPRECATION")
internal fun readPackageVersion(context: Context): Pair<String, Long> = runCatching {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val code =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()
    info.versionName.orEmpty() to code
}
    .getOrDefault("" to 0L)

/** Returns the package's last install or update time in epoch ms, or 0 if unavailable. */
@Suppress("DEPRECATION")
fun readPackageLastUpdateTime(context: Context): Long = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
}
    .getOrDefault(0L)

private fun readDisplayRefreshRateHz(context: Context): Int? = runCatching {
    val manager = context.getSystemService(DisplayManager::class.java)
    manager?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate?.roundToInt()?.takeIf {
        it > 0
    }
}
    .getOrNull()

/** Returns the default IME's package name (without service class or user text), or null. */
fun readDefaultImePackage(context: Context): String? = runCatching {
    val raw =
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD,
        )
    raw?.substringBefore('/')?.let { sanitizeDiagnosticText(it, 80) }?.ifEmpty { null }
}
    .getOrNull()

/** Returns whether [report] exceeds Android's inline `Intent.EXTRA_TEXT` budget. */
fun exceedsInlineShareLimit(
    report: String,
    thresholdBytes: Int = DIAGNOSTIC_SHARE_FILE_THRESHOLD_BYTES,
): Boolean {
    if (report.length * 3L <= thresholdBytes) return false
    return report.toByteArray(Charsets.UTF_8).size > thresholdBytes
}

/** Removes expired transient share attachments from `cacheDir/diagnostics/`. */
fun pruneStaleDiagnosticShareFiles(
    cacheDir: File,
    nowMillis: Long = System.currentTimeMillis(),
    maxAgeMillis: Long = SHARE_FILE_TTL_MILLIS,
) {
    val root = File(cacheDir, SHARE_DIRECTORY)
    val entries = root.listFiles() ?: return
    val cutoff = nowMillis - maxAgeMillis
    for (entry in entries) {
        if (entry.lastModified() < cutoff) entry.deleteRecursively()
    }
}

/**
 * Writes [report] atomically into a fresh unguessable subdirectory under `cacheDir/diagnostics/` so
 * each oversized share receives a distinct `FileProvider` URI and never aliases a prior share's
 * read grant. Android never backs up cache files.
 */
fun writeDiagnosticShareFile(cacheDir: File, report: String): File {
    pruneStaleDiagnosticShareFiles(cacheDir)
    val root = File(cacheDir, SHARE_DIRECTORY)
    if (!root.exists()) root.mkdirs()
    val tokenBytes = ByteArray(SHARE_TOKEN_BYTES)
    SHARE_TOKEN_RANDOM.nextBytes(tokenBytes)
    val token = tokenBytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    val shareDir = File(root, token)
    if (!shareDir.mkdirs()) throw IOException("Failed to create diagnostic share directory")
    val temp = File(shareDir, "$SHARE_FILE_NAME.tmp")
    val target = File(shareDir, SHARE_FILE_NAME)
    try {
        temp.writeText(report, Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    } catch (error: Throwable) {
        shareDir.deleteRecursively()
        throw error
    }
}

/** Deletes a transient share attachment and its per-share directory if share dispatch aborts. */
fun deleteDiagnosticShareFile(file: File) {
    val parent = file.parentFile
    if (parent != null && parent.parentFile?.name == SHARE_DIRECTORY) {
        parent.deleteRecursively()
    } else {
        file.delete()
    }
}

/**
 * Formats an actionable bug report. Tier 1 (all sections except [setupDetails]) contains only
 * PII-free environment, telemetry, breadcrumb, and warning data. Tier 2 ([setupDetails]) is
 * appended only when the user explicitly opts in at export time.
 */
fun formatDiagnosticReport(
    environment: DiagnosticEnvironment,
    energySummary: DiagnosticEnergySummary?,
    breadcrumbs: BreadcrumbSnapshot,
    warnings: List<String>,
    setupDetails: DiagnosticSetupDetails?,
): String = buildString {
    val cleanVersion = sanitizeDiagnosticText(environment.versionName, 40).ifEmpty { "unknown" }
    append("TNTmux ").append(cleanVersion)
    if (environment.versionCode > 0L) {
        append(" (code ").append(environment.versionCode).append(')')
    }
    appendLine()
    val release = sanitizeDiagnosticText(environment.androidRelease, 24)
    if (release.isNotEmpty()) {
        appendLine("Android $release (API ${environment.sdkInt})")
    } else {
        appendLine("Android API ${environment.sdkInt}")
    }
    appendLine(
        "Device: ${sanitizeDiagnosticText(environment.deviceModel, 80).ifEmpty { "unknown" }}",
    )
    if (environment.supportedAbis.isNotEmpty()) {
        appendLine("ABIs: ${environment.supportedAbis.joinToString(", ")}")
    }
    environment.refreshRateHz?.let { appendLine("Display: $it Hz") }
    appendLine(
        "Workspace: phase=${sanitizeDiagnosticText(environment.workspacePhase, 24).ifEmpty { "unknown" }} " +
            "tiles=${environment.tileCount}",
    )
    environment.platformState?.let { platform ->
        appendLine(
            "Platform: bucket=${platform.standbyBucket ?: "-"} " +
                "bg_restricted=${platform.backgroundRestricted ?: "-"} " +
                "exempt=${platform.batteryOptimizationExempt ?: "-"} " +
                "vpn=${platform.vpn ?: "-"}",
        )
    }
    if (energySummary != null && energySummary.lines.isNotEmpty()) {
        appendLine("Telemetry")
        energySummary.lines.forEach { appendLine(it) }
    }
    if (breadcrumbs.lines.isNotEmpty()) {
        appendLine(
            if (breadcrumbs.dropped > 0)
                "Breadcrumbs (${breadcrumbs.lines.size}, dropped ${breadcrumbs.dropped})"
            else "Breadcrumbs (${breadcrumbs.lines.size})",
        )
        breadcrumbs.lines.forEach { appendLine(it) }
    }
    appendLine("Diagnostics (elapsed seconds)")
    warnings.forEach { appendLine(it) }
    if (setupDetails != null) {
        appendLine("Setup details (opt-in)")
        val ime = setupDetails.ime
        val imePackage =
            sanitizeDiagnosticText(ime.defaultImePackage.orEmpty(), 80).ifEmpty { "unknown" }
        appendLine(
            "IME: package=$imePackage " +
                "suggestions=${ime.keyboardSuggestions} " +
                "keys_without_keyboard=${ime.keysWithoutKeyboard} " +
                "recognize_programs=${ime.recognizePrograms}",
        )
        appendLine("Hosts (${setupDetails.hosts.size})")
        setupDetails.hosts.forEach { host ->
            val alias = sanitizeDiagnosticText(host.alias).ifEmpty { "unnamed" }
            val auth = sanitizeDiagnosticText(host.authFlavor, 32).ifEmpty { "unknown" }
            appendLine("  - $alias port=${host.port} auth=$auth")
        }
        appendLine("Tiles (${setupDetails.tiles.size})")
        setupDetails.tiles.forEach { tile ->
            append("  - state=")
            append(sanitizeDiagnosticText(tile.state, 32).ifEmpty { "unknown" })
            appendDiagnosticField("session", tile.sessionName)
            appendDiagnosticField("window", tile.windowName)
            appendDiagnosticField("program", tile.activeProgram)
            appendDiagnosticField("grid", tile.grid, 24)
            appendLine()
        }
    }
}

private fun StringBuilder.appendDiagnosticField(
    name: String,
    raw: String?,
    maxChars: Int = MAX_DIAGNOSTIC_TEXT_CHARS,
) {
    if (raw == null) return
    val clean = sanitizeDiagnosticText(raw, maxChars)
    if (clean.isEmpty()) return
    append(' ').append(name).append('=').append(clean)
}
