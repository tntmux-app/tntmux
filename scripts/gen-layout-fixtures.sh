#!/bin/sh
# Generate layout-parser fixtures from a real tmux: for a set of
# window shapes, record `#{window_layout}` alongside the `list-panes`
# geometry truth. Output is TSV, one line per shape:
#
#   name<TAB>layout_string<TAB>%id,left,top,width,height;...
#
#   scripts/gen-layout-fixtures.sh <output-file>
#
# tmux hazard rules: dedicated -L socket under a short private
# TMUX_TMPDIR, TMUX unset, kill-server on our socket only.
set -eu

out="${1:?usage: gen-layout-fixtures.sh <output-file>}"

dir=$(mktemp -d /tmp/tntmux-lay.XXXXXX)
trap 'TMUX_TMPDIR="$dir" tmux -L tntmux-lay kill-server 2>/dev/null || true; rm -rf "$dir"' EXIT
unset TMUX || true
export TMUX_TMPDIR="$dir"

t() { tmux -L tntmux-lay "$@"; }

emit() { # emit <name>  — record current state of window lay:0
  name="$1"
  layout=$(t display-message -p -t lay:0 '#{window_layout}')
  panes=$(t list-panes -t lay:0 -F '#{pane_id},#{pane_left},#{pane_top},#{pane_width},#{pane_height}' | paste -sd';' -)
  printf '%s\t%s\t%s\n' "$name" "$layout" "$panes"
}

# Fixed size so fixtures are reproducible; -x/-y apply to detached.
t new-session -d -s lay -x 200 -y 50

{
  emit single-pane

  # 5 panes, then every preset layout over the same set.
  for _ in 1 2 3 4; do
    t split-window -t lay:0
    t select-layout -t lay:0 tiled
  done
  for preset in even-horizontal even-vertical main-horizontal main-vertical tiled; do
    t select-layout -t lay:0 "$preset"
    emit "$preset"
  done

  # Deep nesting: alternate split directions in the same corner pane,
  # in a fresh session (killing the only window would kill the server).
  t kill-session -t lay
  t new-session -d -s lay -x 200 -y 50
  d=-h
  for _ in 1 2 3 4 5 6 7 8; do
    t split-window $d -t lay:0.0 2>/dev/null || break
    [ "$d" = -h ] && d=-v || d=-h
  done
  emit deep-nesting

  # Zoom is a flag, not a layout: #{window_layout} keeps describing
  # the unzoomed tree, but list-panes geometry reflects the zoom —
  # so capture the layout while zoomed against the *unzoomed* truth.
  t resize-pane -Z -t lay:0.0
  layout_zoomed=$(t display-message -p -t lay:0 '#{window_layout}')
  t resize-pane -Z -t lay:0.0
  panes_unzoomed=$(t list-panes -t lay:0 -F '#{pane_id},#{pane_left},#{pane_top},#{pane_width},#{pane_height}' | paste -sd';' -)
  printf '%s\t%s\t%s\n' zoomed-captures-unzoomed-tree "$layout_zoomed" "$panes_unzoomed"

  # Arbitrary odd geometry (tiny rows, odd width).
  t kill-session -t lay
  t new-session -d -s lay -x 83 -y 7
  t split-window -h -t lay:0
  emit odd-geometry-83x7
} >"$out"

t kill-server 2>/dev/null || true
echo "wrote $(wc -l <"$out") fixtures -> $out" >&2
