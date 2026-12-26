package com.tntmux.app.smoke

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeoutException
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the minified app as a person would: through the screen, from its own process. It adds the
 * harness host, pins the key it presents, opens a tmux session, and runs a command in it; then it
 * sends the app to the background and back. Each step needs code that R8 could remove or change,
 * such as the JNI callbacks termlib's native code looks up, or the bindings JNA reads by
 * reflection. The accessibility tree carries no terminal text, so the command renames its tmux
 * window, and the test reads the name on the tile.
 *
 * `scripts/android/run-device-tests.sh` passes the harness: `smokeAddress`, `smokePort`,
 * `smokeUser`, `smokePassword`, and the fingerprint of the host key it presents,
 * `smokeFingerprint`. Without them the test is skipped, which the device suite fails.
 */
@RunWith(AndroidJUnit4::class)
class MinifiedAppSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments: Bundle = InstrumentationRegistry.getArguments()

    @Test
    fun theMinifiedAppRunsACommandInATmuxSessionAndKeepsItInTheBackground() {
        val address = arguments.getString("smokeAddress")
        assumeTrue(
            "needs the harness: run it through scripts/android/run-device-tests.sh",
            address != null,
        )
        val port = checkNotNull(arguments.getString("smokePort"))
        val user = checkNotNull(arguments.getString("smokeUser"))
        val password = checkNotNull(arguments.getString("smokePassword"))
        val fingerprint = checkNotNull(arguments.getString("smokeFingerprint"))

        // The foreground service's notification would ask first, in a dialog outside the app.
        shell("pm grant $APP android.permission.POST_NOTIFICATIONS")
        launch()
        act(labeled("Virtual desktop"), "Open workspace menu")
        click("Connections")
        click("Add host")
        click("Password (device key tried first)")
        type(field("Name"), "Harness")
        type(field("Host or MagicDNS name"), checkNotNull(address))
        type(field("SSH port"), port)
        type(field("SSH user"), user)
        type(field("SSH password"), password)
        click("Save")
        // The first contact shows the key the harness presents.
        click("Open sessions for Harness")
        labeled("Fingerprint: $fingerprint")
        click("Pin & connect")
        // The first connection, which the pin lets through, lists the host's sessions and offers
        // creating the first session inline.
        waitUntil("the host's sessions", 60_000) {
            val labels = appNodes().map { it.label }.toSet()
            "Session list" in labels && "Loading sessions" !in labels
        }
        click("+ New session…")
        type(field("Session name"), "smoke")
        click("Create session")

        tap(labeled("Live terminal", 60_000))
        // The shell computes the name, so the tile shows it only once the command has run.
        shell("input text tmux%srename-window%smarker-\$((6*7))")
        shell("input keyevent KEYCODE_ENTER")
        labeled(TILE)

        shell("input keyevent KEYCODE_HOME")
        waitUntil("the app leaves the screen") { appNodes().none() }
        launch()
        waitUntil("the live tile again") {
            val labels = appNodes().map { it.label }.toSet()
            TILE in labels && "Live terminal" in labels
        }
    }

    private fun launch() {
        shell("am start -W -n $APP/com.tntmux.MainActivity")
    }

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().readText()
        }

    /** The app's windows' nodes, as a screen reader sees them. */
    private fun appNodes(): Sequence<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        val service = automation.serviceInfo
        val flags =
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        if ((service.flags and flags) != flags) {
            service.flags = service.flags or flags
            automation.serviceInfo = service
        }
        return automation.windows
            .asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { it.root }
            .filter { it.packageName?.toString() == APP }
            .flatMap { it.subtree() }
    }

    private fun waitFor(
        timeoutMillis: Long = 20_000,
        find: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitUntil("a matching node", timeoutMillis) {
            found = appNodes().firstOrNull(find)
            found != null
        }
        return checkNotNull(found)
    }

    /**
     * Polls the screen until [done], since the app's state is out of the test's process. The app
     * answers each read of its screen on its UI thread, so the polls leave it time to work between
     * them.
     */
    private fun waitUntil(what: String, timeoutMillis: Long = 20_000, done: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (!done()) {
            if (SystemClock.uptimeMillis() > deadline) {
                val shown =
                    appNodes()
                        .mapNotNull { it.description ?: it.text?.toString() }
                        .take(40)
                        .toList()
                throw AssertionError("No $what in ${timeoutMillis / 1000} s. The app shows $shown.")
            }
            SystemClock.sleep(POLL_MILLIS)
        }
    }

    /** The node a screen reader reads as [label]. */
    private fun labeled(label: String, timeoutMillis: Long = 20_000) =
        waitFor(timeoutMillis) { it.label == label }

    /** The text field whose label reads [label]. */
    private fun field(label: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitUntil("editable $label") {
            found =
                appNodes()
                    .filter { it.label == label }
                    .mapNotNull { node -> node.ancestors().firstOrNull { it.isEditable } }
                    .firstOrNull()
            found != null
        }
        return checkNotNull(found)
    }

    /**
     * Taps the middle of the node on the screen, for a view that takes touches but no accessibility
     * click.
     */
    private fun tap(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        settle()
    }

    /** Waits for an enabled control holding [label] and clicks it. */
    private fun click(label: String) {
        waitUntil("enabled $label to take a click") {
            appNodes()
                .filter { it.label == label }
                .mapNotNull { node ->
                    node.ancestors().firstOrNull { it.isClickable }?.takeIf { it.isEnabled }
                }
                .any { control -> control.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        }
        settle()
    }

    private fun act(node: AccessibilityNodeInfo, label: String) {
        val action =
            checkNotNull(node.actionList.firstOrNull { it.label?.toString() == label }) {
                "${node.label} has no action $label"
            }
        check(node.performAction(action.id)) { "${node.label} did not $label" }
        settle()
    }

    private fun type(node: AccessibilityNodeInfo, text: String) {
        val arguments =
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
        check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            "${node.label} took no text"
        }
        settle()
    }

    /**
     * Waits for the screen to stop changing after an action, or 3 s at most: a moving control can
     * drop a click.
     */
    private fun settle() {
        try {
            instrumentation.uiAutomation.waitForIdle(300, 3_000)
        } catch (_: TimeoutException) {}
    }

    private companion object {
        const val APP = "com.tntmux.dev"
        const val POLL_MILLIS = 500L

        /** The tile once the command has renamed its window, as a screen reader reads it. */
        const val TILE = "marker-42, Harness"
    }
}

private val AccessibilityNodeInfo.description: String?
    get() = contentDescription?.toString()

/** The node's own words: its description, its hint, or its text, as a screen reader reads them. */
private val AccessibilityNodeInfo.label: String?
    get() = description ?: hintText?.toString() ?: text?.toString()

/**
 * The node and the ancestors above it, each parent read afresh. Refreshing a node bypasses
 * UiAutomation's cache without updating it, so `parent` can otherwise return a stale inactive
 * control when Compose sends no change events.
 */
private fun AccessibilityNodeInfo.ancestors(): Sequence<AccessibilityNodeInfo> =
    generateSequence(this) { it.parent?.takeIf(AccessibilityNodeInfo::refresh) }

/**
 * The node and the nodes under it, each read afresh. A UiAutomation caches the nodes it reads, and
 * Compose may send it no change events, so a cached node can show a screen the app has left.
 */
private fun AccessibilityNodeInfo.subtree(): Sequence<AccessibilityNodeInfo> = sequence {
    if (!refresh()) return@sequence
    yield(this@subtree)
    for (index in 0 until childCount) getChild(index)?.let { yieldAll(it.subtree()) }
}
