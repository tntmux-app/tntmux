//! Session, window, and pane baselines for listeners.

use tokio::sync::oneshot;

use crate::control::frame::{PaneId, SessionId, WindowId};
use crate::control::model::{PaneCommand, SessionClient, SessionModel};
use crate::failure::ProtocolFailure;
use crate::ops;

use super::error::CoreError;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PaneSnapshot {
    pub id: PaneId,
    /// Authoritative single-line shell title, independent of captured content.
    pub title: Vec<u8>,
    /// The pane's foreground program and mode, once reported.
    pub command: Option<PaneCommand>,
    pub x: u16,
    pub y: u16,
    pub width: u16,
    pub height: u16,
    pub visible: bool,
    pub paused: bool,
    pub seed_rows: Vec<Vec<u8>>,
    pub deltas: Vec<u8>,
    pub mouse_mode: Option<crate::control::model::MouseMode>,
    pub cursor: Option<crate::control::model::CursorState>,
    pub bracketed_paste: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WindowSnapshot {
    pub id: WindowId,
    pub name: Vec<u8>,
    pub active: bool,
    pub width: u16,
    pub height: u16,
    pub panes: Vec<PaneSnapshot>,
    pub layout_token: String,
    pub dividers: Vec<crate::control::layout::Divider>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionSnapshot {
    pub watermark: u64,
    pub session_id: SessionId,
    pub session_name: Vec<u8>,
    pub identity: Option<ops::SessionIdentity>,
    /// The session's windows in tmux's order (by window index).
    pub windows: Vec<WindowSnapshot>,
}

pub(super) fn flush_snapshots(
    client: &SessionClient,
    sequence: u64,
    pending: &mut Vec<oneshot::Sender<Result<SessionSnapshot, CoreError>>>,
) {
    if let Some(error) = client.output_error() {
        for reply in std::mem::take(pending) {
            let _ = reply.send(Err(CoreError::from(error.clone())));
        }
        return;
    }
    if !client.seed_complete() {
        pending.retain(|reply| !reply.is_closed());
        return;
    }
    for reply in std::mem::take(pending) {
        let _ = reply.send(snapshot(client.model(), sequence));
    }
}

pub(super) fn snapshot(model: &SessionModel, watermark: u64) -> Result<SessionSnapshot, CoreError> {
    let (session_id, session_name) = model
        .session
        .as_ref()
        .ok_or_else(|| CoreError::Protocol(ProtocolFailure::MissingSessionIdentity))?;
    let mut windows = Vec::with_capacity(model.windows.len());
    // tmux's order: by window index, a window not yet listed last (ids break a
    // tie while a move is half seen).
    let mut ordered: Vec<_> = model.windows.iter().collect();
    ordered.sort_by_key(|(id, window)| (window.index.is_none(), window.index, **id));
    for (window_id, window) in ordered {
        let mut panes = Vec::new();
        for (pane_id, pane) in model
            .panes
            .iter()
            .filter(|(_, pane)| pane.window == *window_id)
        {
            let geom = model.pane_geom(*pane_id).ok_or_else(|| {
                CoreError::Protocol(ProtocolFailure::MissingPaneGeometry(pane_id.0))
            })?;
            panes.push(PaneSnapshot {
                id: *pane_id,
                title: pane.title.clone(),
                command: pane.command.clone(),
                x: geom.x,
                y: geom.y,
                width: geom.w,
                height: geom.h,
                visible: window
                    .visible_layout
                    .as_ref()
                    .is_none_or(|layout| layout.panes().iter().any(|(id, _)| id == pane_id)),
                paused: pane.paused,
                seed_rows: pane.content.seed.clone(),
                deltas: pane.content.deltas.clone(),
                mouse_mode: pane.mouse_mode,
                cursor: pane.cursor,
                bracketed_paste: pane.bracketed_paste,
            });
        }
        windows.push(WindowSnapshot {
            layout_token: window.layout_token(),
            dividers: window.dividers(),
            id: *window_id,
            name: window.name.clone(),
            active: window.active,
            width: window
                .layout
                .as_ref()
                .map_or(0, |layout| layout.root.geom().w),
            height: window
                .layout
                .as_ref()
                .map_or(0, |layout| layout.root.geom().h),
            panes,
        });
    }
    Ok(SessionSnapshot {
        watermark,
        session_id: *session_id,
        session_name: session_name.clone(),
        identity: model.identity,
        windows,
    })
}
