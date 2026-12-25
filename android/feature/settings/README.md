# Workspace settings

`:feature:settings` owns preference controls, shortcut and key editors, Support,
and About. It uses the model, input, workspace, and shared UI. App composition
supplies platform actions.

From the repository root, run `scripts/dev/test.py WorkspacePreferencesTest
SettingsEditorsTest AboutPanelTest`. `:app`'s `AppAboutTest` verifies About and
Support with the app's version, packaged documents, and diagnostics wiring.
