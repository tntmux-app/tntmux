//! Session events and their translation from model changes.

use crate::control::frame::{PaneId, SessionId, WindowId};
use crate::control::model::{ModelChange, PaneMetadata};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CloseReason {
    Detached,
    RemoteExit,
    TransportLost,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StructureChange {
    LayoutChanged {
        window: WindowId,
    },
    WindowAdded {
        window: WindowId,
    },
    WindowRemoved {
        window: WindowId,
    },
    WindowRenamed {
        window: WindowId,
        name: Vec<u8>,
    },
    SessionChanged {
        session: SessionId,
        name: Vec<u8>,
    },
    SessionRenamed {
        session: SessionId,
        name: Vec<u8>,
    },
    SessionWindowChanged {
        session: SessionId,
        window: WindowId,
    },
    PanePaused {
        pane: PaneId,
    },
    PaneContinued {
        pane: PaneId,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionEvent {
    PaneDelta { pane: PaneId, bytes: Vec<u8> },
    Structure(StructureChange),
    PaneMetadata(PaneMetadata),
}

impl SessionEvent {
    pub(super) fn byte_len(&self) -> usize {
        match self {
            Self::PaneDelta { bytes, .. } => bytes.len(),
            Self::Structure(change) => match change {
                StructureChange::WindowRenamed { name, .. }
                | StructureChange::SessionChanged { name, .. }
                | StructureChange::SessionRenamed { name, .. } => name.len(),
                _ => 0,
            },
            Self::PaneMetadata(metadata) => match metadata {
                PaneMetadata::Title { title, .. } => title.len(),
                PaneMetadata::Command { command, .. } => command.command.len(),
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SequencedEvent {
    pub sequence: u64,
    pub event: SessionEvent,
}

pub(super) fn model_event(change: ModelChange) -> Option<SessionEvent> {
    match change {
        ModelChange::ResyncRequired { .. } => None,
        ModelChange::PaneDelta { pane, bytes } => Some(SessionEvent::PaneDelta { pane, bytes }),
        ModelChange::LayoutChanged { window } => {
            Some(SessionEvent::Structure(StructureChange::LayoutChanged {
                window,
            }))
        }
        ModelChange::WindowAdded { window } => {
            Some(SessionEvent::Structure(StructureChange::WindowAdded {
                window,
            }))
        }
        ModelChange::WindowRemoved { window } => {
            Some(SessionEvent::Structure(StructureChange::WindowRemoved {
                window,
            }))
        }
        ModelChange::WindowRenamed { window, name } => {
            Some(SessionEvent::Structure(StructureChange::WindowRenamed {
                window,
                name,
            }))
        }
        ModelChange::SessionChanged { session, name } => {
            Some(SessionEvent::Structure(StructureChange::SessionChanged {
                session,
                name,
            }))
        }
        ModelChange::SessionRenamed { session, name } => {
            Some(SessionEvent::Structure(StructureChange::SessionRenamed {
                session,
                name,
            }))
        }
        ModelChange::SessionWindowChanged { session, window } => Some(SessionEvent::Structure(
            StructureChange::SessionWindowChanged { session, window },
        )),
        ModelChange::PanePaused { pane } => {
            Some(SessionEvent::Structure(StructureChange::PanePaused {
                pane,
            }))
        }
        ModelChange::PaneContinued { pane } => {
            Some(SessionEvent::Structure(StructureChange::PaneContinued {
                pane,
            }))
        }
        ModelChange::PaneMetadata(metadata) => metadata.map(SessionEvent::PaneMetadata),
    }
}
