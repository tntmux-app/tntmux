# shellcheck shell=bash
# Sourced by coverage-map.sh. macOS has no GNU timeout.

# run_limited SECONDS COMMAND... runs COMMAND in the foreground (Ctrl-C reaches it), and stops it at the
# limit as GNU timeout --kill-after=10 does: TERM, then KILL ten seconds later, returning 124.
run_limited() {
  local limit=$1 pidfile flag guard status=0
  shift
  pidfile=$(mktemp)
  flag=$(mktemp)
  (
    exec >/dev/null 2>&1
    sleep "$limit"
    # The command's PID and its parent's, as it started. A different parent now means the caller died
    # (the command was handed on) or the PID is another process's. Either way it isn't signalled: unlike
    # under GNU timeout, a command whose caller was killed then runs with no limit.
    read -r pid parent <"$pidfile" || exit 0
    same() { [ "$(ps -o ppid= -p "$pid" 2>/dev/null | tr -d ' ')" = "$parent" ]; }
    same || {
      rm -f "$pidfile" "$flag"
      exit 0
    }
    echo stopped >"$flag"
    kill -TERM "$pid"
    sleep 10
    ! same || kill -KILL "$pid"
  ) &
  guard=$!
  # shellcheck disable=SC2016 # $$, $PPID and $@ are the child shell's
  bash -c 'echo $$ $PPID > "$0"; exec "$@"' "$pidfile" "$@" || status=$?
  stop_background "$guard"
  [ ! -s "$flag" ] || status=124
  rm -f "$pidfile" "$flag"
  return "$status"
}

# stop_background PID ends this shell's background subshell before it can take its next step, then the sleep
# it was waiting in, without the shell's "Killed" notice. Once the job has ended, its PID may be another
# process's, so then it does nothing.
stop_background() {
  local children
  jobs -pr | grep -qxF "$1" || return 0
  children=$(pgrep -P "$1" 2>/dev/null || true)
  kill -KILL "$1" 2>/dev/null || true
  # shellcheck disable=SC2086 # one PID per word
  [ -z "$children" ] || kill $children 2>/dev/null || true
  wait "$1" 2>/dev/null || true
}
