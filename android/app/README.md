# Android composition root

`:app` owns the launcher, workspace service, navigation, and adapter wiring. The
composition root can use the production `:core:*`, `:feature:*`, and
`:terminal:*` modules, `:diagnostics`, `:programs`, and the `:ffi` and
`:termlib` adapters. Host tests use the shared `:core:testing` fixtures.

From the repository root, run `scripts/dev/test.py AppNavigationPolicyTest
WorkspaceServiceTest` for host coverage of composition and lifecycle.
[Rendering tests](../../docs/rendering.md#testing) cover the terminal engine and
GL renderer.
