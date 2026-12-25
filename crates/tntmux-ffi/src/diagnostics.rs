use std::cell::Cell;
use std::panic::{AssertUnwindSafe, PanicHookInfo, catch_unwind};
use std::sync::{Arc, Mutex, Once, OnceLock};
use std::time::{Duration, Instant};

use log::{Log, Metadata, Record};
use tntmux_core::diagnostics::TARGET;

pub(super) const WINDOW: Duration = Duration::from_secs(10);
pub(super) const BURST: u8 = 16;
pub(super) const PANIC_BURST: u8 = 8;

const MAX_PANIC_THREAD_CHARS: usize = 40;
const MAX_PANIC_FILE_CHARS: usize = 96;
const MAX_PANIC_MESSAGE_CHARS: usize = 160;
const UNIFFI_CALLBACK_FAILURE_PREFIX: &str = "Callback interface failure:";
const SECRET_MARKERS: [&str; 9] = [
    "-----begin ",
    "putty-user-key-file-",
    "tskey-",
    "ssh-rsa ",
    "ssh-ed25519 ",
    "sk-ssh-ed25519",
    "ssh-dss ",
    "ecdsa-sha2-",
    "sk-ecdsa-sha2-",
];
const MAX_SECRET_MARKER_CHARS: usize = 20;

/// Receives TNTmux's safe diagnostic messages: warnings that TNTmux logs to
/// its diagnostics target (at most 16 every 10 seconds), plus sanitized Rust
/// panic summaries (at most 8 every 10 seconds, isolated from the warning
/// budget).
///
/// Install it with [`install_diagnostic_listener`]. The core calls it on the
/// thread that logs the message or panics. Implementations must return promptly,
/// must not panic or throw an exception, and must never call into the core. A
/// panic or exception during warning delivery is caught; panicking or throwing
/// while handling a Rust panic aborts the process.
#[uniffi::export(with_foreign)]
pub trait DiagnosticListener: Send + Sync {
    /// Receives one message. The first rate-limited record after a 10-second
    /// window that dropped some ends with ` suppressed=<count>`.
    fn on_diagnostic(&self, message: String);
}

static LOGGER: DiagnosticLogger = DiagnosticLogger;
static RELAY: OnceLock<Option<Relay>> = OnceLock::new();
static PANIC_HOOK_ONCE: Once = Once::new();

thread_local! {
    static IN_PANIC_HOOK: Cell<bool> = const { Cell::new(false) };
    static IN_DIAGNOSTIC_LISTENER: Cell<bool> = const { Cell::new(false) };
}

struct FlagGuard(&'static std::thread::LocalKey<Cell<bool>>);

impl FlagGuard {
    fn try_enter(key: &'static std::thread::LocalKey<Cell<bool>>) -> Option<Self> {
        let entered = key
            .try_with(|flag| {
                if flag.get() {
                    false
                } else {
                    flag.set(true);
                    true
                }
            })
            .unwrap_or(false);
        entered.then(|| Self(key))
    }

    fn is_active(key: &'static std::thread::LocalKey<Cell<bool>>) -> bool {
        key.try_with(Cell::get).unwrap_or(false)
    }
}

impl Drop for FlagGuard {
    fn drop(&mut self) {
        let _ = self.0.try_with(|flag| flag.set(false));
    }
}

/// Installs `listener` as the process's diagnostic sink, for the life of the
/// process, and installs the chained Rust panic hook.
///
/// Install it before creating the first [`TntmuxCore`](crate::TntmuxCore).
/// The first call wins: later calls keep the first listener. Returns false
/// when another logger already owned the process's Rust `log` facade at the
/// first call.
#[uniffi::export]
pub fn install_diagnostic_listener(listener: Arc<dyn DiagnosticListener>) -> bool {
    install_panic_hook();
    RELAY
        .get_or_init(|| {
            log::set_logger(&LOGGER).ok()?;
            log::set_max_level(log::LevelFilter::Warn);
            Some(Relay::new(listener, Instant::now()))
        })
        .is_some()
}

/// Installs a once-initialized, chained, re-entrancy-guarded panic hook that
/// forwards sanitized panic locations and messages to the installed
/// [`DiagnosticListener`] on a budget independent of warning bursts.
pub(super) fn install_panic_hook() {
    PANIC_HOOK_ONCE.call_once(|| {
        let previous = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            handle_panic_with_guard(
                || {
                    if let Some(Some(relay)) = RELAY.get() {
                        relay.forward_panic(format_panic_record(info), Instant::now());
                    }
                },
                || previous(info),
            );
        }));
    });
}

