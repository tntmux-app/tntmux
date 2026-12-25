use std::cell::Cell;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use log::Metadata;
use tntmux_core::diagnostics::TARGET;

use crate::diagnostics::{
    BURST, PANIC_BURST, Relay, WINDOW, format_thread_label, handle_panic_with_guard,
    relative_panic_file, sanitize_panic_payload, sanitize_panic_text,
};
use crate::runtime::RuntimeOwner;
use crate::{DiagnosticListener, install_diagnostic_listener};

struct Collector(Mutex<Vec<String>>);

impl DiagnosticListener for Collector {
    fn on_diagnostic(&self, message: String) {
        if message == "panic" || message == "reentrant-warning-panic" {
            panic!("callback failure");
        }
        self.0.lock().unwrap().push(message);
    }
}

#[test]
fn the_installed_listener_receives_only_safe_warnings_and_panics() {
    let collector = Arc::new(Collector(Mutex::new(Vec::new())));
    assert!(install_diagnostic_listener(collector.clone()));
    assert!(install_diagnostic_listener(Arc::new(Collector(
        Mutex::new(Vec::new())
    ))));
    assert!(
        !log::logger().enabled(
            &Metadata::builder()
                .target(TARGET)
                .level(log::Level::Info)
                .build()
        )
    );
    log::warn!(target: "unrelated", "unrelated_secret_marker");
    log::warn!(target: TARGET, "test.installation");
    // A listener panic during warning delivery must not re-enter `on_diagnostic`
    // via the panic hook or end the process.
    log::warn!(target: TARGET, "reentrant-warning-panic");
    log::logger().flush();

    // Panics in both `block_on` (&str, String, and non-string payloads) and
    // spawned Tokio tasks reach the installed listener.
    let runtime = RuntimeOwner::new().unwrap();
    let _ = runtime.block_on(async { panic!("block_on panic probe") });
    let owned = String::from("formatted panic probe 42");
    let _ = runtime.block_on(async move { panic!("{owned}") });
    let _ = runtime.block_on(async { std::panic::panic_any(42u32) });
    let handle = runtime
        .spawn(async { panic!("spawned task panic probe") })
        .unwrap();
    let join_err = runtime.block_on(handle).unwrap().unwrap_err();
    assert!(join_err.is_panic());
    runtime.take().unwrap().shutdown_background();

    // Release the lock before asserting so a failing assertion never deadlocks
    // against the installed panic hook.
    let entries = collector.0.lock().unwrap().clone();
    assert!(entries.iter().any(|message| message == "test.installation"));
    assert!(
        !entries
            .iter()
            .any(|message| message.contains("unrelated_secret_marker"))
    );
    assert!(
        !entries
            .iter()
            .any(|message| message.contains("callback failure"))
    );
    assert!(entries.iter().any(|message| {
        message.starts_with("rust.panic ")
            && message.contains("loc=crates/tntmux-ffi/src/diagnostics_tests.rs:")
            && message.contains("msg=block_on panic probe")
    }));
    assert!(entries.iter().any(|message| {
        message.starts_with("rust.panic ")
            && message.contains("loc=crates/tntmux-ffi/src/diagnostics_tests.rs:")
            && message.contains("msg=formatted panic probe 42")
    }));
    assert!(entries.iter().any(|message| {
        message.starts_with("rust.panic ")
            && message.contains("loc=crates/tntmux-ffi/src/diagnostics_tests.rs:")
            && !message.contains("msg=")
    }));
    assert!(entries.iter().any(|message| {
        message.starts_with("rust.panic ")
            && message.contains("thread=tntmux-core")
            && message.contains("loc=crates/tntmux-ffi/src/diagnostics_tests.rs:")
            && message.contains("msg=spawned task panic probe")
    }));
}

#[test]
fn overload_is_summarized_and_panics_use_an_independent_budget() {
    let now = Instant::now();
    let collector = Arc::new(Collector(Mutex::new(Vec::new())));
    let relay = Relay::new(collector.clone(), now);
    relay.forward(&format_args!("panic"), now);
    for _ in 0..BURST {
        relay.forward(&format_args!("warning"), now);
    }
    assert_eq!(collector.0.lock().unwrap().len(), usize::from(BURST - 1));

    // Even while the warning burst window is saturated, panics are admitted on
    // their own budget, and repeating caught panics are bounded independently.
    for idx in 0..=PANIC_BURST {
        relay.forward_panic(
            format!("rust.panic thread=tntmux-core loc=test.rs:{idx}:1"),
            now,
        );
    }
    relay.forward_panic("panic".into(), now);
    let after_panics = collector.0.lock().unwrap().clone();
    assert_eq!(
        after_panics.len(),
        usize::from(BURST - 1) + usize::from(PANIC_BURST)
    );
    assert_eq!(
        after_panics.last().unwrap(),
        "rust.panic thread=tntmux-core loc=test.rs:7:1"
    );

    relay.forward(&format_args!("next"), now + WINDOW);
    assert_eq!(
        collector.0.lock().unwrap().last().unwrap(),
        "next suppressed=1"
    );
    relay.forward_panic("rust.panic after_window".into(), now + WINDOW);
    assert_eq!(
        collector.0.lock().unwrap().last().unwrap(),
        "rust.panic after_window suppressed=2"
    );
    relay.forward(&format_args!("later"), now + 2 * WINDOW);
    assert_eq!(collector.0.lock().unwrap().last().unwrap(), "later");
}

