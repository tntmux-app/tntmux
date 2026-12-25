package com.tntmux

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.feature.desktop.DesktopView
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal typealias MainActivityRule = AndroidComposeTestRule<*, MainActivity>

/**
 * Replaces MainActivity's content with [content], as a test does to show one screen. That content
 * is a View tree rather than a ComposeView, so `setContent` builds a new ComposeView and must run
 * on the main thread.
 */
internal fun MainActivityRule.setActivityContent(content: @Composable () -> Unit) {
    runOnUiThread { activity.setContent(content = content) }
}

private fun View.subtree(): Sequence<View> = sequence {
    yield(this@subtree)
    if (this@subtree is ViewGroup) {
        for (index in 0 until childCount) yieldAll(getChildAt(index).subtree())
    }
}

/** Returns the desktop when the activity shows it. Call on the main thread. */
private fun MainActivityRule.shownDesktop(): DesktopView? =
    activity.window.decorView.subtree().filterIsInstance<DesktopView>().firstOrNull(View::isShown)

/** Returns whether the activity shows the desktop. */
internal fun MainActivityRule.desktopShown(): Boolean = runOnUiThread { shownDesktop() != null }

/** Returns the surface size, including the areas behind the keyboard and overlays. */
internal fun MainActivityRule.desktopSurfaceSize(): Pair<Int, Int> = runOnUiThread {
    val surface = checkNotNull(shownDesktop()).subtree().filterIsInstance<SurfaceView>().single()
    surface.width to surface.height
}

internal val AccessibilityNodeInfo.description: String?
    get() = contentDescription?.toString()

internal val AccessibilityNodeInfo.screenBounds: Rect
    get() = Rect().also(::getBoundsInScreen)

internal fun AccessibilityNodeInfo.children(): Sequence<AccessibilityNodeInfo> =
    (0 until childCount).asSequence().mapNotNull(::getChild)

internal fun AccessibilityNodeInfo.subtree(): Sequence<AccessibilityNodeInfo> = sequence {
    yield(this@subtree)
    for (child in children()) yieldAll(child.subtree())
}

/** Returns the nodes Android exposes to a screen reader in the app's window. */
internal fun desktopAccessibilityRoot(): AccessibilityNodeInfo? {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val automation = instrumentation.uiAutomation
    val service = automation.serviceInfo
    val flags =
        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    if ((service.flags and flags) != flags) {
        service.flags = service.flags or flags
        automation.serviceInfo = service
    }
    val packageName = instrumentation.targetContext.packageName
    return automation.windows
        .asSequence()
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .mapNotNull { it.root }
        .filter { it.packageName?.toString() == packageName }
        .firstNotNullOfOrNull { root ->
            root.subtree().firstOrNull { it.description == "Virtual desktop" }
        }
}

internal fun AccessibilityNodeInfo.focusedTile(): AccessibilityNodeInfo? =
    children().singleOrNull { it.isSelected }

/**
 * Returns the selected live accessibility node for the tile that owns the requested host and
 * session.
 */
internal fun MainActivityRule.liveSessionTile(
    desktop: AccessibilityNodeInfo,
    collection: CollectionCoordinator,
    host: SavedHost,
    sessionId: ULong,
): AccessibilityNodeInfo? {
    val tileId =
        runOnUiThread {
            val saved = collection.state.value.saved ?: return@runOnUiThread null
            saved.tiles
                .firstOrNull {
                    it.id == saved.focusedTileId &&
                        it.hostId == host.id &&
                        it.sessionId == sessionId &&
                        collection.controller(it.id)?.state?.value is TerminalUiState.Live
                }
                ?.id
        } ?: return null
    if (!desktop.refresh()) return null
    val tile =
        desktop.children().singleOrNull {
            AccessibilityNodeInfoCompat.wrap(it).uniqueId == "tile:$tileId"
        } ?: return null
    return tile.takeIf {
        it.refresh() &&
            it.isSelected &&
            it.children().any { child -> child.refresh() && child.description == "Live terminal" }
    }
}

/** Returns the focused tile's node, if the desktop exposes one. */
internal fun focusedDesktopTile(): AccessibilityNodeInfo? =
    desktopAccessibilityRoot()?.focusedTile()

