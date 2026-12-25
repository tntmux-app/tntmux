#!/usr/bin/env python3
"""TNTmux smoke test (SSH exec channels + tmux control mode).

Vets the TNTmux architecture with stock tools over plain SSH exec channels:
  * list:   ssh host tmux list-sessions       (exec channel, no pty)
  * check:  ssh host tmux -C attach ...       driven non-interactively over
            pipes: inject a key via send-keys, assert %output flows, assert
            a clean %exit on stdin EOF. This is byte-for-byte the shape
            TNTmux's control client uses.
  * attach: the same control channel, interactive — type control-mode
            commands and watch raw notifications.

Why plain -C (never -CC, never a pty): -CC exists for interactive terminals
(iTerm2) and requires a tty on stdin (tcgetattr), which would force `ssh -tt`
and put a remote pty in the path — termios hazards (OPOST turns \\n into \\r\\n,
IXON freezes the stream on ^S, ISIG) plus a raw-mode race. Single -C works over
pipes with no pty anywhere.

Why exec channels and not a forwarded socket: stock `tmux attach` must pass its
tty file descriptors to the server (SCM_RIGHTS), which cannot cross machines,
and a local control client over a forwarded socket would have to reimplement the
binary imsg handshake. A remote `tmux -C` runs the handshake with its own server
(always version-matched), renders nothing, and needs no forwarding — any
tailscaled --ssh or plain sshd works without ACL overrides
(tailscale/tailscale#4129).

Usage:
  scripts/smoke-exec.py [options] <host>             list remote sessions
  scripts/smoke-exec.py -c [-t session] <host>       automated control-mode check
  scripts/smoke-exec.py -a [-t session] <host>       interactive control-mode attach
  scripts/smoke-exec.py -b [-n name] <host>          create a session if none exists

Options:
  -u USER     remote SSH user          (default: your local user / ssh config)
  -s PATH     remote tmux socket path  (passed to the remote tmux as -S)
  -a          interactive control-mode attach (optionally -t SESSION)
  -c          automated control-mode check (creates -n NAME if needed)
  -t SESSION  session for -a / -c
  -b          bootstrap: `ssh host tmux new-session -d` if no server is up
  -n NAME     session name for -b and -c bootstrap (default: tntmux-smoke)
  -h          this help

Dependencies: python3, ssh; tmux on the remote only.
"""

import getopt
from pathlib import Path
import shutil
import subprocess
import sys
import threading
import time

PROG = Path(sys.argv[0]).name
SSH_BASE_OPTS = [
    "-o",
    "BatchMode=yes",
    "-o",
    "ConnectTimeout=10",
    "-o",
    "ServerAliveInterval=15",
    "-o",
    "ServerAliveCountMax=3",
]


