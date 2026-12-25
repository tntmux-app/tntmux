# Terminal input

`:terminal:input` owns the keyboard model that turns IME input into pane bytes
and the libvterm codes for extra keys. It uses `:core:input` records and
`:termlib` key and editor APIs. The IME adapter is `TerminalImeView` in
`:termlib`. See the [keyboard design](../../../docs/keyboard.md).

From the repository root, run `scripts/dev/test.py KeyboardModelTest`.