/** Waits for [find] to return an accessibility node. */
internal fun MainActivityRule.waitForDesktopNode(
    timeoutMillis: Long = 10_000,
    find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
): AccessibilityNodeInfo {
    var found: AccessibilityNodeInfo? = null
    try {
        waitUntil(timeoutMillis) {
            found = desktopAccessibilityRoot()?.let(find)
            found != null
        }
    } catch (timeout: ComposeTimeoutException) {
        val shown =
            desktopAccessibilityRoot()
                ?.subtree()
                ?.take(16)
                ?.map { it.description ?: it.text }
                ?.toList()
        throw AssertionError("No matching desktop node. The desktop shows $shown.", timeout)
    }
    return checkNotNull(found)
}

/** Performs the node's click or the custom action with [label] through Android. */
internal fun actOnDesktopNode(node: AccessibilityNodeInfo, label: String? = null) {
    val action =
        if (label == null) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
        } else {
            checkNotNull(node.actionList.firstOrNull { it.label?.toString() == label }) {
                "${node.description} has no action $label"
            }
        }
    check(node.performAction(action.id)) {
        "${node.description} did not perform ${label ?: "click"}"
    }
}

/** Opens the focused tile's menu through its accessibility action. */
internal fun MainActivityRule.openFocusedTileMenu() {
    val menu = waitForDesktopNode { desktop ->
        desktop.focusedTile()?.subtree()?.firstOrNull {
            it.description?.startsWith("Tile menu for ") == true
        }
    }
    actOnDesktopNode(menu)
}

/** Opens the drawer through the desktop's accessibility action. */
internal fun MainActivityRule.openWorkspaceMenu() {
    actOnDesktopNode(waitForDesktopNode { it }, "Open workspace menu")
    waitUntil(5_000) {
        onAllNodes(hasContentDescription("Workspace menu")).fetchSemanticsNodes().isNotEmpty()
    }
}

/** Chooses Bigger or Smaller text for the focused [tileId] and closes the tile menu. */
internal fun MainActivityRule.stepTileText(tileId: String, bigger: Boolean) {
    openFocusedTileMenu()
    val item = "${if (bigger) "Bigger" else "Smaller"} text $tileId"
    waitUntil(5_000) { onAllNodes(hasTestTag(item)).fetchSemanticsNodes().isNotEmpty() }
    onNode(hasTestTag(item)).performClick()
    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    waitUntil(5_000) { onAllNodes(hasTestTag(item)).fetchSemanticsNodes().isEmpty() }
}

/** After a Back to the Connections host list: the list shows, and the host editor stays closed. */
internal fun MainActivityRule.assertHostEditorStaysClosed() {
    waitUntil(5_000) { onAllNodes(hasText("Add host")).fetchSemanticsNodes().isNotEmpty() }
    waitForIdle()
    check(onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()) { "the host editor opened again" }
}

/**
 * The shared session opener: saves [host], lists its sessions and opens [sessionId] as a new
 * focused tile, as choosing it on the Sessions screen does (the collection's own open), then waits
 * for the tile's live terminal on the desktop. Trust prompts need the Sessions screen itself; this
 * is for hosts whose key is already pinned. Returns the tile's id.
 */
internal fun MainActivityRule.openSessionTile(host: SavedHost, sessionId: ULong): String {
    val services = InstrumentationRegistry.getInstrumentation().targetContext.appGraph
    runBlocking { withContext(Dispatchers.IO) { services.hostRepository.upsert(host) } }
    // On the main thread, as the Sessions screen lists them: listing admission is the workspace's.
    val session =
        runBlocking { withContext(Dispatchers.Main) { services.sessionService.listSessions(host) } }
            .singleOrNull { it.id == sessionId } ?: error("The host lists no session \$$sessionId")
    waitUntil(10_000) { services.collection.state.value.saved != null }
    var opened: Deferred<Boolean>? = null
    runOnUiThread { opened = services.collection.open(host, session) }
    check(runBlocking { withTimeout(30_000) { checkNotNull(opened).await() } }) {
        "Opening the session failed: ${services.collection.state.value.error}"
    }
    val tile =
        checkNotNull(services.collection.state.value.saved?.focusedTileId) {
            "The opened tile is not focused"
        }
    waitForDesktopNode { liveSessionTile(it, services.collection, host, sessionId) }
    return tile
}

