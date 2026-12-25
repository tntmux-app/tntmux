# Android host test fixtures

`:core:testing` supplies saved records, port fakes, and Compose host activity
rules to test configurations. The fakes compile against the model, input, UI,
workspace, connections, data, diagnostics, programs, terminal interfaces, and
FFI bindings. Tests supply the real implementations they exercise.

The `analysis` build type checks the dependency declarations for the main and
Android test fixture source sets. Test suites live in the consuming modules.

Run a consumer from the repository root, for example `scripts/dev/test.py
TerminalControllerTest DesktopKeyboardTest`.
