# Agent instructions

TNTmux is an Android app for remote tmux sessions. Its Rust core drives tmux's
control mode over SSH, and its Kotlin app draws each session's windows as tiles
on one GL surface. [ARCHITECTURE.md](ARCHITECTURE.md) maps the code, and
[CONTRIBUTING.md](CONTRIBUTING.md) shows where each common change goes.

## Commands

```sh
scripts/dev/worktree.sh new <branch>  # a worktree from origin/main
scripts/dev/test.py <TestClass>...    # focused Android host tests
scripts/dev/changed-coverage.py       # changed lines your tests missed
cargo test --locked -p <crate> <filter>
scripts/android/run-r8-unused.sh      # after changing main Android sources
scripts/dev/check.py                  # must print "check.py: OK" before a push
scripts/smoke-exec.py -c <host>       # after a transport change, on a real host
```

## Rules

- **Follow Google's style guides** for code, comments, docs, commits, and PRs
  ([which guide applies where](docs/practices/writing.md#style-guides)). In
  short: address the reader as "you," give instructions in the imperative,
  describe code in the present tense ("Returns the pane's size"), and prefer the
  active voice.
- **Describe the present.** Comments and docs say what the code does now, and
  why. Git holds what it replaced, who decided, and when.
- **Fit the design.** Find the module that owns the change, and follow the code
  around it. Build only what the task needs: no speculative abstractions,
  options, or flags. If the design looks wrong, say so instead of working around
  it.
- **Protect performance and battery.** Don't introduce regressions on hot paths
  or background wakeups
  ([performance and battery](ARCHITECTURE.md#performance-and-battery)). If a
  change can't meet that bar while keeping the architecture's invariants,
  explain why in the code and the PR, and wait for a maintainer's approval
  before merging.
- **Prove it cheaply.** Pick the cheapest test that can prove the change
  ([test tiers](docs/practices/code.md#tests)). For a bug, write the failing
  test first. Run focused tests, and let CI run the rest.
- **Keep checks honest.** Never skip, weaken, or delete a test, or relax a
  check, to get a green run. If a test or a check is wrong, say so and fix it in
  the open.
- **Show the evidence.** In the PR, list what you ran and what it showed,
  including failures and gaps. Call work done once its proof passes, never on
  the hope that a nightly run catches problems.
- **Say it once.** Don't write journals, logs, or docs that retell history or
  restate an issue. Link the source, and put evidence in the PR.
- **Add dependencies reluctantly.** Write a few lines of your own when that's
  enough, and vet any new library first.

## Boundaries

- **Never sign off an agent commit.** Only a person certifies a DCO
  `Signed-off-by:` trailer. Disclose AI assistance in the PR.
- **Review and respect code ownership.** Have a subagent review your change and
  resolve its correctness findings before merging. Changes to code-owned paths
  ([`.github/CODEOWNERS`](.github/CODEOWNERS)) wait for a maintainer's approval.

## Practices

- [Code](docs/practices/code.md): design, changes, and tests. Read it before you
  change code.
- [Docs](docs/practices/writing.md): style guides, and where each doc goes. Read
  it before you write a doc or a comment.
- [Dependencies](docs/practices/dependencies.md): supply chain defense, vetting,
  and licenses. Read it before you add or upgrade one.