pub(super) fn handle_panic_with_guard(emit: impl FnOnce(), chain: impl FnOnce()) {
    let Some(_guard) = FlagGuard::try_enter(&IN_PANIC_HOOK) else {
        return;
    };
    // Skip listener emission if this panic happened inside `on_diagnostic`,
    // preventing recursive re-entry and `MustAbort::PanicInHook` while still
    // chaining to the previous hook.
    if !FlagGuard::is_active(&IN_DIAGNOSTIC_LISTENER) {
        emit();
    }
    chain();
}

pub(super) fn format_panic_record(info: &PanicHookInfo<'_>) -> String {
    let thread = std::thread::current();
    let thread_label = format_thread_label(thread.name().unwrap_or(""));
    let location = info.location().map_or_else(
        || "unknown".to_string(),
        |loc| {
            format!(
                "{}:{}:{}",
                relative_panic_file(loc.file()),
                loc.line(),
                loc.column()
            )
        },
    );
    let payload = info
        .payload_as_str()
        .map(sanitize_panic_payload)
        .filter(|text| !text.is_empty());
    match payload {
        Some(message) => format!("rust.panic thread={thread_label} loc={location} msg={message}"),
        None => format!("rust.panic thread={thread_label} loc={location}"),
    }
}

pub(super) fn format_thread_label(raw: &str) -> String {
    let clean = sanitize_panic_text(raw, MAX_PANIC_THREAD_CHARS).replace(' ', "_");
    if clean.is_empty() {
        "unnamed".to_string()
    } else {
        clean
    }
}

pub(super) fn sanitize_panic_payload(raw: &str) -> String {
    // UniFFI converts foreign Kotlin exceptions into a panic whose message
    // embeds the raw Kotlin exception and stack trace. Collapse it to a fixed
    // token so `events::shielded`'s PII boundary stays intact.
    if raw.starts_with(UNIFFI_CALLBACK_FAILURE_PREFIX) {
        return "callback_interface_failure".to_string();
    }
    sanitize_panic_text(raw, MAX_PANIC_MESSAGE_CHARS)
}

pub(super) fn relative_panic_file(file: &str) -> String {
    let normalized = file.replace('\\', "/");
    let stripped = if let Some(idx) = normalized.rfind("/crates/tntmux-") {
        &normalized[idx + 1..]
    } else if normalized.starts_with("crates/tntmux-") {
        normalized.as_str()
    } else if let Some(idx) = normalized.rfind('/') {
        &normalized[idx + 1..]
    } else {
        normalized.as_str()
    };
    let clean = sanitize_panic_text(stripped, MAX_PANIC_FILE_CHARS).replace(' ', "_");
    if clean.is_empty() {
        "unknown".to_string()
    } else {
        clean
    }
}

pub(super) fn sanitize_panic_text(raw: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    // Bound work and allocation to the emitted prefix plus enough lookahead to
    // detect secret markers that straddle the truncation boundary.
    let scan_limit = max_chars.saturating_add(MAX_SECRET_MARKER_CHARS);
    let mut out = String::with_capacity(raw.len().min(scan_limit));
    let mut out_chars = 0usize;
    let mut truncated = false;
    let mut pending_space = false;
    let mut chars = raw.chars().peekable();

    while let Some(ch) = chars.next() {
        if ch == '\x1b' {
            skip_ansi_escape(&mut chars);
            if !out.is_empty() {
                pending_space = true;
            }
            continue;
        }
        if ch.is_whitespace() || ch.is_control() {
            if !out.is_empty() {
                pending_space = true;
            }
            continue;
        }
        if pending_space {
            if out_chars >= scan_limit {
                truncated = true;
                break;
            }
            out.push(' ');
            out_chars += 1;
            pending_space = false;
        }
        if out_chars >= scan_limit {
            truncated = true;
            break;
        }
        out.push(ch);
        out_chars += 1;
    }

    if out.is_empty() {
        return out;
    }
    let lower = out.to_ascii_lowercase();
    if SECRET_MARKERS.iter().any(|marker| lower.contains(marker)) {
        return "[redacted]".to_string();
    }
    if !truncated && out_chars <= max_chars {
        return out;
    }
    let keep = max_chars.saturating_sub(1);
    let mut clipped: String = out.chars().take(keep).collect();
    clipped.push('…');
    clipped
}

