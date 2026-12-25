package com.tntmux.feature.desktop

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.navigationRequest
import com.tntmux.core.workspace.windowDestinations
import kotlin.math.roundToInt

/** The drawer's presentation and its left-edge claim, which [DesktopView]'s edge gesture sets. */
@Stable
internal class WorkspaceDrawerState {
    private var claimedState by mutableStateOf(false)
    var reveal by mutableFloatStateOf(0f)
    private var openState by mutableStateOf(false)
    var snapOpen by mutableStateOf(false)
        private set

    /** An edge gesture owns the current touch; its presentation follows [reveal]. */
    var claimed: Boolean
        get() = claimedState
        set(value) {
            if (value) snapOpen = false
            claimedState = value
        }

    var open: Boolean
        get() = openState
        set(value) {
            if (!value) snapOpen = false
            openState = value
        }

    /** Reopens the drawer immediately without animating from closed (Back from a drawer route). */
    fun openImmediately() {
        snapOpen = true
        openState = true
    }
}

/**
 * One of the drawer's actions: its [label] beside its [icon], with [detail] under it (why it can't
 * act now, or what it does), and for TalkBack its [description] in place of the label.
 */
internal class DrawerAction(
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean,
    val detail: String? = null,
    val description: String? = null,
    val onClick: () -> Unit,
)

/** Conditional Resume card shown in the drawer after Exit or while Exit is draining. */
internal class DrawerResume(
    val status: String,
    val label: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
)

/**
 * What the drawer offers: [add], optional [resume] when exited or exiting, the focused tile
 * ([focus], null when none is), the [workspace]'s actions, and [exit].
 */
internal class DrawerContent(
    val add: DrawerAction,
    val focus: DrawerFocus?,
    val workspace: List<DrawerAction>,
    val exit: DrawerAction,
    val resume: DrawerResume? = null,
)

/**
 * The focused tile as the drawer shows it: its [title] and its [host] (empty when the title is the
 * host's), its window steps (through its session's tiles), and its [actions]. Null when nothing is
 * focused.
 */
internal class DrawerFocus(val title: String, val host: String, val actions: List<DrawerAction>)

// Bind release outcomes outside the gesture loop.
private fun setOpen(drawer: WorkspaceDrawerState): (Boolean) -> Unit = { drawer.open = it }

/**
 * Handles an open drawer's drag on its scrim. It consumes events only while claimed, so an
 * unclaimed tap closes the drawer or reaches the panel. [DesktopView] handles opening by the edge's
 * hold.
 */
private suspend fun AwaitPointerEventScope.edgeTouch(
    claim: WorkspaceDrawerState,
    gesture: DrawerGesture,
    zone: EdgeZone,
    down: PointerInputChange,
    pass: PointerEventPass,
    tapCloses: Boolean,
    onRelease: (Boolean) -> Unit,
) {
    try {
        while (true) {
            val event = awaitPointerEvent(pass)
            // Only single-pointer events are tracked; another pointer ends the drawer's interest.
            val change = event.changes[0]
            // Android cancellation arrives as consumed synthetic ups, before this handler consumes.
            val cancelled = change.isConsumed
            val owned = gesture.claimed
            val pointers = event.changes.count { it.pressed }
            val (along, across) =
                zone.along(change.position.x - down.position.x, change.position.y - down.position.y)
            val tracking = pointers > 0 && gesture.move(along, across, pointers)
            // From the claiming event on, including a hand-over, so children (and a panel
            // button under a drag, in their Final-pass check) cancel instead of acting.
            if (owned || gesture.claimed) event.changes.forEach { it.consume() }
            if (pointers == 0) {
                gesture.release(cancelled, tapCloses)?.let(onRelease)
                break
            }
            claim.reveal = gesture.reveal
            claim.claimed = gesture.claimed
            if (!tracking) break
        }
    } finally {
        claim.claimed = false
    }
}

