package com.tntmux.core.connections

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.HostConfig as CoreHostConfig
import java.util.UUID

/**
 * A saved host the core can't connect with until it's edited: no user, or no key for its SSH-key
 * sign-in.
 */
class UnusableHostSettings(message: String) : IllegalArgumentException(message)

/**
 * Android cannot inherit a meaningful remote SSH login from `$USER` or `$LOGNAME`. Host records
 * accepted by [HostValidator] therefore always carry an explicit user across the FFI boundary. A
 * password host's saved password never does: the core asks [AppCredentials] for it by the host's
 * id.
 */
fun SavedHost.toCoreHostConfig(): CoreHostConfig =
    CoreHostConfig(
        name = address,
        port = port.toUShort(),
        user = user ?: throw UnusableHostSettings("Android hosts require an explicit SSH user"),
        allowDeviceKey = authFlavor == AuthFlavor.PASSWORD,
        passwordId = if (authFlavor == AuthFlavor.PASSWORD) id else null,
        keyId =
            if (authFlavor == AuthFlavor.SSH_KEY) {
                keyId ?: throw UnusableHostSettings("Choose an SSH key for this host")
            } else {
                null
            },
    )

private val deviceKeySuffixPattern = Regex("[0-9a-f]{8}")

/**
 * POSIX sh command the user pastes into a host shell to authorize the app's device key. The app
 * never writes remote files itself; the unique temp filename keeps concurrent or repeated pastes
 * from clobbering each other.
 */
fun deviceKeyInstallCommand(
    publicKeyLine: String,
    randomSuffix: () -> String = { UUID.randomUUID().toString().replace("-", "").take(8) },
): String {
    require(
        publicKeyLine.startsWith("ssh-ed25519 ") &&
            '\n' !in publicKeyLine &&
            '\r' !in publicKeyLine,
    ) {
        "Invalid device public key"
    }
    val suffix = randomSuffix()
    require(deviceKeySuffixPattern.matches(suffix)) { "Invalid device key filename suffix" }
    val fileName = "tntmux-device-$suffix.pub"
    // The key is appended only when no line of authorized_keys is already exactly it, so a second
    // paste adds
    // nothing. Before appending, a file whose last line lacks its newline gets one, as ssh-copy-id
    // does, so the key
    // can't join an existing key's line. POSIX sh (a heredoc and brace groups), which fish doesn't
    // take: the copy
    // notice says so.
    return "umask 077; mkdir -p ~/.ssh && cat > ~/$fileName <<'EOF' && " +
        "{ grep -qxF -f ~/$fileName ~/.ssh/authorized_keys 2>/dev/null || " +
        "{ { [ ! -s ~/.ssh/authorized_keys ] || [ -z \"\$(tail -c1 ~/.ssh/authorized_keys)\" ] || " +
        "echo >> ~/.ssh/authorized_keys; } && cat ~/$fileName >> ~/.ssh/authorized_keys; }; } && " +
        "chmod 600 ~/.ssh/authorized_keys && rm ~/$fileName && echo 'TNTmux device key installed'\n" +
        "$publicKeyLine\n" +
        "EOF"
}
