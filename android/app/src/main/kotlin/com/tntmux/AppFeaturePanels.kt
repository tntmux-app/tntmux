package com.tntmux

import android.content.Context
import android.content.res.AssetManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.feature.desktop.DesktopPanels
import com.tntmux.feature.hostkeys.HostKeyHardFail
import com.tntmux.feature.hostkeys.SignInPrompt
import com.tntmux.feature.hostkeys.TrustPromptDialog
import com.tntmux.feature.hosts.HostKeyPicker
import com.tntmux.feature.keys.KeyImportActions
import com.tntmux.feature.keys.SshKeyPicker
import com.tntmux.feature.keys.SshKeysUi
import com.tntmux.feature.settings.ExtraKeysEditor

internal object AppHostTrustUi : HostTrustUi {
    @Composable
    override fun firstContact(state: TrustPromptState, onAccept: () -> Unit, onCancel: () -> Unit) {
        TrustPromptDialog(state, onAccept, onCancel)
    }

    @Composable
    override fun hardFailure(
        state: HostKeyFailureState,
        onBack: () -> Unit,
        onHostSettings: () -> Unit,
    ) {
        HostKeyHardFail(state, onBack, onHostSettings)
    }

    @Composable
    override fun signIn(url: String, modifier: Modifier) {
        SignInPrompt(url, modifier)
    }
}

internal val appDesktopPanels =
    DesktopPanels(
        extraKeys = { settings, saved, close -> ExtraKeysEditor(settings, saved, close) },
        trust = AppHostTrustUi,
    )

// Every build's manifest has a version name. The flags overload requires API 33.
@Suppress("DEPRECATION")
internal fun Context.versionName(): String =
    packageManager.getPackageInfo(packageName, 0).versionName!!

internal fun AssetManager.readAboutDocument(asset: String): String {
    val stream = open(asset)
    try {
        return stream.reader().readText()
    } finally {
        stream.close()
    }
}

internal fun appHostKeyPicker(
    keys: SshKeysUi,
    actions: KeyImportActions?,
): HostKeyPicker =
    object : HostKeyPicker {
        @Composable
        override fun show(
            chosen: String?,
            error: String?,
            enabled: Boolean,
            onChoose: (String) -> Unit,
        ) {
            SshKeyPicker(keys, chosen, error, enabled, onChoose, actions)
        }
    }
