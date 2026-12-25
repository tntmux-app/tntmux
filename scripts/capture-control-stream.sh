#!/bin/sh
# Capture a raw `tmux -C` control-mode stdout stream into a fixture
# file for the framing-parser tests.
#
#   scripts/capture-control-stream.sh <output-file>               # local tmux
#   scripts/capture-control-stream.sh -c <host> <output-file>     # over ssh
#   scripts/capture-control-stream.sh -t <version> <output-file>  # a harness container's tmux
#
# The checked-in fixtures are harness captures (-t 3.6 and -t 3.2a): a fresh container from
# scripts/harness/build-image.sh, named devbox, as its test user. Its shell names no real machine.
#
# The scripted session exercises every control-mode notification
# a driver can trigger: replies (%begin/%end), a failing command
# (%error), %output with octal escapes (ESC/CR/backslash/tab),
# %window-add/-close/-renamed, %session-renamed, %layout-change, %exit.
#
# tmux hazard rules: never touches the default socket. Everything lives
# on a dedicated -L socket under a short private TMUX_TMPDIR (unix
# socket paths have a ~108 byte limit), TMUX is unset, and the whole
# server dies via the scripted kill-server on that socket only.
set -eu

host=""
version=""
case "${1:-}" in
  -c)
    host="${2:?capture-control-stream.sh: -c needs a host}"
    shift 2
    ;;
  -t)
    version="${2:?capture-control-stream.sh: -t needs a tmux version}"
    shift 2
    ;;
esac
out="${1:?usage: capture-control-stream.sh [-c host | -t version] <output-file>}"
case "$version" in
  *[!0-9a-z.]*)
    echo "capture-control-stream.sh: not a tmux version: $version" >&2
    exit 1
    ;;
esac

driver=$(
  cat <<'DRIVER'
set -eu
dir=$(mktemp -d /tmp/tntmux-cap.XXXXXX)
trap 'rm -rf "$dir"' EXIT
unset TMUX || true
export TMUX_TMPDIR="$dir"

# The pane will type this command; its printf emits raw ESC/CR/\/TAB
# bytes, which tmux must octal-escape in %output. Sent via
# `send-keys -H` (hex octets) so no quoting layer can mangle it.
typed="printf '<e:\\033[1mX c:\\015 b:\\\\ t:\\011>'"
hex=$(printf '%s' "$typed" | od -An -v -tx1 | tr '\n' ' ')

{
    sleep 1
    printf 'list-sessions\n';                       sleep 0.3
    printf 'not-a-real-command\n';                  sleep 0.3
    printf 'send-keys -t cap:0.0 -H %s 0d\n' "$hex"
    sleep 0.8
    printf 'split-window -h -t cap:0\n';            sleep 0.5
    printf 'rename-window -t cap:0 "weird name \342\230\203"\n'
    sleep 0.3
    printf 'new-window -t cap:\n';                  sleep 0.5
    # Kill the *current* window (the one just added): a non-current
    # window would emit %unlinked-window-close instead.
    printf 'kill-window -t cap:\n';                 sleep 0.3
    printf 'rename-session -t cap "cap renamed"\n'; sleep 0.3
    printf 'kill-server\n';                         sleep 0.5
} | tmux -L tntmux-cap -C new-session -s cap
DRIVER
)

# Written beside the output and moved over it only when the capture succeeds, so a failed one
# leaves an existing fixture as it was.
partial="$out.partial.$$"
trap 'rm -f "$partial"' EXIT
if [ -n "$version" ]; then
  # Run as the harness's test user, that version's tmux first on PATH. --rm removes the
  # container, and its label lets scripts/harness/sweep.sh remove one a kill left behind.
  image=$("$(dirname "$0")/harness/build-image.sh" --print-id)
  printf '%s\n' "$driver" | docker run --rm -i --hostname devbox --user tntmux \
    --label "tntmux-harness=capture-$$" --entrypoint sh \
    -e PATH="/opt/tmux/$version/bin:/usr/local/bin:/usr/bin:/bin" "$image" -s >"$partial"
elif [ -n "$host" ]; then
  # Exec channel, no pty: the bytes we save are exactly what the
  # remote tmux wrote.
  printf '%s\n' "$driver" | ssh "$host" 'sh -s' >"$partial"
else
  printf '%s\n' "$driver" | sh >"$partial"
fi
mv "$partial" "$out"

echo "captured $(wc -c <"$out") bytes -> $out" >&2