fn skip_ansi_escape(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) {
    match chars.peek().copied() {
        Some('[') => {
            chars.next();
            for ch in chars.by_ref() {
                if ('@'..='~').contains(&ch) {
                    break;
                }
            }
        }
        Some(']') => {
            chars.next();
            while let Some(ch) = chars.next() {
                if ch == '\x07' {
                    break;
                }
                if ch == '\x1b' && chars.peek() == Some(&'\\') {
                    chars.next();
                    break;
                }
            }
        }
        Some(_) => {
            chars.next();
        }
        None => {}
    }
}

struct DiagnosticLogger;

impl Log for DiagnosticLogger {
    fn enabled(&self, metadata: &Metadata<'_>) -> bool {
        metadata.target() == TARGET && metadata.level() <= log::Level::Warn
    }

    fn log(&self, record: &Record<'_>) {
        if self.enabled(record.metadata())
            && !FlagGuard::is_active(&IN_DIAGNOSTIC_LISTENER)
            && !FlagGuard::is_active(&IN_PANIC_HOOK)
            && let Some(Some(relay)) = RELAY.get()
        {
            relay.forward(record.args(), Instant::now());
        }
    }

    fn flush(&self) {}
}

pub(super) struct Relay {
    listener: Arc<dyn DiagnosticListener>,
    window: Mutex<RateLimit>,
    panic_window: Mutex<RateLimit>,
}

impl Relay {
    pub(super) fn new(listener: Arc<dyn DiagnosticListener>, now: Instant) -> Self {
        Self {
            listener,
            window: Mutex::new(RateLimit::new(now, BURST)),
            panic_window: Mutex::new(RateLimit::new(now, PANIC_BURST)),
        }
    }

    pub(super) fn forward(&self, message: &std::fmt::Arguments<'_>, now: Instant) {
        let Some(_guard) = FlagGuard::try_enter(&IN_DIAGNOSTIC_LISTENER) else {
            return;
        };
        let admitted = self
            .window
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .admit(now);
        if let Some(suppressed) = admitted {
            // Neither the mutex nor a logging callback is used to report a
            // failure in the listener itself.
            let _ = catch_unwind(AssertUnwindSafe(|| {
                let entry = if suppressed == 0 {
                    message.to_string()
                } else {
                    format!("{message} suppressed={suppressed}")
                };
                self.listener.on_diagnostic(entry);
            }));
        }
    }

    /// Delivers a sanitized Rust panic summary on its own burst budget so
    /// warning saturation never drops panics while repeating caught panics
    /// cannot flood JNI or evict earlier warnings.
    pub(super) fn forward_panic(&self, message: String, now: Instant) {
        let Some(_guard) = FlagGuard::try_enter(&IN_DIAGNOSTIC_LISTENER) else {
            return;
        };
        let admitted = self
            .panic_window
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .admit(now);
        if let Some(suppressed) = admitted {
            let entry = if suppressed == 0 {
                message
            } else {
                format!("{message} suppressed={suppressed}")
            };
            // Inside a real Rust panic hook, panicking in `on_diagnostic` hits
            // `MustAbort::PanicInHook`; `catch_unwind` still shields direct or
            // non-hook callers.
            let _ = catch_unwind(AssertUnwindSafe(|| {
                self.listener.on_diagnostic(entry);
            }));
        }
    }
}

struct RateLimit {
    started: Instant,
    burst: u8,
    sent: u8,
    suppressed: u64,
}

impl RateLimit {
    fn new(now: Instant, burst: u8) -> Self {
        Self {
            started: now,
            burst,
            sent: 0,
            suppressed: 0,
        }
    }

    /// Report the previous window's dropped records with the first entry
    /// in the new window. No timers or work when there are no warnings.
    fn admit(&mut self, now: Instant) -> Option<u64> {
        if now.saturating_duration_since(self.started) >= WINDOW {
            self.started = now;
            self.sent = 0;
        }
        if self.sent == self.burst {
            self.suppressed = self.suppressed.saturating_add(1);
            return None;
        }
        self.sent += 1;
        Some(std::mem::take(&mut self.suppressed))
    }
}
