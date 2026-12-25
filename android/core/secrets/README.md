# Encrypted secret repositories

`:core:secrets` owns Android Keystore-backed secret storage. It implements the
contracts from `:core:connections` and uses `:core:model` types and the
persistence primitives in `:core:data`.

From the repository root, run `scripts/dev/test.py SavedCredentialsTest
SecretSettingsFormatTest CryptoOwnershipTest`.

Run the Keystore-only device suite to check token encryption and tamper
rejection against Android's Keystore.

```sh
TNTMUX_ANDROID_API=37 TNTMUX_ANDROID_KEYSTORE_ONLY=1 TNTMUX_ANDROID_COVERAGE=0 \
  scripts/android/run-device-tests.sh
```

Use the [phone route](../../../docs/device-and-phone-tests.md#hardware-keystore)
to check the same cipher operations on the physical device.
