//! Narrow proof of independent window sizing: real minimum/current tmux, no broad transport/soak matrix.
use std::sync::Arc;
use tntmux_core::client::{CoreClient, CoreError, SessionLease, WindowSnapshot};
use tntmux_core::control::frame::WindowId;
use tntmux_core::failure::Rejection;
use tntmux_core::transport::{Host, OpenSshTransport};
use tntmux_harness::Sshd;

async fn command(core: &CoreClient, host: &Host, args: &[&str]) -> String {
    let result = core
        .exec(
            host,
            &args.iter().map(|arg| (*arg).into()).collect::<Vec<_>>(),
        )
        .await
        .unwrap();
    assert_eq!(
        result.exit_code,
        Some(0),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    String::from_utf8(result.stdout).unwrap().trim().into()
}

/// Window 0 once it is as [want]s it, within 5 s.
async fn window_where(
    lease: &SessionLease,
    want: impl Fn(&WindowSnapshot) -> bool,
) -> WindowSnapshot {
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            let screen = lease.snapshot().await.unwrap();
            let window = screen
                .windows
                .into_iter()
                .find(|w| w.id == WindowId(0))
                .unwrap();
            if want(&window) {
                break window;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("the window did not change as expected")
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn windows_size_independently_on_minimum_and_current_tmux() {
    tntmux_harness::require();
    for version in ["3.2a", "3.8"] {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "workspace",
                "-x",
                "160",
                "-y",
                "50",
            ],
        )
        .await;
        command(&core, &host, &["tmux", "split-window", "-h", "-t", "%0"]).await;
        command(
            &core,
            &host,
            &["tmux", "new-window", "-d", "-t", "$0", "-n", "sibling"],
        )
        .await;
        command(
            &core,
            &host,
            &["tmux", "resize-window", "-t", "@1", "-x", "120", "-y", "40"],
        )
        .await;
        command(
            &core,
            &host,
            &["tmux", "resize-window", "-t", "@0", "-x", "160", "-y", "50"],
        )
        .await;
        let before_attach = command(
            &core,
            &host,
            &[
                "tmux",
                "display-message",
                "-p",
                "-t",
                "@0",
                "#{window_width}x#{window_height}",
            ],
        )
        .await;
        assert_eq!(before_attach, "160x50");
        let identity = core
            .list_sessions(&host, None)
            .await
            .unwrap()
            .into_iter()
            .next()
            .unwrap()
            .identity;
        let (first, _events) = core
            .open_session(host.clone(), "$0", None, Some(identity))
            .await
            .unwrap();
        let (second, _events) = core
            .open_session(host.clone(), "$0", None, Some(identity))
            .await
            .unwrap();
        let initial = first.snapshot().await.unwrap();
        let main = initial
            .windows
            .iter()
            .find(|window| window.id == WindowId(0))
            .unwrap();
        assert_eq!(
            format!("{}x{}", main.width, main.height),
            before_attach,
            "attach must not size the window: {version}"
        );
        assert_eq!(main.panes.len(), 2);
        assert!(main.panes.iter().all(|pane| pane.visible));
        assert_eq!(
            first
                .size_window(WindowId(0), Some((100, 30)), true)
                .await
                .unwrap(),
            (100, 30)
        );
        assert_eq!(
            second
                .size_window(WindowId(1), Some((120, 40)), true)
                .await
                .unwrap(),
            (120, 40)
        );
        assert_eq!(
            first
                .size_window(WindowId(0), Some((90, 25)), false)
                .await
                .unwrap(),
            (90, 25)
        );
        let updated = second.snapshot().await.unwrap();
        let sibling = updated
            .windows
            .iter()
            .find(|window| window.id == WindowId(1))
            .unwrap();
        assert_eq!((sibling.width, sibling.height), (120, 40));
        let main = updated
            .windows
            .iter()
            .find(|window| window.id == WindowId(0))
            .unwrap();
        assert_eq!((main.width, main.height), (90, 25));
        assert_eq!(main.panes.len(), 2);
        assert_eq!(
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "show-window-options",
                    "-v",
                    "-t",
                    "@0",
                    "window-size"
                ]
            )
            .await,
            "manual"
        );
        // A pane-divider resize: one acknowledged pane edit preserves both window grids.
        let before = first.snapshot().await.unwrap();
        let window = before.windows.iter().find(|w| w.id == WindowId(0)).unwrap();
        let original_width = window.panes.iter().find(|p| p.x == 0).unwrap().width;
        first
            .resize_divider(WindowId(0), window.layout_token.clone(), 0, 3)
            .await
            .unwrap();
        let after = first.snapshot().await.unwrap();
        let window = after.windows.iter().find(|w| w.id == WindowId(0)).unwrap();
        assert_eq!((window.width, window.height), (90, 25));
        assert_eq!(
            window.panes.iter().find(|p| p.x == 0).unwrap().width,
            original_width + 3
        );
        assert_eq!(
            after.windows.iter().find(|w| w.id == WindowId(1)).unwrap(),
            before.windows.iter().find(|w| w.id == WindowId(1)).unwrap()
        );
        assert!(
            first
                .resize_divider(WindowId(0), before.windows[0].layout_token.clone(), 0, 1)
                .await
                .is_err()
        );
        // Create an orthogonal nested split, then resize its horizontal boundary.
        command(&core, &host, &["tmux", "split-window", "-v", "-t", "%0"]).await;
        let nested = tokio::time::timeout(std::time::Duration::from_secs(5), async {
            loop {
                let screen = first.snapshot().await.unwrap();
                let window = screen
                    .windows
                    .into_iter()
                    .find(|w| w.id == WindowId(0))
                    .unwrap();
                if window.dividers.iter().any(|d| !d.vertical) {
                    break window;
                }
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("nested layout notification did not arrive");
        let divider = nested.dividers.iter().find(|d| !d.vertical).unwrap();
        let old_y = divider.y;
        first
            .resize_divider(WindowId(0), nested.layout_token, divider.id, 2)
            .await
            .unwrap();
        let after = first.snapshot().await.unwrap();
        let window = after.windows.iter().find(|w| w.id == WindowId(0)).unwrap();
        assert_eq!(
            window.dividers.iter().find(|d| !d.vertical).unwrap().y,
            old_y + 2
        );
        assert_eq!((window.width, window.height), (90, 25));
        // Swap unequal rectangles in a nested tree; IDs, window grid, and sibling stay intact.
        let source = window.panes[0].clone();
        let destination = window.panes[1].clone();
        let sibling = after
            .windows
            .iter()
            .find(|w| w.id == WindowId(1))
            .unwrap()
            .clone();
        first
            .swap_panes(
                WindowId(0),
                window.layout_token.clone(),
                source.id,
                destination.id,
            )
            .await
            .unwrap();
        let swapped = first.snapshot().await.unwrap();
        let actual = swapped
            .windows
            .iter()
            .find(|w| w.id == WindowId(0))
            .unwrap();
        let a = actual.panes.iter().find(|p| p.id == source.id).unwrap();
        let b = actual
            .panes
            .iter()
            .find(|p| p.id == destination.id)
            .unwrap();
        assert_eq!(
            (a.x, a.y, a.width, a.height),
            (
                destination.x,
                destination.y,
                destination.width,
                destination.height
            )
        );
        assert_eq!(
            (b.x, b.y, b.width, b.height),
            (source.x, source.y, source.width, source.height)
        );
        assert_eq!((actual.width, actual.height), (90, 25));
        assert_eq!(
            swapped
                .windows
                .iter()
                .find(|w| w.id == WindowId(1))
                .unwrap(),
            &sibling
        );
        assert!(
            first
                .swap_panes(
                    WindowId(0),
                    window.layout_token.clone(),
                    source.id,
                    destination.id
                )
                .await
                .is_err()
        );
        let window = actual;
        if version == "3.8" {
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "set-window-option",
                    "-t",
                    "@0",
                    "pane-scrollbars",
                    "on",
                ],
            )
            .await;
            let error = first
                .resize_divider(WindowId(0), window.layout_token.clone(), 0, -1)
                .await
                .unwrap_err();
            assert!(
                matches!(error, CoreError::Rejected(Rejection::ScrollbarsEnabled)),
                "{error}"
            );
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "set-window-option",
                    "-t",
                    "@0",
                    "pane-scrollbars",
                    "off",
                ],
            )
            .await;
        }
        // The key-bound split and zoom, with a hook on the split: the hook's own command replies,
        // flagged 0, arrive among the client's own and must answer nothing the client sent
        // (everything after this still pairs).
        command(
            &core,
            &host,
            &[
                "tmux",
                "set-hook",
                "-g",
                "after-split-window",
                "select-layout even-horizontal",
            ],
        )
        .await;
        let before = first.snapshot().await.unwrap();
        let window = before
            .windows
            .iter()
            .find(|w| w.id == WindowId(0))
            .unwrap()
            .clone();
        let target = window.panes[0].id;
        first
            .split_pane(WindowId(0), window.layout_token.clone(), target, true)
            .await
            .unwrap();
        let panes = window.panes.len();
        let split = window_where(&first, |w| w.panes.len() == panes + 1).await;
        assert_eq!((split.width, split.height), (90, 25), "{version}");
        assert!(
            split.panes.iter().all(|p| p.y == 0),
            "{version}: the hook's layout applied"
        );
        first
            .zoom_pane(WindowId(0), split.layout_token.clone(), target)
            .await
            .unwrap();
        let zoomed = window_where(&first, |w| {
            w.panes.iter().filter(|p| p.visible).count() == 1
        })
        .await;
        first
            .zoom_pane(WindowId(0), zoomed.layout_token.clone(), target)
            .await
            .unwrap();
        let unzoomed = window_where(&first, |w| w.panes.iter().all(|p| p.visible)).await;
        assert_eq!((unzoomed.width, unzoomed.height), (90, 25), "{version}");
        // Session and window management: names reach tmux literally, never as formats or options (quotes, #S, ~ and
        // a leading -); a window or pane is the lease's own; a killed pane leaves its window.
        let display = async |format: &str| {
            command(
                &core,
                &host,
                &["tmux", "display-message", "-p", "-t", "@0", format],
            )
            .await
        };
        first
            .rename_window(WindowId(0), "it's #S {x} ~".into())
            .await
            .unwrap();
        assert_eq!(
            display("#{window_name}").await,
            "it's #S {x} ~",
            "{version}"
        );
        first
            .rename_window(WindowId(0), "-wip".into())
            .await
            .unwrap();
        assert_eq!(display("#{window_name}").await, "-wip", "{version}");
        assert!(matches!(
            first.rename_window(WindowId(1), "not mine".into()).await,
            Err(CoreError::Rejected(Rejection::NotWindowOwner))
        ));
        first
            .rename_session("renamed #S 'box'".into())
            .await
            .unwrap();
        assert_eq!(
            display("#{session_name}").await,
            "renamed #S 'box'",
            "{version}"
        );
        let extra = unzoomed.panes.iter().find(|p| p.id != target).unwrap().id;
        first.kill_pane(extra).await.unwrap();
        window_where(&first, |w| w.panes.len() == panes).await;
        command(
            &core,
            &host,
            &["tmux", "set-hook", "-gu", "after-split-window"],
        )
        .await;
        first.size_window(WindowId(0), None, false).await.unwrap();
        assert_eq!(
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "show-window-options",
                    "-v",
                    "-t",
                    "@0",
                    "window-size"
                ]
            )
            .await,
            "latest"
        );
        assert_eq!(
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "show-window-options",
                    "-v",
                    "-t",
                    "@1",
                    "window-size"
                ]
            )
            .await,
            "manual"
        );
        first.detach();
        assert_eq!(second.snapshot().await.unwrap().windows.len(), 2);
        second.size_window(WindowId(1), None, false).await.unwrap();
        // A window the lease holds again is killed with its programs, and releasing it after is no error. Then the
        // session, which ends its leases, though with detach-on-destroy off tmux would move this client to another.
        second
            .size_window(WindowId(1), Some((120, 40)), true)
            .await
            .unwrap();
        second.kill_window(WindowId(1)).await.unwrap();
        assert_eq!(
            command(
                &core,
                &host,
                &["tmux", "list-windows", "-t", "$0", "-F", "#{window_id}"]
            )
            .await,
            "@0",
            "{version}"
        );
        second.size_window(WindowId(1), None, false).await.unwrap();
        command(&core, &host, &["tmux", "new-session", "-d", "-s", "other"]).await;
        command(
            &core,
            &host,
            &["tmux", "set-option", "-g", "detach-on-destroy", "off"],
        )
        .await;
        second.kill_session().await.unwrap();
        let gone = core
            .exec(
                &host,
                &[
                    "tmux".into(),
                    "has-session".into(),
                    "-t".into(),
                    "$0".into(),
                ],
            )
            .await
            .unwrap();
        assert_ne!(gone.exit_code, Some(0), "{version}");
        assert!(
            second.snapshot().await.is_err(),
            "{version}: the lease ended"
        );
        tokio::time::timeout(std::time::Duration::from_secs(5), async {
            while command(
                &core,
                &host,
                &["tmux", "list-clients", "-F", "#{client_control_mode}"],
            )
            .await
            .contains('1')
            {
                tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            }
        })
        .await
        .expect("the control client left the other session");
        // So does a session whose last window is killed: tmux moves the client to another session, and the lease ends.
        command(&core, &host, &["tmux", "new-session", "-d", "-s", "third"]).await;
        let third_info = core
            .list_sessions(&host, None)
            .await
            .unwrap()
            .into_iter()
            .find(|session| session.name == b"third")
            .unwrap();
        let target = format!("${}", third_info.id.0);
        let (third, _events) = core
            .open_session(host.clone(), &target, None, Some(third_info.identity))
            .await
            .unwrap();
        let only = third.snapshot().await.unwrap().windows[0].id;
        third.size_window(only, Some((80, 24)), true).await.unwrap();
        third.kill_window(only).await.unwrap();
        let gone = core
            .exec(
                &host,
                &[
                    "tmux".into(),
                    "has-session".into(),
                    "-t".into(),
                    target.clone(),
                ],
            )
            .await
            .unwrap();
        assert_ne!(gone.exit_code, Some(0), "{version}");
        tokio::time::timeout(std::time::Duration::from_secs(5), async {
            while third.snapshot().await.is_ok() {
                tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            }
        })
        .await
        .expect("the lease of a session whose last window went ended");
        third.detach();
        second.detach();
        core.shutdown().await.unwrap();
    }
}