/**
 * Checks [condition] every [intervalMillis] until it holds, and returns false once [timeoutMillis]
 * of the device's elapsed real time pass, so the caller reports the state it last saw. It doesn't
 * drive Compose, so it also works while the Activity is stopped, when Compose's `waitUntil`
 * overruns its timeout.
 */
internal fun pollUntil(
    timeoutMillis: Long,
    intervalMillis: Long,
    condition: () -> Boolean,
): Boolean {
    val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMillis
    while (!condition()) {
        if (android.os.SystemClock.elapsedRealtime() >= deadline) return false
        // ast-grep-ignore: kotlin-test-sleep -- polls device state that runs on real time alone
        android.os.SystemClock.sleep(intervalMillis)
    }
    return true
}

/**
 * A touch on the screen through the instrumentation, as a finger: down at [x], [y], held
 * [holdMillis] (a long press past the system's timeout), then up.
 */
internal fun touchScreen(x: Float, y: Float, holdMillis: Long = 0) {
    val down = android.os.SystemClock.uptimeMillis()
    fun event(action: Int, at: Long) =
        android.view.MotionEvent.obtain(down, at, action, x, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
    inject(event(android.view.MotionEvent.ACTION_DOWN, down))
    // ast-grep-ignore: kotlin-test-sleep -- the long-press timeout runs on the device's clock
    if (holdMillis > 0) android.os.SystemClock.sleep(holdMillis)
    inject(event(android.view.MotionEvent.ACTION_UP, android.os.SystemClock.uptimeMillis()))
}

/**
 * [event] into whichever window the screen has there, as the touchscreen's would go, then recycled.
 */
private fun inject(event: android.view.MotionEvent) {
    check(InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)) {
        "Touch not injected: $event"
    }
    event.recycle()
}

/** A tap, or with [long] a long press, at the middle of [node]. */
internal fun touchDesktopNode(node: AccessibilityNodeInfo, long: Boolean = false) {
    val bounds = node.screenBounds
    touchScreen(
        bounds.exactCenterX(),
        bounds.exactCenterY(),
        if (long) android.view.ViewConfiguration.getLongPressTimeout() * 2L else 0,
    )
}

/**
 * The soft keyboard, asked for as TalkBack asks for it (the desktop's `Show keyboard`, offered
 * while there is no request), and shown.
 */
internal fun MainActivityRule.showSoftKeyboard() {
    waitUntil(10_000) {
        if (imeVisible()) return@waitUntil true
        requestSoftKeyboard()
        false
    }
}

/**
 * Withdraws the desktop's keyboard request, if there is one, by the drawer's "Hide keyboard" (it
 * reads "Show keyboard" otherwise, and the drawer closes again), then waits for the soft keyboard
 * to go.
 */
@OptIn(ExperimentalTestApi::class)
internal fun MainActivityRule.hideSoftKeyboard() {
    openWorkspaceMenu()
    val hide = hasText("Hide keyboard") and hasClickAction()
    if (onAllNodes(hide).fetchSemanticsNodes().isNotEmpty()) {
        onNode(hide).performScrollTo().performClick()
    } else {
        onNode(hasContentDescription("Workspace menu"))
            .performCustomAccessibilityActionWithLabel("Close workspace menu")
    }
    waitUntil(5_000) {
        onAllNodes(hasContentDescription("Workspace menu")).fetchSemanticsNodes().isEmpty()
    }
    waitUntil(5_000) { !imeVisible() }
}

/** Whether the soft keyboard shows over the activity. */
internal fun MainActivityRule.imeVisible(): Boolean {
    var visible = false
    runOnUiThread {
        visible =
            androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
    }
    return visible
}

private fun requestSoftKeyboard() {
    val desktop = desktopAccessibilityRoot() ?: return
    val action = desktop.actionList.firstOrNull { it.label?.toString() == "Show keyboard" }
    if (action != null) desktop.performAction(action.id)
}

