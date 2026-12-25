package com.tntmux.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tntmux.core.ui.PanelBody
import com.tntmux.core.ui.PanelSection

/** The app's public repository, which About links to. */
private const val SOURCE_CODE = "https://github.com/tntmux-app/tntmux"

/** Blank lines, one or more, between a document's paragraphs. */
private val PARAGRAPH_BREAK = Regex("\n{2,}")

/** Legal documents reachable from About. */
enum class AboutDocumentKind(val asset: String) {
    LICENSE("LICENSE"),
    THIRD_PARTY_NOTICES("THIRD_PARTY_NOTICES"),
}

/** Localized top-bar title for this legal document. */
@Composable
fun AboutDocumentKind.title(): String =
    when (this) {
        AboutDocumentKind.LICENSE -> stringResource(R.string.settings_mit_license)
        AboutDocumentKind.THIRD_PARTY_NOTICES ->
            stringResource(R.string.settings_third_party_notices)
    }

/** Splits a packaged plain-text document into paragraphs separated by blank lines. */
fun aboutDocumentParagraphs(text: String): List<String> = text.trimEnd().split(PARAGRAPH_BREAK)

private fun linkAction(openLink: (String) -> Unit): () -> Unit = { openLink(SOURCE_CODE) }

private fun documentAction(
    onOpenDocument: (AboutDocumentKind) -> Unit,
    kind: AboutDocumentKind,
): () -> Unit = { onOpenDocument(kind) }

private fun paragraphItems(paragraphs: List<String>): LazyListScope.() -> Unit = {
    items(paragraphs) { paragraph ->
        Text(paragraph, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Settings › About: the version, the MIT License, the source code, the third-party notices, and the
 * notes on tmux's and Tailscale's names.
 */
@Composable
fun AboutScreen(
    version: String,
    openLink: (String) -> Unit,
    onOpenDocument: (AboutDocumentKind) -> Unit,
) {
    PanelBody {
        Column {
            Text(
                stringResource(R.string.settings_tntmux),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                stringResource(R.string.settings_app_version, version),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        AboutSection(
            stringResource(R.string.settings_license),
            stringResource(R.string.settings_license_summary),
            stringResource(R.string.settings_mit_license),
            documentAction(onOpenDocument, AboutDocumentKind.LICENSE),
        )
        AboutSection(
            stringResource(R.string.settings_source_code),
            SOURCE_CODE,
            stringResource(R.string.settings_open_in_browser),
            linkAction(openLink),
        )
        AboutSection(
            stringResource(R.string.settings_third_party_software),
            stringResource(R.string.settings_third_party_summary),
            stringResource(R.string.settings_third_party_notices),
            documentAction(onOpenDocument, AboutDocumentKind.THIRD_PARTY_NOTICES),
        )
        PanelSection(stringResource(R.string.settings_trademarks)) {
            Text(
                stringResource(R.string.settings_tmux_trademark),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                stringResource(R.string.settings_tailscale_trademark),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun AboutSection(title: String, text: String, action: String, onClick: () -> Unit) {
    PanelSection(title) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(role = Role.Button, onClick = onClick)
                    .padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Text(
                action,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** Scrollable legal document opened from About, laid out one paragraph at a time. */
@Composable
fun AboutDocumentScreen(paragraphs: List<String>) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("About document"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = paragraphItems(paragraphs),
    )
}
