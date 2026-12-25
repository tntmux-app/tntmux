# Terminal engine adapter

`:terminal:engine` implements the workspace engine over termlib. It uses the FFI
bindings and both input modules. The app composes it with the workspace.

The terminal engine tests live in `:app`, and read an engine's screen text
through this module's test fixtures. From the repository root, run
`scripts/dev/test.py TerminalEngineTest`.
