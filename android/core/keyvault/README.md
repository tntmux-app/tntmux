# SSH key vault

`:core:keyvault` owns key parsing, storage, and signing. It returns typed
device-key availability, storage details, and import outcomes. The hosts and
keys features format the messages they display. The adapter uses the FFI
bindings, connection contracts, data, and secrets.

From the repository root, run `scripts/dev/test.py SshKeyVaultTest
PrivateKeyImporterTest AndroidKeystoreAdapterTest`. The module supplies an
in-memory vault fixture for the credential adapter tests in `:core:tmux`.

Use the following command to test key import and signing on the Android 17
emulator.

```sh
TNTMUX_ANDROID_API=37 TNTMUX_ANDROID_KEYSTORE_ONLY=1 TNTMUX_ANDROID_COVERAGE=0 \
  scripts/android/run-device-tests.sh
```

Ed25519, RSA, and ECDSA import and device-key signing run in this module's test
APK. The
[phone route](../../../docs/device-and-phone-tests.md#hardware-keystore) also
exercises signing where the phone holds the key in secure hardware.
