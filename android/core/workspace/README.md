# Workspace coordination

The Gradle module `:core:workspace` owns tile and collection orchestration,
terminal ownership, and recovery. It uses `:core:connections`, `:core:data`,
`:core:input`, `:core:model`, `:programs`, and `:termlib`. Its session
snapshots, layout data, and failure types come from `:ffi`. App composition
supplies concrete session adapters.

From the repository root, run `scripts/dev/test.py CollectionCoordinatorTest
TerminalControllerTest`.
