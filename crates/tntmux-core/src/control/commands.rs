//! Command/reply correlation for a `tmux -C` connection.
//!
//! tmux answers commands strictly in the order they were written:
//! every `%begin/%end` pair on the stream corresponds FIFO to a
//! command item on stdin (verified against real tmux captures). This
//! module owns that pairing: callers tag each command they send and
//! get the tag back with its `Reply`. Only replies flagged 1 answer
//! this client's own commands: tmux (3.2 and later) flags commands read
//! from a control client's stdin, while the commands of a hook that one
//! of them triggers (an `after-split-window`, say) reply with 0.
//!
//! Sans-I/O: `send` returns the exact line to write; the caller owns
//! the transport.

use std::collections::VecDeque;

use crate::control::frame::{Event, Reply};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CommandError {
    /// Empty commands elicit no reply, so they would silently desync
    /// the FIFO pairing.
    Empty,
    /// A `\n` inside a command would be parsed by tmux as TWO command
    /// lines and desync every reply after it.
    EmbeddedNewline,
}

impl std::fmt::Display for CommandError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CommandError::Empty => write!(f, "empty control-mode command"),
            CommandError::EmbeddedNewline => {
                write!(f, "control-mode command contains a newline")
            }
        }
    }
}

impl std::error::Error for CommandError {}

/// What an [`Event`] means once correlation is applied.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Correlated<T> {
    /// The reply to the oldest in-flight command.
    Reply(T, Reply),
    /// A reply with no command in flight: a protocol violation (or a
    /// bug in this client). Surfaced, never a panic; callers decide.
    Orphan(Reply),
    /// A reply to a command this client never sent (flags 0): a hook's,
    /// which answers nothing in flight.
    Foreign(Reply),
    /// Any non-reply event, passed through untouched.
    Notification(Event),
}

/// FIFO pairing of sent commands to their replies.
#[derive(Debug, Default)]
pub struct CommandQueue<T> {
    pending: VecDeque<T>,
}

impl<T> CommandQueue<T> {
    pub fn new() -> Self {
        CommandQueue {
            pending: VecDeque::new(),
        }
    }

    /// Number of commands awaiting a reply.
    pub fn in_flight(&self) -> usize {
        self.pending.len()
    }

    /// Tags of the commands awaiting a reply, oldest first.
    pub fn pending(&self) -> impl Iterator<Item = &T> {
        self.pending.iter()
    }

    /// Validate `cmd`, record `tag` as in-flight, and return the exact
    /// bytes to write (command + trailing `\n`).
    pub fn send(&mut self, cmd: &str, tag: T) -> Result<String, CommandError> {
        Self::validate(cmd)?;
        self.pending.push_back(tag);
        Ok(format!("{cmd}\n"))
    }

    /// A single parsed command list keeps synchronous query/capture items in
    /// the same tmux queue pass, even if the SSH stream splits arbitrarily.
    /// Each item gets its own reply. If the first errors, tmux skips the second;
    /// the caller must discard that known pending tag when handling the error.
    pub fn send_pair(
        &mut self,
        first: &str,
        first_tag: T,
        second: &str,
        second_tag: T,
    ) -> Result<String, CommandError> {
        Self::validate(first)?;
        Self::validate(second)?;
        self.pending.push_back(first_tag);
        self.pending.push_back(second_tag);
        Ok(format!("{first} ; {second}\n"))
    }

    /// Drop the known second item of a command pair after its first errors.
    pub fn discard_next(&mut self) -> Option<T> {
        self.pending.pop_front()
    }

    fn validate(cmd: &str) -> Result<(), CommandError> {
        if cmd.is_empty() {
            return Err(CommandError::Empty);
        }
        if cmd.contains('\n') {
            return Err(CommandError::EmbeddedNewline);
        }
        Ok(())
    }

    /// Route one parsed event: replies pair with the oldest pending
    /// tag, everything else passes through.
    pub fn on_event(&mut self, event: Event) -> Correlated<T> {
        match event {
            Event::Reply(reply) if reply.flags & 1 == 0 => Correlated::Foreign(reply),
            Event::Reply(reply) => match self.pending.pop_front() {
                Some(tag) => Correlated::Reply(tag, reply),
                None => Correlated::Orphan(reply),
            },
            other => Correlated::Notification(other),
        }
    }