/** Returns the visible extra key with [description]. Call on the main thread. */
private fun MainActivityRule.shownExtraKey(description: String): View? {
    val matches = ArrayList<View>()
    activity.window.decorView.findViewsWithText(
        matches,
        description,
        View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
    )
    return matches.firstOrNull { it.isShown && it.contentDescription?.toString() == description }
}

/**
 * Presses the extra key described as [description], as TalkBack's click does, with the soft
 * keyboard (and so the row) shown first. A keyboard hidden again ends the desktop's request: then
 * it is asked for again. Optional key rows adapt to the available terminal space in landscape and
 * short windows.
 */
internal fun MainActivityRule.pressExtraKey(description: String) {
    val samples = ArrayList<String>()
    fun sample(label: String) {
        var row = false
        var desk = ""
        runOnUiThread {
            row = shownExtraKey(description) != null
            val services = InstrumentationRegistry.getInstrumentation().targetContext.appGraph
            val focused = services.collection.state.value.saved?.focusedTileId
            val controller = focused?.let(services.collection::controller)
            desk =
                "state=${controller?.state?.value?.let { it::class.simpleName }} suspended=${controller?.outputSuspended?.value}"
        }
        val offered =
            desktopAccessibilityRoot()?.actionList?.any {
                it.label?.toString() == "Show keyboard"
            } == true
        samples += "$label ime=${imeVisible()} row=$row offered=$offered $desk"
    }
    repeat(3) { attempt ->
        sample("before $attempt")
        if (!imeVisible()) requestSoftKeyboard()
        var key: View? = null
        var next = 0L
        pollUntil(5_000, 100) {
            runOnUiThread { key = shownExtraKey(description) }
            if (key == null && android.os.SystemClock.uptimeMillis() >= next) {
                sample("  waiting")
                next = android.os.SystemClock.uptimeMillis() + 200
            }
            key != null
        }
        val shown = key ?: return@repeat
        var pressed = false
        runOnUiThread { pressed = shown.isShown && shown.performClick() }
        if (pressed) return
    }
    throw AssertionError("$description never showed to press:\n" + samples.joinToString("\n"))
}

/**
 * Fingers moving together on the screen through the instrumentation: each of [paths] is one
 * finger's start and end. The first lands, the others follow, all move there in [steps] over
 * [durationMillis], and they lift last first.
 */
internal fun gestureOnScreen(
    paths: List<Pair<android.graphics.PointF, android.graphics.PointF>>,
    durationMillis: Long = 300,
    steps: Int = 12,
) {
    val down = android.os.SystemClock.uptimeMillis()
    val properties =
        Array(paths.size) { index ->
            android.view.MotionEvent.PointerProperties().apply {
                id = index
                toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
            }
        }
    fun send(action: Int, fingers: Int, fraction: Float) {
        val coords =
            Array(fingers) { index ->
                val (from, to) = paths[index]
                android.view.MotionEvent.PointerCoords().apply {
                    x = from.x + (to.x - from.x) * fraction
                    y = from.y + (to.y - from.y) * fraction
                    pressure = 1f
                    size = 1f
                }
            }
        val event =
            android.view.MotionEvent.obtain(
                down,
                android.os.SystemClock.uptimeMillis(),
                action,
                fingers,
                properties.sliceArray(0 until fingers),
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        inject(event)
    }
    fun pointer(action: Int, index: Int) =
        action or (index shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    send(android.view.MotionEvent.ACTION_DOWN, 1, 0f)
    for (index in 1 until paths.size) send(
        pointer(android.view.MotionEvent.ACTION_POINTER_DOWN, index),
        index + 1,
        0f,
    )
    for (step in 1..steps) {
        // ast-grep-ignore: kotlin-test-sleep -- the system times each move on the device's clock
        android.os.SystemClock.sleep(durationMillis / steps)
        send(android.view.MotionEvent.ACTION_MOVE, paths.size, step.toFloat() / steps)
    }
    for (index in paths.size - 1 downTo 1) send(
        pointer(android.view.MotionEvent.ACTION_POINTER_UP, index),
        index + 1,
        1f,
    )
    send(android.view.MotionEvent.ACTION_UP, 1, 1f)
}
