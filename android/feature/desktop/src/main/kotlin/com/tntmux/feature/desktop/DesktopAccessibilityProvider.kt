package com.tntmux.feature.desktop

import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * The desktop's virtual accessibility tree on [host] (docs/rendering.md, "UI-thread rules"): its
 * [DesktopNode]s, which accessibility services explore by touch, focus, click and act on ([act]
 * does a node's click or action, true when it acted). Desktop points are the host's, less its
 * padding. Main thread.
 */
internal class DesktopAccessibilityProvider(
    private val host: ViewGroup,
    private val act: (DesktopNodeAction) -> Boolean,
) : AccessibilityNodeProvider() {
    private var nodes: List<DesktopNode> = emptyList()
    private var byId: Map<Int, DesktopNode> = emptyMap()
    // Each key's virtual view id, kept while its node lasts: a node keeps its id from frame to
    // frame.
    private val ids = HashMap<String, Int>()
    private var nextId = 1
    private var focused = NONE
    private var hovered = NONE
    private val spoken = HashMap<String, String?>()
    private val services = host.context.getSystemService(AccessibilityManager::class.java)
    private var changes: AccessibilityManager.AccessibilityStateChangeListener? = null
    private var touches: AccessibilityManager.TouchExplorationStateChangeListener? = null

    // The tree, and a node's virtual view ID. A service reaches the nodes by the child IDs in each
    // node's info, which only hidden platform API returns, and Robolectric's node shadow doesn't
    // keep them.
    // ast-grep-ignore: kotlin-test-hook -- a service reaches nodes only by hidden child IDs
    internal val nodesForTesting: List<DesktopNode>
        get() = nodes

    // ast-grep-ignore: kotlin-test-hook -- a service reaches nodes only by hidden child IDs
    internal fun idForTesting(key: String): Int = id(key)

    /** Whether any accessibility service listens: only then is the tree worth building. */
    val enabled: Boolean
        get() = services.isEnabled

    /** Whether a screen reader explores by touch. */
    val exploring: Boolean
        get() = services.isTouchExplorationEnabled

    /**
     * Calls [changed] while attached as services or touch exploration turn on or off, until
     * [stopListening].
     */
    fun listen(changed: () -> Unit) {
        stopListening()
        changes =
            AccessibilityManager.AccessibilityStateChangeListener { changed() }
                .also(services::addAccessibilityStateChangeListener)
        touches =
            AccessibilityManager.TouchExplorationStateChangeListener { changed() }
                .also(services::addTouchExplorationStateChangeListener)
    }

    fun stopListening() {
        changes?.let(services::removeAccessibilityStateChangeListener)
        touches?.let(services::removeTouchExplorationStateChangeListener)
        changes = null
        touches = null
    }

    /**
     * The tree now: a changed tree tells the services, and a live node whose text changed is
     * announced.
     */
    fun update(next: List<DesktopNode>) {
        if (next == nodes) return
        nodes = next
        ids.keys.retainAll(next.mapTo(HashSet()) { it.key })
        byId = next.associateBy { id(it.key) }
        if (focused !in byId) focused = NONE
        if (hovered !in byId) hovered = NONE
        // What each live node last said is kept while the tree is hidden or covered (empty), so its
        // return says it again
        // only once changed; a live node gone from a shown tree may say the same again.
        if (next.isNotEmpty())
            spoken.keys.retainAll(next.filter { it.live }.mapTo(HashSet()) { it.key })
        if (!enabled) return
        // The window throttles these, as it does a view's.
        host.parent?.notifySubtreeAccessibilityStateChanged(
            host,
            host,
            AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,
        )
        for (node in next) if (node.live && spoken[node.key] != node.text) {
            spoken[node.key] = node.text
            send(
                id(node.key),
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT,
            )
        }
    }

    /**
     * Touch exploration over the desktop at ([x], [y]): the node there is hovered, as
     * ExploreByTouchHelper hovers.
     */
    fun hover(event: MotionEvent, x: Float, y: Float): Boolean {
        if (!services.isTouchExplorationEnabled) return false
        val id =
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_EXIT -> NONE
                else -> nodes.at(x, y)?.let { id(it.key) } ?: NONE
            }
        if (id != hovered) {
            val previous = hovered
            hovered = id
            if (id != NONE) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (previous != NONE) send(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        }
        return id != NONE
    }

    /**
     * Says [text] aloud now: Read Last Output's announcement, as termlib's AccessibilityOverlay
     * makes it.
     */
    @Suppress(
        "DEPRECATION",
    ) // obtain, and announcements, which say at once what termlib's live region says.
    fun announce(text: String) {
        val parent = host.parent ?: return
        if (!enabled) return
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT)
        event.packageName = host.context.packageName
        event.className = host.javaClass.name
        event.text += text
        event.setSource(host)
        parent.requestSendAccessibilityEvent(host, event)
    }

    /** Moves accessibility focus to [key]'s node: false while the tree doesn't have it. */
    fun focus(key: String): Boolean {
        if (nodes.none { it.key == key }) return false
        // Focused already: focused again, so it is read again.
        if (focused == id(key))
            performAction(focused, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null)
        performAction(id(key), AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        return true
    }

    /** The hover leaves the desktop's nodes (for a popup over it). */
    fun endHover() {
        if (hovered == NONE) return
        val previous = hovered
        hovered = NONE
        send(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
    }

    @Suppress("DEPRECATION") // obtain: the constructors need API 30.
    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == HOST) {
            // The host's own node with the desktop's, then its real children (the alerts, the extra
            // keys, the popups): a
            // view group with a provider leaves those out of its node and out of its children for
            // accessibility.
            val info = AccessibilityNodeInfo.obtain(host)
            host.onInitializeAccessibilityNodeInfo(info)
            for (node in children(null)) info.addChild(host, id(node.key))
            for (i in 0 until host.childCount) {
                val child = host.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                if (child.isImportantForAccessibility) info.addChild(child)
                else
                    ArrayList<View>()
                        .also(child::addChildrenForAccessibility)
                        .forEach(info::addChild)
            }
            return info
        }
        val node = byId[virtualViewId] ?: return null
        val info = AccessibilityNodeInfo.obtain(host, virtualViewId)
        info.packageName = host.context.packageName
        info.className = if (node.button) BUTTON else VIEW
        node.parent?.let { info.setParent(host, id(it)) } ?: info.setParent(host)
        for (child in children(node.key)) info.addChild(host, id(child.key))
        val b = node.bounds
        val location = IntArray(2).also(host::getLocationOnScreen)
        val inScreen = Rect(b.left, b.top, b.left + b.width, b.top + b.height)
        inScreen.offset(location[0] + host.paddingLeft, location[1] + host.paddingTop)
        info.setBoundsInScreen(inScreen)
        info.contentDescription = node.description
        info.text = node.text
        AccessibilityNodeInfoCompat.wrap(info).apply {
            uniqueId = node.key
            stateDescription = node.state
        }
        info.isSelected = node.selected
        info.isVisibleToUser = true
        info.isEnabled = node.enabled
        if (node.live) info.liveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        node.click?.let {
            info.isClickable = true
            info.addAction(AccessibilityAction.ACTION_CLICK)
        }
        for ((label, action) in node.actions) info.addAction(
            AccessibilityAction(action.accessibilityId, label),
        )
        info.isAccessibilityFocused = focused == virtualViewId
        info.addAction(
            if (focused == virtualViewId) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS,
        )
        return info
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == HOST) return host.performAccessibilityAction(action, arguments)
        val node = byId[virtualViewId] ?: return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (focused == virtualViewId) return false
                // The focused node's clears first, as ExploreByTouchHelper's: the window drops all
                // focus on a virtual clear.
                if (focused != NONE)
                    performAction(
                        focused,
                        AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS,
                        null,
                    )
                focused = virtualViewId
                host.invalidate()
                send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (focused != virtualViewId) return false
                focused = NONE
                host.invalidate()
                send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                true
            }
            AccessibilityNodeInfo.ACTION_CLICK ->
                (node.click?.let(act) == true).also {
                    if (it) send(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
                }
            else ->
                node.actions
                    .firstOrNull { (_, custom) -> custom.accessibilityId == action }
                    ?.let { act(it.second) } == true
        }
    }

    /**
     * Returns [parent]'s children (or the desktop's own for null) from top to bottom and then left
     * to right.
     */
    private fun children(parent: String?) =
        nodes
            .filter { it.parent == parent }
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))

    private fun id(key: String) = ids.getOrPut(key) { nextId++ }

    private fun send(id: Int, type: Int, change: Int = 0) {
        val parent = host.parent ?: return
        if (!enabled) return
        @Suppress("DEPRECATION") val event = AccessibilityEvent.obtain(type)
        event.packageName = host.context.packageName
        event.setSource(host, id)
        byId[id]?.let { node ->
            event.className = if (node.button) BUTTON else VIEW
            event.contentDescription = node.description
            node.text?.let(event.text::add)
        }
        if (change != 0) event.contentChangeTypes = change
        parent.requestSendAccessibilityEvent(host, event)
    }

    private companion object {
        const val HOST = HOST_VIEW_ID
        const val NONE = Int.MIN_VALUE
        const val BUTTON = "android.widget.Button"
        const val VIEW = "android.view.View"
    }
}