#[test]
fn panic_sanitization_strips_paths_ansi_controls_callbacks_and_secrets() {
    assert_eq!(
        relative_panic_file("/home/dev/work/tntmux/crates/tntmux-core/src/actor.rs"),
        "crates/tntmux-core/src/actor.rs"
    );
    assert_eq!(
        relative_panic_file(r"C:\src\tntmux\crates\tntmux-ffi\src\runtime.rs"),
        "crates/tntmux-ffi/src/runtime.rs"
    );
    assert_eq!(
        relative_panic_file("/home/alice/crates/private-repo/src/lib.rs"),
        "lib.rs"
    );
    assert_eq!(relative_panic_file("/tmp/other/file.rs"), "file.rs");
    assert_eq!(relative_panic_file("bare_file.rs"), "bare_file.rs");
    assert_eq!(relative_panic_file("/tmp/trailing/"), "unknown");
    assert_eq!(
        relative_panic_file("crates/tntmux-core/src/lib.rs"),
        "crates/tntmux-core/src/lib.rs"
    );
    assert_eq!(format_thread_label("GLThread 42"), "GLThread_42");
    assert_eq!(format_thread_label("   \t\n"), "unnamed");

    assert_eq!(sanitize_panic_text("anything", 0), "");
    assert_eq!(sanitize_panic_text("   \n\t\x07", 40), "");
    assert_eq!(
        sanitize_panic_text("line1\n\tline2\r\x07", 40),
        "line1 line2"
    );
    assert_eq!(
        sanitize_panic_text(
            "\x1b[31mred\x1b[0m \x1b]0;title\x07ok\x1b]2;st\x1b\\end",
            40
        ),
        "red ok end"
    );
    assert_eq!(
        sanitize_panic_text("-----BEGIN OPENSSH PRIVATE KEY-----", 80),
        "[redacted]"
    );
    assert_eq!(
        sanitize_panic_text("PuTTY-User-Key-File-3: ssh-ed25519", 80),
        "[redacted]"
    );
    assert_eq!(
        sanitize_panic_text("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA", 80),
        "[redacted]"
    );
    assert_eq!(
        sanitize_panic_text("leaked tskey-api-12345 token", 80),
        "[redacted]"
    );
    assert_eq!(
        sanitize_panic_payload(
            "Callback interface failure: UnexpectedUniFFICallbackError(reason: host=secret.example)"
        ),
        "callback_interface_failure"
    );
    let truncated = sanitize_panic_text("😀".repeat(10).as_str(), 4);
    assert_eq!(truncated, "😀😀😀…");
}

#[test]
fn panic_hook_guard_blocks_reentrancy_and_always_chains() {
    let emit_calls = Cell::new(0usize);
    let chain_calls = Cell::new(0usize);

    handle_panic_with_guard(
        || {
            emit_calls.set(emit_calls.get() + 1);
            // Re-entering while emit is active must be ignored by the guard.
            handle_panic_with_guard(
                || emit_calls.set(emit_calls.get() + 100),
                || chain_calls.set(chain_calls.get() + 100),
            );
        },
        || {
            chain_calls.set(chain_calls.get() + 1);
            // Re-entering while chaining must also be ignored by the guard.
            handle_panic_with_guard(
                || emit_calls.set(emit_calls.get() + 100),
                || chain_calls.set(chain_calls.get() + 100),
            );
        },
    );

    assert_eq!(emit_calls.get(), 1);
    assert_eq!(chain_calls.get(), 1);

    // After the guard drops, subsequent calls on the same thread run normally.
    handle_panic_with_guard(
        || emit_calls.set(emit_calls.get() + 1),
        || chain_calls.set(chain_calls.get() + 1),
    );
    assert_eq!(emit_calls.get(), 2);
    assert_eq!(chain_calls.get(), 2);
}