def die(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def note(message):
    print(f"==> {message}")


def sq(word):
    """Shell-quotes one word for the remote shell using POSIX single quotes."""
    return "'" + word.replace("'", "'\\''") + "'"


def build_remote_cmd(remote_sock, tmux_args):
    sock = f"-S {sq(remote_sock)} " if remote_sock else ""
    return f"tmux {sock}{tmux_args}"


def normalize_returncode(code):
    return 128 + (-code) if code < 0 else code


def rtmux(dest, remote_sock, tmux_args, capture=False, merge_stderr=False):
    cmd = [
        "ssh",
        *SSH_BASE_OPTS,
        dest,
        build_remote_cmd(remote_sock, tmux_args),
    ]
    if capture:
        return subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT if merge_stderr else subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    return subprocess.run(cmd)


def list_or_explain(dest, remote_sock):
    result = rtmux(
        dest, remote_sock, "list-sessions", capture=True, merge_stderr=True
    )
    if result.returncode == 0:
        note("remote sessions:")
        print(result.stdout.rstrip("\n"))
        return 0
    err = result.stdout.strip()
    # tmux's two dead-server messages, matching core's failure.rs classification:
    # "no server running on <sock>" for a stale socket, "error connecting to
    # <sock>" for a missing one.
    if "no server running" in err or "error connecting to" in err:
        return 2
    die(f"list failed: {err}")


def probe_once(dest, remote_sock, session, wait_seconds):
    """Attaches over pipe stdio, injects a ping command, and waits before EOF."""
    cmd = [
        "ssh",
        *SSH_BASE_OPTS,
        dest,
        build_remote_cmd(remote_sock, f"-C attach -t {sq(session)}"),
    ]
    proc = subprocess.Popen(
        cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    )
    chunks = []

    def drain():
        assert proc.stdout is not None
        while True:
            data = proc.stdout.read(4096)
            if not data:
                break
            chunks.append(data)

    reader = threading.Thread(target=drain, daemon=True)
    reader.start()
    try:
        assert proc.stdin is not None
        try:
            proc.stdin.write(
                f'send-keys -t {sq(session)} "echo tntmux-smoke-ping" Enter\n'.encode(
                    "utf-8"
                )
            )
            proc.stdin.flush()
            time.sleep(wait_seconds)
            proc.stdin.close()
        except BrokenPipeError:
            pass
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            pass
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()
        reader.join(timeout=5)
    return b"".join(chunks).decode("utf-8", errors="replace")


def has_line_prefix(text, prefix):
    return any(line.startswith(prefix) for line in text.splitlines())


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    try:
        opts, positional = getopt.getopt(args, "u:s:act:bn:h")
    except getopt.GetoptError as exc:
        die(f"{exc} (try -h)")

    ssh_user = ""
    remote_sock = ""
    do_attach = False
    do_check = False
    attach_session = ""
    do_bootstrap = False
    bootstrap_name = "tntmux-smoke"

    for opt, value in opts:
        if opt == "-u":
            ssh_user = value
        elif opt == "-s":
            remote_sock = value
        elif opt == "-a":
            do_attach = True
        elif opt == "-c":
            do_check = True
        elif opt == "-t":
            attach_session = value
        elif opt == "-b":
            do_bootstrap = True
        elif opt == "-n":
            bootstrap_name = value
        elif opt == "-h":
            print(__doc__.strip())
            return 0

    if not positional:
        print(__doc__.strip())
        return 1
    host = positional[0]
    if do_attach and do_check:
        die("-a and -c are mutually exclusive")
    if not shutil.which("ssh"):
        die("ssh not found")

    dest = f"{ssh_user}@{host}" if ssh_user else host

    note(f"checking SSH connectivity to {dest}")
    ping = subprocess.run(
        ["ssh", *SSH_BASE_OPTS, dest, "true"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if ping.returncode != 0:
        die(
            f"cannot reach {dest} over SSH "
            "(offline? not in tailnet? ACL missing an ssh rule? auth?)"
        )

    ver = rtmux(dest, remote_sock, "-V", capture=True)
    if ver.returncode != 0:
        die(f"tmux is not installed on {dest}")
    note(
        f"remote {ver.stdout.strip()} "
        "(control mode is version-matched by construction)"
    )

    rc = list_or_explain(dest, remote_sock)
    if rc == 2:
        if do_bootstrap or do_check:
            note(f"no remote server; bootstrapping session '{bootstrap_name}'")
            created = rtmux(
                dest, remote_sock, f"new-session -d -s {sq(bootstrap_name)}"
            )
            if created.returncode != 0:
                die("bootstrap failed")
            if list_or_explain(dest, remote_sock) != 0:
                return 1
        else:
            die(
                f"no tmux server running on {dest} "
                f"(rerun with -b to create session '{bootstrap_name}')"
            )
    elif rc != 0:
        return rc

    if do_check:
        sess = attach_session or bootstrap_name
        has_sess = rtmux(
            dest, remote_sock, f"has-session -t {sq(sess)}", capture=True
        )
        if has_sess.returncode != 0:
            note(f"session '{sess}' not found; creating it")
            created = rtmux(dest, remote_sock, f"new-session -d -s {sq(sess)}")
            if created.returncode != 0:
                die(f"could not create session '{sess}'")
        note(
            "control-mode check: pipe-stdio attach (no pty), inject a key, "
            "expect %output"
        )
        # The stdin window starts when the pipeline launches, not when the SSH
        # session is up, so connection setup eats into it. Try fast, then retry
        # with a window generous enough for slow (for example, DERP-relayed) connects.
        out = probe_once(dest, remote_sock, sess, 4)
        if not has_line_prefix(out, "%output "):
            note(
                "no %output within the fast window; retrying with a 15s window "
                "(slow connect?)"
            )
            out = probe_once(dest, remote_sock, sess, 15)
        if not has_line_prefix(out, "%output "):
            for line in out.splitlines()[:20]:
                print(line)
            die("no %output notifications seen on the control channel")
        if not has_line_prefix(out, "%exit"):
            for line in out.splitlines()[-5:]:
                print(line)
            die("control client did not report %exit on stdin EOF")
        if "tntmux-smoke-ping" not in out:
            note(
                "warning: injected text not echoed in %output within the "
                "window (slow host?)"
            )
        note(
            "control-mode check OK: %output flows over pipe stdio; "
            "clean %exit on EOF"
        )
        return 0

    if do_attach:
        note(
            "interactive control-mode attach "
            "(tmux -C over an exec channel, no pty)."
        )
        note(
            "You are speaking the raw text protocol TNTmux's renderer consumes:"
        )
        note("type tmux commands ('list-windows', 'send-keys -t <pane> ...');")
        note(
            "'detach' + Enter or Ctrl-D (EOF) to leave; "
            "Ctrl-C kills the channel."
        )
        target = f" -t {sq(attach_session)}" if attach_session else ""
        try:
            rc = normalize_returncode(
                rtmux(dest, remote_sock, f"-C attach{target}").returncode
            )
        except KeyboardInterrupt:
            rc = 130
        note(f"control session ended (exit {rc})")
        return rc

    note("smoke test OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
