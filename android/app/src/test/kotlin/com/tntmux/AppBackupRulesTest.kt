package com.tntmux

import org.junit.Assert.assertEquals
import org.junit.Test

class AppBackupRulesTest {
    @Test
    fun secretFilesStayOutOfBackupsAndDeviceTransfers() {
        // The Keystore keys that open them never leave the phone, the old plain device key must
        // not either, and local diagnostics stay on-device.
        val secrets =
            setOf("datastore/secrets.json", "datastore/ssh_keys.json", "ssh/", "diagnostics/")
        fun excluded(file: String, section: String): Set<String> {
            val document =
                javax.xml.parsers.DocumentBuilderFactory.newInstance()
                    .newDocumentBuilder()
                    .parse(java.io.File("src/main/res/xml/$file"))
            val parent = document.getElementsByTagName(section).item(0) as org.w3c.dom.Element
            val excludes = parent.getElementsByTagName("exclude")
            return (0 until excludes.length)
                .map { excludes.item(it) as org.w3c.dom.Element }
                .filter { it.getAttribute("domain") == "file" }
                .map { it.getAttribute("path") }
                .toSet()
        }
        for ((file, section) in
            listOf(
                "backup_rules.xml" to "full-backup-content",
                "data_extraction_rules.xml" to "cloud-backup",
                "data_extraction_rules.xml" to "device-transfer",
            )) {
            val missing = secrets - excluded(file, section)
            assertEquals("$file $section", emptySet<String>(), missing)
        }
    }

    @Test
    fun diagnosticFileProviderExposesOnlyTransientDiagnosticsCache() {
        val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val pathsDoc = builder.parse(java.io.File("src/main/res/xml/file_paths.xml"))
        val children = pathsDoc.documentElement.childNodes
        val entries = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until children.length) {
            val element = children.item(i) as? org.w3c.dom.Element ?: continue
            entries.add(
                Triple(
                    element.tagName,
                    element.getAttribute("name"),
                    element.getAttribute("path"),
                ),
            )
        }
        assertEquals(listOf(Triple("cache-path", "diagnostics", "diagnostics/")), entries)

        val manifestDoc = builder.parse(java.io.File("src/main/AndroidManifest.xml"))
        val providers = manifestDoc.getElementsByTagName("provider")
        assertEquals(1, providers.length)
        val provider = providers.item(0) as org.w3c.dom.Element
        assertEquals("androidx.core.content.FileProvider", provider.getAttribute("android:name"))
        assertEquals("false", provider.getAttribute("android:exported"))
        assertEquals("true", provider.getAttribute("android:grantUriPermissions"))
    }
}
