# tmux adapters

`:core:tmux` implements the `:core:workspace` and `:core:connections` ports over
`:ffi`. It uses `:core:model` records and gets credentials from `:core:keyvault`
and `:core:secrets`.

From the repository root, run `scripts/dev/test.py AppCredentialsTest
TerminalFfiAdapterTest`.
