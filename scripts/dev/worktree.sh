#!/usr/bin/env bash
# worktree.sh — a ready-to-test development worktree, and its clean removal.
#
#   scripts/dev/worktree.sh new <branch> [base]   from origin/main (or base), next to the main
#                                                 checkout in ../<its name>-worktrees/<branch with / as ->
#   scripts/dev/worktree.sh rm <branch> [--force]
#
# new: its submodules from the main checkout's objects, then scripts/dev/test.py --prepare
# (the bindings and termlib's host library, from Gradle's build cache), so the first focused test needs no further setup. The branch has no upstream, so pushes name their target.
# rm: only a registered worktree, from outside it; refuses a dirty tree or a head that no
# remote branch contains, unless --force; stops processes still running in it, deletes it
# (never `git submodule deinit`, which would deregister the submodules of every checkout),
# prunes and deletes the branch checked out there.
set -euo pipefail
for arg in ${@+"$@"}; do
  case "$arg" in
    -h | --help)
      sed -n '2,13p' "$0"
      exit 0
      ;;
  esac
done
main=$(git -C "$(dirname "$0")" worktree list --porcelain | sed -n '1s/^worktree //p')
parent=${TNTMUX_WORKTREES:-$main-worktrees}
usage() {
  sed -n '2,13p' "$0" >&2
  exit 2
}
[ $# -ge 2 ] && [ -n "$2" ] || usage
branch=$2
dir="$parent/${branch//\//-}"

case "$1" in
  new)
    git -C "$main" fetch -q origin
    git -C "$main" worktree add -q -b "$branch" "$dir" "${3:-origin/main}"
    git -C "$dir" branch -q --unset-upstream 2>/dev/null || true
    # Every submodule the tree has: the public export has termlib only.
    for module in $(git -C "$dir" config -f .gitmodules --get-regexp '\.path$' | awk '{print $2}'); do
      if [ -e "$main/$module/.git" ]; then
        git -C "$dir" submodule update --init -q --reference "$main/$module" "$module"
      else
        git -C "$dir" submodule update --init -q "$module"
      fi
    done
    "$dir/scripts/dev/test.py" --prepare
    echo "$dir"
    ;;
  rm)
    # Only a registered worktree other than the main checkout, from outside it.
    git -C "$main" worktree list --porcelain | grep -qxF "worktree $dir" && [ "$dir" != "$main" ] \
      || {
        echo "worktree.sh: $dir is not a development worktree" >&2
        exit 1
      }
    case "$PWD/" in "$dir"/*)
      echo "worktree.sh: run this from outside $dir" >&2
      exit 1
      ;;
    esac
    checked_out=$(git -C "$dir" branch --show-current)
    if [ "${3:-}" != --force ]; then
      [ -z "$(git -C "$dir" status --porcelain)" ] || {
        echo "worktree.sh: $dir has uncommitted changes (--force discards them)" >&2
        exit 1
      }
      [ -n "$(git -C "$dir" branch -r --contains HEAD)" ] || {
        echo "worktree.sh: ${checked_out:-its} head is on no remote branch (--force discards it)" >&2
        exit 1
      }
    fi
    # Gradle test JVMs and anything else still working in it (Linux's /proc: macOS skips this).
    for proc in /proc/[0-9]*; do
      cwd=$(readlink "$proc/cwd" 2>/dev/null) || continue
      case "$cwd/" in "$dir"/*) kill "${proc#/proc/}" 2>/dev/null || true ;; esac
    done
    rm -rf "$dir"
    git -C "$main" worktree prune
    [ -z "$checked_out" ] || git -C "$main" branch -q -D "$checked_out" 2>/dev/null || true
    ;;
  *) usage ;;
esac
