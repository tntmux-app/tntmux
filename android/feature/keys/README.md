# SSH key screens

`:feature:keys` owns the key manager, its state holder, and the key picker. It
uses the key vault's Kotlin interfaces, model text validation, and shared UI.
App composition wires navigation and supplies the hosts that use each key.

From the repository root, run `scripts/dev/test.py SshKeysViewModelTest
SshKeysScreenTest SshKeyPickerTest KeyImportWiringTest KeyFileTest`.