/**
 * Scrim and panel above the tiles. Both claim every hit while shown, so tiles never receive them.
 * The panel: Add tile, the focused tile and what it can do (or how to focus one), the workspace's
 * own actions, and Exit, set apart.
 */
@Composable
internal fun WorkspaceDrawer(
    drawer: WorkspaceDrawerState,
    content: DrawerContent,
    window: @Composable () -> Unit,
    openTiles: @Composable () -> Unit = {},
    backEnabled: Boolean = true,
) {
    val resources = LocalResources.current
    val add = content.add
    val focus = content.focus
    BackHandler(enabled = backEnabled && drawer.open, onBack = closeAction(drawer))
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(1f)) {
        val density = LocalDensity.current
        val width = drawerWidth(constraints.maxWidth.toFloat(), density.density)
        val target = if (drawer.claimed) drawer.reveal else if (drawer.open) width else 0f
        // The panel follows a claimed finger exactly and slides open, decelerating. Reopening
        // via Back snaps open immediately, and closing is immediate so the desktop resumes
        // handling touches as soon as the drawer is no longer open.
        val animatedShown by
            animateFloatAsState(
                target,
                if (drawer.open && !drawer.claimed && !drawer.snapOpen)
                    tween(DRAWER_SETTLE_MILLIS, easing = SETTLE)
                else snap(),
                label = "drawer",
            )
        val shown = if (drawer.open && !drawer.claimed && drawer.snapOpen) width else animatedShown
        if (drawer.claimed || drawer.open || shown > 0f)
            Box(
                Modifier.fillMaxSize()
                    .drawBehind {
                        drawRect(Color.Black, alpha = .4f * (shown / width).coerceIn(0f, 1f))
                    }
                    .semantics {
                        contentDescription = resources.getString(R.string.desktop_workspace_menu)
                        paneTitle = resources.getString(R.string.desktop_workspace_menu)
                        customActions =
                            listOf(
                                CustomAccessibilityAction(
                                    resources.getString(R.string.desktop_close_workspace_menu),
                                    closeAction(drawer, true),
                                ),
                            )
                    }
                    .pointerInput(drawer, width) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            // During the peek, extra fingers are absorbed here; tiles never receive
                            // them.
                            if (!drawer.open) return@awaitEachGesture
                            edgeTouch(
                                drawer,
                                DrawerGesture(width, viewConfiguration.touchSlop, true),
                                EdgeZone.LEFT,
                                down,
                                PointerEventPass.Main,
                                down.position.x >= width,
                                setOpen(drawer),
                            )
                        }
                    },
            ) {
                Surface(
                    Modifier.offset { IntOffset((shown - width).roundToInt(), 0) }
                        .width(with(density) { width.toDp() })
                        .fillMaxHeight(),
                    shape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shadowElevation = 8.dp,
                ) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        Text(
                            stringResource(R.string.desktop_workspace),
                            Modifier.padding(start = 16.dp, top = 4.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        // Adding a tile is the drawer's main action: a full-width tonal button.
                        FilledTonalButton(
                            onClick = closingAction(drawer, add),
                            enabled = add.enabled,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(vertical = 8.dp)
                                    .heightIn(min = 48.dp)
                                    .semantics { contentDescription = add.label },
                        ) {
                            Icon(add.icon, contentDescription = null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(add.label)
                        }
                        content.resume?.let { resume ->
                            OutlinedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Column(
                                    Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        resume.status,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FilledTonalButton(
                                        onClick = {
                                            drawer.open = false
                                            resume.onClick()
                                        },
                                        enabled = resume.enabled,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(
                                            DrawerIcons.Reconnect,
                                            contentDescription = null,
                                            Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(resume.label)
                                    }
                                }
                            }
                        }
                        SectionTitle(stringResource(R.string.desktop_focused_tile))
                        if (focus == null) {
                            Text(
                                stringResource(R.string.desktop_tap_a_tile_to_act_on_it),
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            FocusCard(focus, window)
                            focus.actions.forEach {
                                DrawerRow(drawer, it, MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        openTiles()
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        content.workspace.forEach {
                            DrawerRow(drawer, it, MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        DrawerRow(drawer, content.exit, MaterialTheme.colorScheme.error)
                    }
                }
            }
    }
}

private const val DRAWER_SETTLE_MILLIS = 250
// Material's emphasized deceleration: the panel arrives quickly and settles gently.
private val SETTLE = CubicBezierEasing(.05f, .7f, .1f, 1f)

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Compact open-tile list inside the drawer: status dot, title, host and status subtitle, tap to
 * locate, and an overflow menu for Fullscreen, Choose session, Label, Title bar color, and Close.
 */
@Composable
internal fun OpenTilesDrawerSection(
    rows: List<OpenTileRow>,
    editable: Boolean,
    onLocate: (OpenTileRow) -> Unit,
    onFullscreen: (OpenTileRow) -> Unit,
    onChooseSession: (OpenTileRow) -> Unit,
    onLabel: (OpenTileRow) -> Unit,
    onColor: (OpenTileRow) -> Unit,
    onClose: (OpenTileRow) -> Unit,
) {
    if (rows.isEmpty()) return
    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    SectionTitle(stringResource(R.string.desktop_open_tiles))
    rows.forEach { row ->
        key(row.tile.id) {
            OpenTileDrawerRow(
                row = row,
                editable = editable,
                onLocate = { onLocate(row) },
                onFullscreen = { onFullscreen(row) },
                onChooseSession = { onChooseSession(row) },
                onLabel = { onLabel(row) },
                onColor = { onColor(row) },
                onClose = { onClose(row) },
            )
        }
    }
}

@Composable
private fun OpenTileDrawerRow(
    row: OpenTileRow,
    editable: Boolean,
    onLocate: () -> Unit,
    onFullscreen: () -> Unit,
    onChooseSession: () -> Unit,
    onLabel: () -> Unit,
    onColor: () -> Unit,
    onClose: () -> Unit,
) {
    // Exit (from any surface) closes the menu for good, not just while exiting.
    var menu by remember(editable) { mutableStateOf(false) }
    val resources = LocalResources.current
    val subtitle =
        listOfNotNull(
                row.hostTitle.takeIf(String::isNotBlank),
                row.status.label,
                row.status.detail,
            )
            .joinToString(" · ")
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                enabled = editable,
                onClickLabel = stringResource(R.string.desktop_show),
                onClick = onLocate,
            )
            .testTag("Tile ${row.tile.id}: ${row.status.label}")
            .semantics {
                contentDescription =
                    resources.getString(
                        R.string.desktop_tile_status_description,
                        row.label,
                        row.status.label,
                    )
            }
            .padding(start = 16.dp, top = 2.dp, bottom = 2.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(row.status.tone)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                row.label,
                style = MaterialTheme.typography.labelLarge,
                color =
                    if (editable) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            IconButton(
                onClick = { menu = true },
                enabled = editable,
                modifier =
                    Modifier.semantics {
                        contentDescription =
                            resources.getString(R.string.desktop_more_actions_for, row.label)
                    },
            ) {
                Icon(DrawerIcons.More, contentDescription = null)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_fullscreen)) },
                    onClick = {
                        menu = false
                        onFullscreen()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(UiR.string.choose_session)) },
                    onClick = {
                        menu = false
                        onChooseSession()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_label_tile_menu)) },
                    onClick = {
                        menu = false
                        onLabel()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_title_bar_color_menu)) },
                    onClick = {
                        menu = false
                        onColor()
                    },
                )
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_close_tile)) },
                    onClick = {
                        menu = false
                        onClose()
                    },
                )
            }
        }
    }
}

