use super::rows::{parse_pane_command_with_pid, parse_pane_id};
use super::{Issue, PaneMetadata, SessionClient, Tag};

/// Authoritative shell titles, delivered through the existing metadata stream.
pub const PANE_TITLE_SUBSCRIPTION: &str = "tntmux-ptitle";
// tmux's screen_set_title/utf8_isvalid rejects ASCII controls (including tabs
// and newlines). Read this printable UTF-8 value verbatim: shell quoting would
// escape literal backslashes/spaces rather than improve control-mode framing.
pub(super) const PANE_TITLE_FORMAT: &str = "#{pane_title}";

/// Each pane's program, for the app's program plugins (docs/program-plugins.md, "Where it plugs
/// in"): `1:<mode>;<pid>` if the pane is in one or more of tmux's modes (with tmux's sanitized
/// `pane_mode`, such as `copy-mode` or `view-mode`), else `0;<pid>`, then its foreground command,
/// as in `0;1234 codex` or `1:copy-mode;1234 less`. Keeping `<mode>;<pid>` before the first space
/// keeps the untrusted process name isolated after it while detecting `respawn-pane` via
/// `#{pane_pid}` changes without adding a separate subscription. The command is read once: the
/// substitution empties a name with anything outside `[A-Za-z0-9._+-]` that the regular expression
/// library can match, and `=32` cuts it to 32 characters and drops control characters (tmux 3.2a
/// to 3.8). So no process's name can forge a control-mode line, even where the library leaves a
/// name, or bytes it can't read, as they were: keep `=32`, and the byte-level check below, which
/// takes anything else as no command. A dead pane (`remain-on-exit`) has no command: tmux would
/// give the command it started with, though nothing runs there.
pub const PANE_COMMAND_SUBSCRIPTION: &str = "tntmux-pcmd";
/// The format [`PANE_COMMAND_SUBSCRIPTION`] gives each pane's program and pid by, and each seed's `list-panes` too.
/// Dead panes on tmux 3.8 report an empty `#{pane_pid}`, which falls back to `0`.
pub const PANE_COMMAND_FORMAT: &str = "#{?pane_in_mode,1:#{s/.*[^a-z0-9_-].*//;=32:pane_mode},0};#{?pane_pid,#{pane_pid},0} #{?pane_dead,,#{s/.*[^A-Za-z0-9._+-].*//;=32:pane_current_command}}";

/// What every seed subscribes each pane to, in order.
pub(super) const PANE_SUBSCRIPTIONS: [(&str, &str); 2] = [
    (PANE_TITLE_SUBSCRIPTION, PANE_TITLE_FORMAT),
    (PANE_COMMAND_SUBSCRIPTION, PANE_COMMAND_FORMAT),
];

/// A `subscribe`/`unsubscribe` argument tmux's command line would
/// misparse. Rejected up front: a bad subscription command desyncs
/// nothing, but a format smuggled out of its quotes could run as a
/// different command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SubscribeError {
    /// Names head the `name:what:format` triple: non-empty, no `:`,
    /// quotes, whitespace, or newline.
    BadName,
    /// Targets are ids (`@*`, `%3`, …): same byte rules as names.
    BadTarget,
    /// Formats ride inside single quotes: no `'`, no newline.
    BadFormat,
}

impl std::fmt::Display for SubscribeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SubscribeError::BadName => write!(f, "invalid subscription name"),
            SubscribeError::BadTarget => write!(f, "invalid subscription target"),
            SubscribeError::BadFormat => write!(f, "invalid subscription format"),
        }
    }
}

impl std::error::Error for SubscribeError {}

impl SessionClient {
    /// Subscribe `name` to `format` (`refresh-client -B`).
    /// `target`: `None` checks the format for the attached session
    /// only; otherwise a pane/window id or `%*`/`@*` for all panes/
    /// windows. tmux reports changes via `%subscription-changed` at
    /// most once a second. Only pane title and program updates change the model.
    pub fn subscribe(
        &mut self,
        name: &str,
        target: Option<&str>,
        format: &str,
    ) -> Result<Vec<String>, SubscribeError> {
        if !valid_subscription_word(name) {
            return Err(SubscribeError::BadName);
        }
        let target = target.unwrap_or("");
        if !target.is_empty() && !valid_subscription_word(target) {
            return Err(SubscribeError::BadTarget);
        }
        if format.is_empty() || format.contains(['\'', '\n']) {
            return Err(SubscribeError::BadFormat);
        }
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("refresh-client -B '{name}:{target}:{format}'"),
            Tag::Subscribe,
        );
        Ok(out)
    }

    /// Remove a subscription added with [`Self::subscribe`] (its last
    /// values stay in the model until overwritten).
    pub fn unsubscribe(&mut self, name: &str) -> Result<Vec<String>, SubscribeError> {
        if !valid_subscription_word(name) {
            return Err(SubscribeError::BadName);
        }
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("refresh-client -B {name}"),
            Tag::Subscribe,
        );
        Ok(out)
    }

    /// Ids arrive as `$sid @wid wind %pid …`; the pane id is only needed
    /// for the title and program subscriptions this client consumes.
    pub(super) fn on_subscription(
        &mut self,
        name: &str,
        args: &[String],
        value: Vec<u8>,
        out: &mut Vec<String>,
    ) -> Option<PaneMetadata> {
        let title = name == PANE_TITLE_SUBSCRIPTION;
        if !title && name != PANE_COMMAND_SUBSCRIPTION {
            return None;
        }
        let Some(pane) = args.iter().find_map(|arg| parse_pane_id(arg.as_bytes())) else {
            self.issues.push(Issue::BadFormatLine {
                line: args.join(" ").into_bytes(),
            });
            return None;
        };
        // A notification racing the pane's removal never brings it back.
        if title {
            let state = self.model.panes.get_mut(&pane)?;
            state.title.clone_from(&value);
            Some(PaneMetadata::Title { pane, title: value })
        } else {
            let (command, pid) = parse_pane_command_with_pid(&value)?;
            let state = self.model.panes.get_mut(&pane)?;
            let respawned = matches!((state.pid, pid), (Some(old), Some(new)) if old != new);
            if let Some(pid) = pid {
                state.pid = Some(pid);
            }
            state.command = Some(command.clone());
            if respawned {
                self.on_pane_respawned(pane, out);
            }
            Some(PaneMetadata::Command { pane, command })
        }
    }
}

/// Bytes safe for the unquoted/`'…'`-quoted parts of a
/// `refresh-client -B` argument: no separators (`:`), quotes,
/// whitespace, or newlines.
fn valid_subscription_word(word: &str) -> bool {
    !word.is_empty() && !word.contains([':', '\'', '"', ' ', '\t', '\n'])
}
