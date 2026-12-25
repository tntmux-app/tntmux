use crate::{ClientSize, CreatedTarget, SessionWindows};

#[test]
fn listed_and_created_targets_convert_lossily_without_losing_ids() {
    use tntmux_core::control::frame::{SessionId, WindowId};
    use tntmux_core::ops;
    let identity = ops::SessionIdentity {
        server_pid: 7,
        server_started: 8,
        session_created: 9,
    };
    let listed: SessionWindows = ops::SessionWindows {
        session: ops::SessionInfo {
            id: SessionId(4),
            name: b"main\xff".to_vec(),
            windows: 1,
            attached: 2,
            created: 9,
            identity,
        },
        windows: vec![ops::WindowInfo {
            id: WindowId(5),
            index: 3,
            name: "café\tlogs".as_bytes().to_vec(),
            active: true,
        }],
    }
    .into();
    assert_eq!(
        (listed.session.id, listed.session.name.as_str()),
        (4, "main\u{fffd}")
    );
    assert_eq!(listed.session.identity.session_created, 9);
    let window = &listed.windows[0];
    assert_eq!(
        (window.id, window.index, window.name.as_str(), window.active),
        (5, 3, "café\tlogs", true)
    );
    let created: CreatedTarget = ops::CreatedTarget {
        session: SessionId(4),
        identity,
        window: WindowId(6),
        index: 1,
    }
    .into();
    assert_eq!(
        (created.session_id, created.window_id, created.window_index),
        (4, 6, 1)
    );
    assert_eq!(created.identity.server_pid, 7);
}

#[test]
fn client_size_translation_keeps_sizes_and_shows_names_lossily() {
    let size: ClientSize = tntmux_core::ops::ClientSize {
        name: b"/dev/pts/\xff3".to_vec(),
        columns: 120,
        rows: 40,
        activity: 1_700_000_000,
    }
    .into();
    assert_eq!(
        size,
        ClientSize {
            name: "/dev/pts/\u{fffd}3".into(),
            columns: 120,
            rows: 40,
            activity: 1_700_000_000
        }
    );
}