@Composable
private fun StatusDot(tone: StatusTone) {
    val color =
        when (tone) {
            StatusTone.LIVE -> Color(0xFF2E9E4F)
            StatusTone.BUSY -> Color(0xFFE0A100)
            StatusTone.ATTENTION -> MaterialTheme.colorScheme.error
            StatusTone.OFFLINE -> MaterialTheme.colorScheme.outline
        }
    Canvas(Modifier.size(10.dp)) { drawCircle(color) }
}

/** The focused tile: its title and host, with its window steps beside them. */
@Composable
private fun FocusCard(focus: DrawerFocus, window: @Composable () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                DrawerIcons.Tile,
                contentDescription = null,
                Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    focus.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (focus.host.isNotEmpty())
                    Text(
                        focus.host,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            window()
        }
    }
}

/**
 * An action's row, as Material's drawer items: its icon and its label in [tint], and its detail. (A
 * leaf its drawer always recomposes with: not restartable, so it keeps no skipping of its own.)
 */
@Composable
@NonRestartableComposable
private fun DrawerRow(drawer: WorkspaceDrawerState, action: DrawerAction, tint: Color) {
    val content =
        if (action.enabled) tint else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(26.dp))
            .clickable(
                enabled = action.enabled,
                role = Role.Button,
                onClick = closingAction(drawer, action),
            )
            .describedBy(action.description)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(action.icon, contentDescription = null, Modifier.size(24.dp), tint = content)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(action.label, style = MaterialTheme.typography.labelLarge, color = content)
            action.detail?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// Bind the current drawer/action outside composition's callback memoization.
