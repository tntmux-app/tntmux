# Throwaway keys for the import tests

These test-only keys sign nothing anywhere. `keys.rs`'s tests read them to check
each format the app imports, and each refusal. The encrypted ones use the
passphrase `test words` unless their names say otherwise.

- **Generated with OpenSSL 3.5 for these tests:**
  - `rsa2048-pkcs1.pem`, `rsa1024-pkcs1.pem`: PKCS#1;
  - `rsa2048-pkcs1-aes128.pem`, `rsa2048-pkcs1-des3.pem`: the same 2048-bit key,
    encrypted;
  - `ec-p256-sec1.pem`: SEC1; `ec-p256-sec1-aes128.pem`: the same key with
    OpenSSL's legacy PEM encryption;
  - `ec-p256-pkcs8-*.pem`: the same key as encrypted PKCS#8, named by how:
    `aes128` (PBKDF2 over HMAC-SHA-256, the one that opens), `scrypt`, `iter3m`
    (3,000,000 PBKDF2 iterations), `sha1prf`, `pbes1`, and `des3`;
  - `ec-secp256k1-sec1.pem`: SEC1 on a curve the app doesn't import;
  - `dsa1024-pkcs8-enc.pem`: DSA as encrypted PKCS#8;
  - `ed448-pkcs8.pem`: Ed448 as PKCS#8.
- **The ssh-key crate's own test vectors** (0.7.0-rc.11, `tests/examples`,
  Apache-2.0 OR MIT):
  - `ed25519.ppk`, and `ed25519-enc-123.ppk` (passphrase `123`);
  - `rsa3072-enc-123.ppk2`: PuTTY's version 2 format (passphrase `123`);
  - `dsa1024-openssh`, `rsa3072-openssh`.

The tests make their own Ed25519, ECDSA, OpenSSH, PKCS#8, and security keys too.
