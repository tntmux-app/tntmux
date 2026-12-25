# Saved workspace model

`:core:model` owns the saved collections, preferences, hosts, validated
identities, geometry, and JSON codecs. It depends on `:core:input` and
kotlinx.serialization.

From the repository root, run `scripts/dev/test.py HostValidationTest
HostAuthenticationValidationTest CollectionCodecGoldenTest`.
