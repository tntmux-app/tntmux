# Contributing to TNTmux

Issues and discussions are open to everyone. Start with a reproduction, a
concrete design, or a small proposed change. Pull requests start with invited
collaborators. Discuss a larger change, roughly 300 changed lines or more, in an
issue before you write it. For a reproducible bug, use the
[bug report form](.github/ISSUE_TEMPLATE/bug-report.yml), and review the copied
diagnostics before you attach them.

Review every change you submit and answer review in your own words. In the PR,
disclose any AI tool and what you used it for. Undisclosed or unreviewed AI
output is closed. As a contributor, sign off each commit with `git commit -s`
under the [Developer Certificate of Origin](https://developercertificate.org/).
If the DCO check reports a missing sign-off on your commits, review them and
fetch the PR base. Rebase with `git rebase --force-rebase --signoff
origin/main`, using the upstream remote in a fork. Update your PR branch with
`git push --force-with-lease`. An agent never signs off: a commit with an AI
co-author trailer carries no sign-off. To certify such a commit as your own,
drop the trailer, sign off, and disclose the AI use in the PR. The `DCO` check
also lints pull request titles and bodies and commit messages against Google's
change-description guide (imperative subject, no trailing period, and Vale prose
checks; first-person pronouns are allowed in pull request bodies).

## Build, test, and review

1. Clone the repository with `git clone --recursive`, and install the
   [pinned toolchains](docs/toolchain-pins.md#building).
2. Run `android/gradlew -p android :app:assembleDebug` from the repository root,
   or open `android/` in Android Studio. The build generates the Rust library
   and Kotlin bindings and builds the terminal library.
3. Run a focused test. Use `scripts/dev/test.py <Class>` for Android host tests
   or `cargo test --locked -p <crate> <filter>` for Rust. See
   [testing](docs/testing.md) for the test tiers and their prerequisites.
4. Run `scripts/dev/check.py` before pushing. To run the same command
   automatically, set `git config core.hooksPath .githooks`. The command checks
   policy, focused fixtures, formatting (Kotlin, Rust, Python, shell, and
   Markdown), shell scripts, workflows, prose, code rules, clippy, links, commit
   messages, and changed-line coverage. [CI](docs/ci.md#the-checks) describes
   the linters, and how to keep something one refuses on purpose. The hook
   checks the commit you push. Commit local changes and push each branch from
   its own checkout. Follow [CI](docs/ci.md), [AGENTS.md](AGENTS.md), and the
   practice guides for [code](docs/practices/code.md),
   [docs](docs/practices/writing.md), and
   [dependencies](docs/practices/dependencies.md).

If a change touches SSH transport behavior, run `scripts/smoke-exec.py -c
<host>` against a real SSH host before merge. For an FFI change, include the
Kotlin API diff from `scripts/jvm/gen-bindings.sh` and update the exports'
rustdoc. Update the [FFI contract](docs/ffi.md) when an invariant changes.
Describe the behavior and test evidence in the PR. Resolve review findings and
wait for CI to pass.

Use `scripts/dev/worktree.sh new <branch>` for an isolated checkout. Run
`scripts/dev/changed-coverage.py` to find changed lines your tests missed. After
merge, remove a clean worktree with `scripts/dev/worktree.sh rm <branch>` from
outside it, then run `scripts/dev/cleanup.py`. Never run `git submodule deinit`
in a worktree: worktrees share one Git configuration, so deinitializing a
submodule unregisters it in every checkout.

Run `android/gradlew spotlessApply` from the repository root to format Kotlin.
Use explicit imports. The formatter follows the Android style guide's four-space
indent and 100-column limit. Run `android/gradlew spotlessCheck` to check
formatting and imports. Set `ANDROID_HOME` to the SDK with the pinned platform
installed so the check can recognize Android classifiers. CI installs the pinned
compile platform whenever it selects the formatter, including for Kotlin scripts
outside Android.

Keep host tests with the code they exercise. Use the production package under
that module's `src/test/kotlin`. Name each test for the behavior it asserts. Use
`*ContractTest` for a shared contract suite.

## Where to make a change

The [architecture map](ARCHITECTURE.md) explains dependencies and module
ownership. Start from the tests below, and add the assertion that distinguishes
the new behavior.

| Change                   | Start here                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 | Prove it with                                                                                                                                                        |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Bindable command         | Add a stable ID in [BindingAction](android/core/input/src/main/kotlin/com/tntmux/core/input/BindingAction.kt). Add the key cap and spoken description to [the shared strings](android/core/ui/src/main/res/values/strings.xml) and map them in `keyLabel` and `keyDescription` in [KeyText](android/core/ui/src/main/kotlin/com/tntmux/core/ui/KeyText.kt). Implement dispatch in [DesktopBindings](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopBindings.kt)'s `runAction`, reuse [BindingActions](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/BindingActions.kt) for navigation helpers, and wire the surfaces that offer the command. | `UiResourcesTest.everyKeyHasItsCapAndSpokenDescription`, `BindingActionsTest`, and the bound-action cases in `DesktopClipboardAndKeyboardTest`                       |
| Tile menu item           | Add it to `TileMenuItems` in [WindowTitleBar](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/WindowTitleBar.kt), and wire its action and availability through [DesktopPopups](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopPopups.kt). An action that changes the saved collection is a plain edit in [CollectionEdits](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/CollectionEdits.kt), which a command of [WorkspaceCommands](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/WorkspaceCommands.kt) saves; `CollectionCoordinator` implements it.                                                 | `CollectionEditsTest` for the edit, `DesktopPopupActionsTest.tileMenuItemsAndTheLabelDialogActOnceAndWaitForTheirSave`, and assertions for the operation in the menu |
| Program plugin           | Add the program's facts and a registry entry with [the plugin and fixture recipe](docs/writing-program-plugins.md#adding-a-plugin). Keep the rest of the keyboard and desktop generic.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     | `ProgramsContractTest` and `ProgramReplayTest`                                                                                                                       |
| Persisted app preference | Set the default in [SavedPreferences](android/core/model/src/main/kotlin/com/tntmux/core/model/SavedPreferences.kt) and validate it in [PreferencesCodec](android/core/model/src/main/kotlin/com/tntmux/core/model/PreferencesCodec.kt). Its screen saves it with [SettingsRepository](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/SettingsRepository.kt)'s `update`, and its consumer reads it from the repository's state.                                                                                                                                                                                                                                          | Check the stored bytes and migration in `CollectionCodecGoldenTest`, then test the preference's effect in its consumer                                               |
| Screen or panel          | Add Compose routes in [AppNavigation](android/app/src/main/kotlin/com/tntmux/AppNavigation.kt), and inject desktop panels through [AppFeaturePanels](android/app/src/main/kotlin/com/tntmux/AppFeaturePanels.kt). Feature screens receive their actions and ports from composition.                                                                                                                                                                                                                                                                                                                                                                                                        | `AppNavigationSerializationTest`, `AppNavigationPolicyTest`, and a host test of the screen's action                                                                  |
| SSH authentication       | Update the Rust auth chain and its typed FFI credential boundary. For a method Android shows, follow `AuthFlavor` through the saved model, the host form and its validation, and the SSH config mapping. See [SSH authentication](#ssh-authentication).                                                                                                                                                                                                                                                                                                                                                                                                                                    | The auth chain's unit tests with the feature on, the russh wire harness, and focused Android tests                                                                   |
| Host source              | Android's [DiscoveryService](android/core/discovery/src/main/kotlin/com/tntmux/core/discovery/TailscaleDiscovery.kt) takes a Tailscale token, and [HostsViewModel](android/feature/hosts/src/main/kotlin/com/tntmux/feature/hosts/HostsViewModel.kt) takes one service. A second Android source first needs a source-neutral interface, and composition for several sources. Rust has a separate [Discovery](crates/tntmux-core/src/discovery/mod.rs) port for the lookup through the `tailscale` command.                                                                                                                                                                                 | `TailscaleDiscoveryAdapterTest` and `HostsViewModelConcurrencyTest`                                                                                                  |
| tmux fact                | Decode the protocol in [control](crates/tntmux-core/src/control), and update the canonical session model and its typed change. Expose the typed result through the [FFI records and events](docs/ffi.md), then adapt it at the Android boundary.                                                                                                                                                                                                                                                                                                                                                                                                                                           | `control_fixtures`, `scripted_client`, `ffi_walking`, and `TerminalFfiAdapterTest`, as they apply                                                                    |
| Rendering bug            | Find the stage that goes wrong in [the pipeline](docs/rendering.md#the-pipeline), and its code in [where the code lives](docs/rendering.md#where-the-code-lives). The renderer is in `android/termlib/src/main/kotlin/com/tntmux/terminal/gl/`. `DesktopView` lays the desktop out as a `DesktopScene`, and `DesktopRenderer` draws it.                                                                                                                                                                                                                                                                                                                                                    | All of the renderer's host test classes together ([rendering tests](docs/rendering.md#testing))                                                                      |
| Terminal emulation bug   | Reproduce it with the bytes the program writes. termlib's emulator, over libvterm, parses them ([the emulator](docs/rendering.md#the-emulator)). Fix it in TNTmux's own code where you can, or else with a termlib patch.                                                                                                                                                                                                                                                                                                                                                                                                                                                                  | A host test that writes the bytes to the real emulator, as `TerminalRenderingTest`'s scroll and resize tests do                                                      |
| termlib patch            | Run `scripts/android/termlib-queue.py import DIR`. Edit the patch-queue branch in `DIR` with Git. Give each fix its own commit with [patch metadata and hunk markers](docs/dependency-patches.md#patch-format). Run `scripts/android/termlib-queue.py export DIR` and review the [series](android/termlib/patches/series). Keep new app logic in TNTmux's own packages.                                                                                                                                                                                                                                                                                                                    | Test the behavior the patch changes. For native changes, run [the libvterm comparison](docs/termlib.md#upgrading-termlib).                                           |
| UI text                  | Add a string or plural in the UI module’s `src/main/res/values/strings.xml`. Share common text in `:core:ui`. Use positional arguments for values and resolve the resource in the screen or View, including accessibility labels.                                                                                                                                                                                                                                                                                                                                                                                                                                                          | The owning screen's host test for the visible wording or semantics                                                                                                   |

### SSH authentication

Rust's [`AuthMethod`](crates/tntmux-core/src/transport/mod.rs) and
[russh `AuthDriver`](crates/tntmux-core/src/transport/russh/auth/mod.rs) define
the available methods and how they run. Request secrets only through the typed
credential boundary. Android stores
[`AuthFlavor`](android/core/model/src/main/kotlin/com/tntmux/core/model/HostModels.kt)
with the host. Update its validation and the host editor's state and controls,
then map it to the core in
[`HostConnectionConfig.kt`](android/core/connections/src/main/kotlin/com/tntmux/core/connections/HostConnectionConfig.kt).
Platform credential access goes through
[`AppCredentials`](android/core/tmux/src/main/kotlin/com/tntmux/core/tmux/AppCredentials.kt)
and the app's service wiring.

Run the unit tests first. The wire tests need the Docker harness image.

```sh
cargo test --locked -p tntmux-core --features transport-russh --lib transport::russh::
scripts/harness/build-image.sh
TNTMUX_DOCKER_HARNESS=1 cargo test --locked -p tntmux-core --features transport-russh --test transport_russh -- --include-ignored
```

For Android changes, start with `scripts/dev/test.py HostFormTest
FfiSessionServiceTest`. For a change to transport behavior, run the real-host
smoke command from [build, test, and review](#build-test-and-review).
