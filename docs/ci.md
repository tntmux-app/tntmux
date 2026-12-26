# CI

CI has three lanes: feedback on each change, a nightly full acceptance run, and
a nightly run of the real keyboard. [Testing](testing.md) says where each kind
of test lives and how to run it, and
[toolchain pins](toolchain-pins.md#a-machine-with-none-of-these) explains the
pinned toolchains.

Every job runs on a GitHub-hosted `ubuntu-24.04` runner, which
`scripts/check-repo-policy.py` enforces. Build jobs install only the pins they
need with `scripts/toolchain/install.py`. Every checkout sets
`persist-credentials: false`, and zizmor audits workflows and rejects actions
not pinned by full commit SHA.

Cargo builds patched crates from their checked-in snapshots
([dependency patches](dependency-patches.md)), and full acceptance verifies them
against upstream archives and patches. The package-cycle check reads termlib's
pinned Git objects with its patch queue; if the submodule is missing, run `git
submodule update --init --recursive`.

## The lanes

| Lane            | Workflow          | When                                 | Runs                                                   | Time limit                       |
| --------------- | ----------------- | ------------------------------------ | ------------------------------------------------------ | -------------------------------- |
| Feedback        | `ci.yml`          | each pull request and push to `main` | selected policy, Rust, and Android jobs                | 3–45 minutes per job             |
| Full acceptance | `acceptance.yml`  | nightly at 03:17 UTC, and by hand    | every phase of `scripts/ci/phases.json`, in eight jobs | per-job timeouts in the workflow |
| Live Gboard     | `gboard-live.yml` | nightly at 04:47 UTC, and by hand    | the real keyboard on the emulator                      | 90 minutes                       |

`dependency-updates.yml` also runs Renovate weekly on Monday at 07:17 UTC (and
on manual dispatch from the default branch) under the
[dependency policy](practices/dependencies.md#dependency-update-prs).

`codeql.yml` runs CodeQL (`actions`, `c-cpp`, `python`, and `rust`) on pull
requests and pushes to `main` when matching paths change, using
`scripts/ci/codeql_select.py` to scan only the affected languages, plus a weekly
full scan on Tuesday at 05:37 UTC and on manual dispatch.

When a scheduled nightly fails, it opens or comments on its failure issue
("Nightly acceptance failing" or "Live Gboard nightly failing"), and the next
passing night closes it.

### Feedback (`ci.yml`)

A selector (`scripts/ci/public_feedback.py` over `scripts/ci/feedback.py`) reads
the changed paths before installing tools. Policy always runs; Rust, Android
host tests, Android Lint and test compilation, debug APK assembly, standalone
binding fixtures, and R8's unused-code check run alongside it in separate jobs
only when selected. The aggregate `ci` check requires every selected job to pass
and checks coverage from their combined reports. The `DCO` job checks
contributor sign-offs and every pull request's change description.

The selector compares a pull request to its merge base and a push to the
previous `main` commit (or the whole tree on a root commit with an all-zero
`TNTMUX_CI_BASE`). Any unmapped path selects every bounded feedback job. A new
push cancels an earlier run for the same pull request; pushes to `main` finish.

| The change touches                                                                    | What runs                                                                                                                     |
| ------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------- |
| Only Markdown in a pull request                                                       | Repository policy, prose (Vale), offline links (lychee), Markdown formatting (dprint), and DCO                                |
| CI scripts, Python, shell, or workflows                                               | Policy, formatters (`ruff`, `shfmt`), `shellcheck`, zizmor (for workflows), and selected fixtures                             |
| Rust test crates or integration tests (`tests/`) in a pull request                    | `rustfmt`, clippy, Rust tests & coverage (skips Android compilation and APK assembly until `main`)                            |
| Rust core logic                                                                       | `rustfmt`, clippy, Rust tests & coverage; binding/test compilation (`--compile-only`) and `arm64-v8a` `cargo ndk` cross-check |
| Transports, the FFI, harness inputs, Cargo pins, or the catalog's Kotlin and JNA pins | The Rust job adds the Docker harness and JVM FFI proof; FFI and Cargo pin changes run full debug APK assembly                 |
| Android host tests, `:core:testing`, or `testFixtures`                                | Kotlin formatting (`spotlessCheck`), JaCoCo host tests, and full Android Lint/test compilation (APK assembly runs on `main`)  |
| Instrumented Android tests                                                            | Kotlin formatting and full Android Lint/test compilation (APK assembly runs on `main`)                                        |
| Android main sources, build inputs, or termlib                                        | Kotlin formatting, JaCoCo host tests, Android Lint/test compilation, debug APK assembly, and R8 unused-code check             |
| Binding gates, `build-logic`, or Gradle pins                                          | Standalone `binding_fixtures` check (`jdk` and `sdk-minimal`)                                                                 |
| Pinned toolchains or an unmapped path                                                 | All bounded feedback jobs                                                                                                     |

- **Android host, lint, APK, and binding jobs:** host tests (`android_host`) run
  under the `coverage` build type (`:coverageHost`). Lint and test compilation
  (`android_lint`) compiles host and instrumented tests and runs
  `:checkAllBindingConsumers` and `build-logic` unit tests without
  cross-building native libraries; Android changes and pushes to `main` also run
  Android Lint (`:lintHost`) and Autonomous Apps `buildHealth`, while Rust-only
  pull requests use `--compile-only`. Debug APK assembly (`android_apk`) runs in
  three modes (`android_apk_mode`): `full` checks coverage isolation
  (`:app:checkCoverageIsolation`), builds the debug APK with its Rust JNI
  libraries (`:app:assembleDebug`), and verifies ABI libraries and JaCoCo
  isolation (`policy.py --apk`); `cross-check` compiles `tntmux-ffi` for
  `arm64-v8a` with `cargo ndk` using only `rust`, `cargo-ndk`, and `sdk-native`
  on Rust core pull requests; and `none` skips the job on Android test-only and
  Rust test-only pull requests. Pushes to `main` always run full lint and debug
  APK assembly whenever Android checks apply. When binding gates, `build-logic`,
  or Gradle pins change, `binding_fixtures` runs
  `scripts/dev/check-binding-fixture.py` with `jdk` and `sdk-minimal`.
- **Rust coverage (`scripts/ci/run-rust-coverage.sh`):** `rust-coverage` runs
  workspace and local-tmux tests (no Docker) against the `rust` floors.
  `rust-harness` adds the Docker harness and JVM FFI proof against the
  `rust_harness` floors and sweeps its containers on exit. A changed line in a
  file routed only to `rust-coverage` must be covered without Docker, or the
  file must be routed to `rust-harness`.

#### The checks

Each check's failure message names the fix.

- **Formatters:** `android/gradlew spotlessCheck` (ktfmt for Kotlin), `cargo fmt
  --check` (Rust), `ruff format --check` (Python at 80 columns), `shfmt -d -i 2
  -ci -bn` (shell), and `dprint check` (Markdown at 80 columns, offline
  WebAssembly plugin).
- **Prose (`scripts/ci/lint.py prose`):** runs Vale with Google's style package
  and TNTmux rules (`.vale.ini`) over touched Markdown and code comments. Error
  rules fail on any touched file; new rules with a backlog start at warning and
  use reviewdog to fail only added lines. To keep an intentional exception, wrap
  Markdown with `<!-- vale <Rule> = NO/YES -->`, put a code-comment term in
  backticks, or add recurring multi-word labels/terms to
  `.vale/styles/config/vocabularies/TNTmux/accept.txt` with `(?-i)` (never add
  single common words).
- **Code rules (`scripts/ci/lint.py code`):** ast-grep (`sgconfig.yml`,
  `lint/ast-grep/rules`) checks touched code after running its own rule tests.
  Key rules include `kotlin-test-hook` (forbids `*Testing` declarations in
  shipped main code outside `:core:testing` and `:app:smoke`) and
  `kotlin-feature-coordinator` (features must use `WorkspaceCommands`, never
  `CollectionCoordinator` or `WorkspaceCoordinator`). Suppress an intentional
  exception on the preceding line with `# ast-grep-ignore: <rule> -- <why>` (or
  `//` in Kotlin/Rust); stale suppressions fail.
- **Clippy (`scripts/ci/lint.py clippy`):** denies warnings and `clippy.toml`'s
  disallowed methods. Use `#[expect(clippy::disallowed_methods, reason =
  "...")]` for deliberate calls; unused expectations fail.
- **Links (`scripts/ci/lint.py links`):** lychee checks every Markdown file and
  GitHub heading anchor offline (`lychee.toml`).
- **Descriptions and DCO (`scripts/ci/check_dco.py`):** runs in the `DCO` job on
  every pull request. Rejects `Signed-off-by:` on agent commits, checks non-bot
  commit subjects and PR titles against Google's change-description guide
  (imperative verb, optional `area:` prefix, no trailing period), runs Vale on
  bodies (with history-reference rules off), and requires `Signed-off-by:` from
  outside contributors. `scripts/ci/lint.py descriptions` runs the local commit
  check.
- **Repository policy (`scripts/check-repo-policy.py`):** refuses unpinned
  dependencies/toolchains/images, `curl | sh`, planning codes in filenames, and
  non-ADR exported docs over 400 lines (longer docs may only shrink). Also runs
  `module_packages.py` (enforces module namespaces and disjoint source packages)
  and `package_cycles.py` (0 app cycles; shrink-only terminal cycle allowance;
  leaves out `:ffi`).
- **Build & shrinker gates:** `ModuleConventions` turns Kotlin unused-code
  warnings into errors (excluding `:termlib` and `:ffi`). `ModuleLayersPlugin`
  enforces [ARCHITECTURE.md](../ARCHITECTURE.md#android)'s module layers.
  `scripts/android/run-r8-unused.sh` runs R8 without optimization and compares
  unreachable owned symbols against `android/app/r8-unused-baseline.txt`
  (shrink-only, with inline `# reason` comments; `run-r8-unused.sh --write`
  refreshes it while keeping reasons).

### Full acceptance (`acceptance.yml`)

Eight jobs run every phase in `scripts/ci/phases.json` exactly once; the final
`full-acceptance` check requires all eight:

- **`rust`:** workspace `fmt`, `clippy`, `build`, `test`, `local-tmux`, Docker
  harness suites (`harness-smoke`, `transport-openssh`, `transport-russh`,
  `russh-soak`, `ffi`, JVM bindings proof), `russh` feature checks, and fresh
  `cargo deny`.
- **`jvm-policy-canaries`:** policy and CI fixtures, `shellcheck`, zizmor,
  source-patch provenance, Kotlin formatting (`kotlin-format`), standalone
  binding and dependency-analysis canaries, and `jvm-robolectric` (installs
  `jdk`, `shellcheck`, `rust`, and `sdk-minimal`).
- **`jvm-host-coverage`:** fresh host tests under JaCoCo
  (`TNTMUX_FRESH_HOST_TESTS=1`).
- **`jvm-lint`:** Android Lint (`:lintHost` and `:app:lintDebug`),
  `buildHealth`, host and instrumented test compilation, and binding checks.
- **`jvm-keyboard-seeds`:** 20,000 fresh keyboard-model adversarial seeds.
- **`assembly`:** builds the debug app, three instrumentation APKs, and minified
  smoke APKs under locks and verification metadata while checking coverage
  isolation and packaged APKs.
- **`device`:** runs the app instrumentation suite on a fresh API 36 emulator
  against the Docker harness (depends on `assembly`; installs `jdk`,
  `sdk-minimal`, and `emulator-36`).
- **`keystore`:** runs the key vault and secrets instrumentation suites on a
  fresh API 37 emulator (depends on `assembly`; installs `jdk`, `sdk-minimal`,
  and `emulator-37`).

Use `gh run rerun <run-id> --failed` to retry failed jobs on the same SHA using
the original assembly artifacts (or rerun the assembly job if artifacts
expired). In hosted CI, `acceptance.yml` populates the Cargo tools/registry,
Kotlin, Android Gradle dependency (`gradle-deps-v1`), Docker harness image, and
pruned default-debuginfo host (`cargo-host-v1`) and Android (`cargo-android-v1`)
Cargo dependency caches (`scripts/ci/prune_cargo_cache.py`); pushes to `main` in
`ci.yml` populate the Android Gradle dependency cache (`gradle-deps-v1`), the
Kotlin formatter dependency cache (`formatter-deps-v1`), per-lane Gradle build
caches (`host`, `lint`, `apk`, `r8`), pruned Rust CI (`cargo-rust-ci-v1`),
coverage (`cargo-cov-v1`), and Android Cargo dependency caches, and the Docker
harness image. Pull requests restore those caches without writing to them, and
`acceptance.yml` disables Gradle's build cache so nightly runs stay fresh.

### Live Gboard (`gboard-live.yml`)

One job installs `jdk`, `rust`, `cargo-ndk`, `sdk`, and `emulator-36`, builds
the trace APK, boots the pinned API 36 emulator with its exact Gboard build,
runs `gboard-trace.py live` ([keyboard tests](keyboard.md#tests)), and uploads
each trace.

## Running them yourself

**Toolchains.** Install pinned Linux x86-64 tools under
`~/.cache/tntmux/build-v1/toolchain`:

```sh
env=$(scripts/toolchain/install.py --env all) && eval "$env"
```

Install a subset by naming sets: `jdk`, `shellcheck`, `zizmor`, `vale`,
`reviewdog`, `ast-grep`, `lychee`, `ruff`, `shfmt`, `dprint`, `tmux`,
`gitleaks`, `rust`, `crates`, `cargo-about`, `cargo-ndk`, `cargo-deny`,
`build-tools`, `platform`, `sdk-minimal`, `sdk-native`, `sdk`, `emulator-36`,
`emulator-37`, and `emulator`. Host prerequisites: `curl`, `unzip`, `tar`, `xz`,
`python3`, a C toolchain (`build-essential`), Git 2.44+ (Ubuntu 24.04 ships
2.43; `termlib-queue.py` tests use `git merge-file --diff-algorithm`),
`openssh-client` (host-key parity tests), Docker (harness), `util-linux`'s
`script` (local-tmux tests), and `libx11-6` + readable/writable `/dev/kvm`
(emulator).

**Feedback and developer loop:**

```sh
python3 scripts/ci/feedback.py plan --base origin/main   # or `run`
```

Scripts under `scripts/dev/` keep local iteration short (`-h` prints usage):

- `worktree.sh new <branch>` creates an isolated worktree ready for host tests.
- `test.py <Class>` runs focused Android host tests.
- `changed-coverage.py` reports changed lines your tests missed.
- `check.py` runs the pre-push gate: policy, selected fixtures, lychee, and
  commit descriptions every time, plus Kotlin/Rust/Python/shell/Markdown
  formatters, `shellcheck`, zizmor, Vale, ast-grep, clippy, and changed-line
  coverage when relevant paths change. Run `scripts/android/run-r8-unused.sh`
  manually after changing Android main sources.

See [ignored tests](rust-and-host-tests.md#ignored-tests) for running harness
and local-tmux Rust suites.

## Live tests against your own host

Live SSH tests are `#[ignore]`d in plain workspace runs. Set `TNTMUX_TEST_HOST`
to a DNS/tailnet host reachable via `ssh` (not an alias or `user@host`) and pass
`--include-ignored`:

```sh
TNTMUX_TEST_HOST=my-host cargo test -p tntmux-core --features desktop-tools --test live_openssh --locked -- --include-ignored
```

- **`live_openssh`:** runs the OpenSSH remote transport, control-mode
  conformance, Tailscale discovery, host-key (`ssh-keyscan` and `tailscale
  status --json`), and session-ops suites against isolated temporary tmux
  sockets and cleans them up. Filter to one module (for example,
  `transport_remote::` or `hostkey_openssh::`) to run a subset.
- **`transport_russh_live`** (`--features transport-russh,desktop-tools`): tests
  Tailscale SSH on port 22 (run with `env -u SSH_AUTH_SOCK`) and OpenSSH agent
  auth on port 2222 via `<host>-openssh`.

Device-test host targeting uses environment variables or `lab.env`
([which device](device-and-phone-tests.md#which-device)).

## Testing CI and workflow changes

- **Selection changes:** edits limited to `scripts/ci/feedback.py` don't run
  Android/Rust jobs on their own. Prove them with a scratch draft PR based on
  the PR branch, then close it and delete its branch.
- **New workflows:** `workflow_dispatch` requires the workflow on `main`; test
  an unmerged workflow via a temporary `push` trigger on a scratch branch.
- **Permissions and concurrency:** a job-level `permissions:` replaces workflow
  permissions (keep `contents: read` for checkout), and concurrency groups
  replace earlier pending runs.
