# Generated Rust bindings

The Gradle module `:ffi` builds the Android Rust library and generates the
Kotlin UniFFI interface. The FFI adapters use the generated interface to
implement app contracts. Workspace, desktop, sessions, host keys, and
diagnostics also consume generated types directly. The
[binding consumer allowance](../gradle/ffi-consumers.txt) lists the modules that
may compile against the generated types. Use app-owned types in new feature
interfaces.

The FFI adapter tests live in `:core:tmux`. From the repository root, run
`scripts/dev/test.py FfiSessionServiceTest`.
