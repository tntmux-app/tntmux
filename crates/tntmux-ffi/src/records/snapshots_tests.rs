use tntmux_core::client::SessionSnapshot as CoreSessionSnapshot;
use tntmux_core::control::model::PaneCommand as CorePaneCommand;

use crate::{CursorState, CursorStyle, MouseMode, MouseTracking, PaneCommand, SessionSnapshot};

#[test]
fn pane_titles_and_programs_survive_snapshot_ffi_conversion() {
    use tntmux_core::client::{PaneSnapshot as CorePane, WindowSnapshot as CoreWindow};
    use tntmux_core::control::frame::{PaneId, SessionId, WindowId};
    let title = "shell café ☃ \\015 : title";
    let converted: SessionSnapshot = CoreSessionSnapshot {
        watermark: 42,
        session_id: SessionId(1),
        session_name: b"session".to_vec(),
        identity: None,
        windows: vec![CoreWindow {
            id: WindowId(2),
            name: Vec::new(),
            active: true,
            width: 80,
            height: 24,
            layout_token: String::new(),
            dividers: Vec::new(),
            panes: vec![CorePane {
                id: PaneId(3),
                title: title.as_bytes().to_vec(),
                command: Some(CorePaneCommand {
                    command: "less".into(),
                    in_mode: true,
                    mode: Some("copy-mode".into()),
                }),
                x: 0,
                y: 0,
                width: 80,
                height: 24,
                visible: true,
                paused: false,
                seed_rows: vec![b"content".to_vec()],
                deltas: b" delta".to_vec(),
                mouse_mode: None,
                cursor: Some(tntmux_core::control::model::CursorState {
                    x: 5,
                    y: 3,
                    visible: false,
                    application_cursor: true,
                    application_keypad: false,
                    style: Some(tntmux_core::control::model::CursorStyle::SteadyBlock),
                }),
                bracketed_paste: Some(false),
            }],
        }],
    }
    .into();
    assert_eq!(converted.watermark, 42);
    let pane = &converted.windows[0].panes[0];
    assert_eq!(pane.id, 3);
    assert_eq!(pane.title, title);
    assert_eq!(pane.bracketed_paste, Some(false));
    assert_eq!(
        pane.command,
        Some(PaneCommand {
            command: "less".into(),
            in_mode: true,
            mode: Some("copy-mode".into()),
        })
    );
    assert_eq!(pane.seed_rows, [b"content"]);
    assert_eq!(pane.deltas, b" delta");
    assert_eq!(
        pane.cursor,
        Some(CursorState {
            x: 5,
            y: 3,
            visible: false,
            application_cursor: true,
            application_keypad: false,
            style: Some(CursorStyle::SteadyBlock),
        })
    );
}

#[test]
fn mouse_mode_translation_preserves_tracking_and_independent_encodings() {
    use tntmux_core::control::model::{MouseMode as CoreMode, MouseTracking as CoreTracking};
    for (tracking, expected) in [
        (CoreTracking::Off, MouseTracking::Off),
        (CoreTracking::Press, MouseTracking::Press),
        (CoreTracking::Drag, MouseTracking::Drag),
        (CoreTracking::Motion, MouseTracking::Motion),
    ] {
        for (sgr, utf8) in [(false, false), (false, true), (true, false), (true, true)] {
            let translated: MouseMode = CoreMode {
                tracking,
                sgr,
                utf8,
            }
            .into();
            assert_eq!(
                std::mem::discriminant(&translated.tracking),
                std::mem::discriminant(&expected)
            );
            assert_eq!(translated.sgr, sgr);
            assert_eq!(translated.utf8, utf8);
        }
    }
}

#[test]
fn cursor_style_translation_preserves_every_decscusr_variant() {
    use tntmux_core::control::model::CursorStyle as CoreStyle;
    for (core, expected) in [
        (CoreStyle::BlinkingBlock, CursorStyle::BlinkingBlock),
        (CoreStyle::SteadyBlock, CursorStyle::SteadyBlock),
        (CoreStyle::BlinkingUnderline, CursorStyle::BlinkingUnderline),
        (CoreStyle::SteadyUnderline, CursorStyle::SteadyUnderline),
        (CoreStyle::BlinkingBar, CursorStyle::BlinkingBar),
        (CoreStyle::SteadyBar, CursorStyle::SteadyBar),
    ] {
        assert_eq!(CursorStyle::from(core), expected);
    }
}
