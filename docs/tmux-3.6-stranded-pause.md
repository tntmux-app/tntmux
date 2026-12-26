# tmux 3.6: a stranded `%pause`

With flow control on (`refresh-client -f pause-after=N`), tmux 3.6 can decide to
pause a pane and queue its `%pause %N` notification, but not deliver it. The
line waits in the client's queue until tmux writes another line to that client,
such as a notification or a command's reply. If the session is otherwise idle,
that can take indefinitely long. The bug was found on tmux 3.6; the same code is
in 3.2a through 3.8.

Meanwhile, tmux has discarded the pane's queued output for that client, and
stopped reading the pane's pty while the client's unsent output was backed up. A
client that waits for `%pause` before it acts, as the protocol documents, sees a
pane that has gone silent with no signal. The failure is a race: in TNTmux's
tests over SSH it happened in about a quarter of the runs.

## The cause

In tmux 3.6's `control.c`:

1. A client stops reading. A flooding pane's blocks queue up and age past
   `pause_age`, and tmux stops reading the pane's pty
   (`server_client_check_pane_buffer()`).
2. The client reads again, and `control_write_callback()` runs. Its first step,
   `control_flush_all_blocks()`, finds nothing to flush.
3. `control_write_pending()` calls `control_check_age()`, which decides to pause
   the pane, discards the pane's blocks, and calls `control_write("%pause %N")`.
   The queue isn't empty at that moment, so `control_write()` stores the line as
   a zero-size block, and enables the write event.
4. The pane leaves the pending list, so the callback's loop ends having written
   nothing.
5. The callback's tail finds the output buffer empty, and disables the write
   event again.

Only the write callback flushes stored lines, and it runs only when the output
buffer drains. The buffer is empty, and nothing refills it, so `%pause` waits
for the next line written to the client. Any notification stored at step 3
strands the same way.

A fix in tmux would call `control_flush_all_blocks()` again after the callback's
loop, or turn off the write event only when no zero-size line block leads the
queue.

## How TNTmux handles it

Any line that tmux writes to the client delivers the stranded `%pause`. A
command's reply re-enables the write event from outside the callback, and the
first flush delivers the stored line before the reply's `%begin`.

- **The app** turns on flow control with a two-second pause limit when it
  attaches (`TerminalController`). The core doesn't watch for a stranded pause.
  The next command the app sends, such as keys you type, a resize, or a capture,
  delivers it; the app then runs automatic two-phase recovery (brief settle +
  `:continue`, then periodic `refresh_paused_pane` updates under a compact
  **Throttled** / **Resume** pill, falling back to **Continue output** only on a
  non-retryable failure).
- **The core's rule** is in the doc comment on
  `SessionClient::enable_flow_control`
  (`crates/tntmux-core/src/control/model/output.rs`): when a busy pane goes
  silent right after a large backlog drains, send any cheap command. Re-sending
  `refresh-client -f pause-after=1` is idempotent.
- **The conformance test's flood case**
  (`crates/tntmux-core/tests/live_openssh/control_conformance_remote.rs`)
  re-sends the flow-control command after each quiet probe, so a stranded
  `%pause` can't fail it.
- **The device tests** stop the app before they reseed a pane that a flood case
  used, since a lingering control client's backlog can keep tmux from reading
  the pane (`scripts/android/run-device-tests.sh`).

## Reproducing it

The flooded pane must be the only pending pane when tmux decides to pause it,
and the client's output buffer must drain to exactly zero in the same callback.
Megabytes of buffering between tmux and the client, such as an SSH connection's,
make that likely. A local Unix socket often delivers the line, because tmux then
decides in `control_write_output()` instead.

1. Start a server with logging: `tmux -L repro -vv new-session -d`. Attach a
   control client through something that buffers, such as `ssh localhost tmux -L
   repro -C attach`.
2. Send `refresh-client -f pause-after=1` on the control client.
3. From a shell, flood the pane: `tmux -L repro send-keys 'yes xxxxxxxx…'
   Enter`, with about 400 characters of `x`. An attached ordinary client would
   change when tmux stops reading the pane.
4. Stop reading the control client's output for about 3 seconds.
5. Read everything available.
6. If no `%pause` line arrives within about 30 seconds, the line is stranded.
   The server log shows `storing line: %pause` with no flush after it. Send any
   command, and `%pause` arrives before its `%begin`.

Since the failure is a race, repeat steps 3 to 6 a few times. A regression test
can assert that `%pause` arrives within a bound after step 5 without the client
writing anything, or that the server log flushes each `storing line: %pause`
within the run.