private fun closingAction(drawer: WorkspaceDrawerState, action: DrawerAction): () -> Unit = {
    drawer.open = false
    action.onClick()
}

private fun closeAction(drawer: WorkspaceDrawerState): () -> Unit = { drawer.open = false }

private fun closeAction(drawer: WorkspaceDrawerState, handled: Boolean): () -> Boolean = {
    drawer.open = false
    handled
}

/**
 * The focused tile's window steps, through the tiles of its session: "1/2" between them, none
 * without a bound window.
 */
@Composable
internal fun WindowStepper(
    saved: SavedCollection,
    enabled: Boolean,
    onNavigate: (NavigationRequest) -> Unit,
    labels: Map<String, String>,
) {
    val windows = saved.windowDestinations()
    val window = windows.firstOrNull { it.id == saved.focusedTileId }
    val position =
        if (window == null) stringResource(R.string.desktop_no_position)
        else stringResource(R.string.desktop_position, windows.indexOf(window) + 1, windows.size)
    val value =
        if (window == null) stringResource(R.string.desktop_no_bound_window)
        else
            stringResource(
                R.string.desktop_window_position,
                labels[window.id] ?: window.windowName ?: stringResource(R.string.desktop_window),
                position,
            )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Step(
            DrawerIcons.Previous,
            stringResource(R.string.desktop_previous_window),
            saved.navigationRequest(NavigationKind.WINDOW, -1),
            enabled,
            onNavigate,
        )
        Text(
            position,
            Modifier.navigationDescription(
                stringResource(R.string.desktop_window_navigation, value),
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Step(
            DrawerIcons.Next,
            stringResource(R.string.desktop_next_window),
            saved.navigationRequest(NavigationKind.WINDOW, 1),
            enabled,
            onNavigate,
        )
    }
}

@Composable
private fun Step(
    icon: ImageVector,
    label: String,
    request: NavigationRequest?,
    enabled: Boolean,
    onNavigate: (NavigationRequest) -> Unit,
) {
    IconButton(
        onClick = request.navigationAction(onNavigate),
        enabled = enabled && request != null,
        modifier = Modifier.navigationDescription(label),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(24.dp))
    }
}

private fun Modifier.navigationDescription(description: String): Modifier = semantics {
    contentDescription = description
}

/** TalkBack's [description] in place of the text, when there is one. */
private fun Modifier.describedBy(description: String?): Modifier =
    if (description == null) this else navigationDescription(description)

/** Availability is decided while rendering, never by invoking an invalid button request. */
private fun NavigationRequest?.navigationAction(
    onNavigate: (NavigationRequest) -> Unit,
): () -> Unit = if (this == null) ({}) else ({ onNavigate(this) })