    /// Drop all in-flight tags (reconnect: the old connection's
    /// replies are never coming).
    pub fn clear(&mut self) {
        self.pending.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(num: u64) -> Reply {
        Reply {
            time: 1,
            num,
            flags: 1,
            body: Vec::new(),
            error: false,
        }
    }

    #[test]
    fn fifo_pairing_across_notifications() {
        let mut q = CommandQueue::new();
        q.send("list-windows", "a").unwrap();
        q.send("list-panes", "b").unwrap();
        assert_eq!(q.in_flight(), 2);

        // A notification between replies must not consume a tag.
        let n = q.on_event(Event::WindowAdd {
            window: crate::control::frame::WindowId(3),
        });
        assert!(matches!(n, Correlated::Notification(_)));

        assert_eq!(
            q.on_event(Event::Reply(reply(0))),
            Correlated::Reply("a", reply(0))
        );
        assert_eq!(
            q.on_event(Event::Reply(reply(1))),
            Correlated::Reply("b", reply(1))
        );
        assert_eq!(q.in_flight(), 0);
    }

    #[test]
    fn error_reply_keeps_pairing() {
        let mut q = CommandQueue::new();
        q.send("bad-command", 7u32).unwrap();
        let mut r = reply(0);
        r.error = true;
        match q.on_event(Event::Reply(r)) {
            Correlated::Reply(7, r) => assert!(r.error),
            other => panic!("wrong correlation: {other:?}"),
        }
    }

    #[test]
    fn a_hooks_reply_answers_nothing_in_flight() {
        let mut q = CommandQueue::new();
        q.send("split-window -d -t %7", 1).unwrap();
        q.send("list-windows", 2).unwrap();
        let mut hook = reply(5);
        hook.flags = 0;
        assert!(matches!(
            q.on_event(Event::Reply(hook)),
            Correlated::Foreign(_)
        ));
        assert!(matches!(
            q.on_event(Event::Reply(reply(6))),
            Correlated::Reply(1, _)
        ));
        assert!(matches!(
            q.on_event(Event::Reply(reply(7))),
            Correlated::Reply(2, _)
        ));
    }

    #[test]
    fn orphan_reply_surfaced() {
        let mut q: CommandQueue<()> = CommandQueue::new();
        assert!(matches!(
            q.on_event(Event::Reply(reply(9))),
            Correlated::Orphan(_)
        ));
    }

    #[test]
    fn newline_and_empty_rejected() {
        let mut q = CommandQueue::new();
        assert_eq!(
            q.send("list-windows\nkill-server", ()),
            Err(CommandError::EmbeddedNewline)
        );
        assert_eq!(q.send("", ()), Err(CommandError::Empty));
        // Neither failed send left a tag behind.
        assert_eq!(q.in_flight(), 0);
    }

    #[test]
    fn clear_drops_in_flight() {
        let mut q = CommandQueue::new();
        q.send("x", 1).unwrap();
        q.clear();
        assert!(matches!(
            q.on_event(Event::Reply(reply(0))),
            Correlated::Orphan(_)
        ));
    }

    #[test]
    fn command_pair_is_one_line_with_two_replies_and_validates_before_queueing() {
        let mut q = CommandQueue::new();
        assert_eq!(
            q.send_pair("query", 1, "capture", 2).unwrap(),
            "query ; capture\n"
        );
        assert_eq!(q.in_flight(), 2);
        assert!(matches!(
            q.on_event(Event::Reply(reply(0))),
            Correlated::Reply(1, _)
        ));
        assert!(matches!(
            q.on_event(Event::Reply(reply(1))),
            Correlated::Reply(2, _)
        ));
        assert_eq!(q.send_pair("query", 1, "", 2), Err(CommandError::Empty));
        assert_eq!(
            q.send_pair("query\n", 1, "capture", 2),
            Err(CommandError::EmbeddedNewline)
        );
        assert_eq!(q.in_flight(), 0);
        q.send_pair("query", 1, "capture", 2).unwrap();
        q.on_event(Event::Reply(reply(2)));
        assert_eq!(q.discard_next(), Some(2));
        assert_eq!(q.discard_next(), None);
    }
}
