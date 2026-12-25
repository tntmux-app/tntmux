use crate::control::frame::{Event, WindowId};

use super::fixtures_tests::seeded_model;
use super::snapshots::snapshot;

#[test]
fn snapshots_list_windows_in_tmux_index_order() {
    // Window ids 1, 3 and 4 at indexes 5, 0 and 2 (moved or renumbered).
    let windows: Vec<String> = [(1u64, 5u32), (3, 0), (4, 2)]
        .iter()
        .map(|(id, index)| {
            let layout = format!("80x24,0,0,{id}");
            let layout = format!(
                "{:04x},{layout}",
                crate::control::layout::layout_checksum(&layout)
            );
            format!(
                "@{id}\t{index}\t{}\t{layout}\t{layout}\tw{index}",
                u8::from(*id == 1)
            )
        })
        .collect();
    let mut model = seeded_model(
        &windows.join("\n"),
        &[(1, 1, "a"), (3, 3, "b"), (4, 4, "c")],
    );
    let listed = snapshot(model.model(), 0).unwrap();
    assert_eq!(
        listed
            .windows
            .iter()
            .map(|window| (window.id.0, window.name.clone()))
            .collect::<Vec<_>>(),
        vec![
            (3, b"w0".to_vec()),
            (4, b"w2".to_vec()),
            (1, b"w5".to_vec())
        ]
    );
    assert_eq!(model.model().windows[&WindowId(1)].index, Some(5));
    // A window a notification names before list-windows lists it goes last.
    model.handle_event(Event::WindowRenamed {
        window: WindowId(0),
        name: b"new".to_vec(),
    });
    let listed = snapshot(model.model(), 0).unwrap();
    assert_eq!(
        listed
            .windows
            .iter()
            .map(|window| window.id.0)
            .collect::<Vec<_>>(),
        vec![3, 4, 1, 0]
    );
}
