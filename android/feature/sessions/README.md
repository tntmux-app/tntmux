# Session browser

The Gradle module `:feature:sessions` owns selection and browsing of tmux
sessions. It uses `:core:connections`, `:core:model`, and `:core:ui`. The
first-contact host key prompt uses `HostKeyFirstContact` from the generated
`:ffi` bindings.

From the repository root, run `scripts/dev/test.py SessionListViewModelTest
SessionListScreenTest`.
