use tntmux_core::{keys, ssh_key};

use crate::{
    ImportedKeyMaterial, InvalidArgumentReason, KeyImportError, RetryClass, TntmuxError,
    ed25519_public_key_line, generate_ed25519_key, parse_private_key, public_key_fingerprint,
};

#[test]
fn generated_keys_and_keystore_public_halves_become_lines_and_fingerprints() {
    let generated = generate_ed25519_key("tntmux-android".into()).unwrap();
    assert!(
        generated.public_key.starts_with("ssh-ed25519 "),
        "{}",
        generated.public_key
    );
    assert!(generated.public_key.ends_with(" tntmux-android"));
    // The private half is the unencrypted OpenSSH key the relay unseals.
    let private = ssh_key::PrivateKey::from_openssh(&generated.private_key).unwrap();
    assert!(!private.is_encrypted());
    assert_eq!(
        private.public_key().to_openssh().unwrap(),
        generated.public_key
    );
    let other = generate_ed25519_key(String::new()).unwrap();
    assert_ne!(other.public_key, generated.public_key);

    // A Keystore-held key's raw public half gives the same line.
    let ssh_key::public::KeyData::Ed25519(raw) = private.public_key().key_data() else {
        panic!("not Ed25519");
    };
    assert_eq!(
        ed25519_public_key_line(raw.0.to_vec(), "tntmux-android".into()).unwrap(),
        generated.public_key
    );
    assert!(matches!(
        ed25519_public_key_line(vec![0; 31], String::new()),
        Err(TntmuxError::InvalidArgument {
            reason: InvalidArgumentReason::InvalidPublicKey,
            retry: RetryClass::Fatal
        })
    ));

    assert_eq!(
        public_key_fingerprint(generated.public_key.clone()).unwrap(),
        private
            .public_key()
            .fingerprint(ssh_key::HashAlg::Sha256)
            .to_string()
    );
    assert!(
        public_key_fingerprint(generated.public_key)
            .unwrap()
            .starts_with("SHA256:")
    );
    assert!(matches!(
        public_key_fingerprint("ssh-ed25519 not-base64".into()),
        Err(TntmuxError::InvalidArgument {
            reason: InvalidArgumentReason::InvalidPublicKey,
            retry: RetryClass::Fatal
        })
    ));
}

#[test]
fn an_imported_key_hands_over_its_line_its_envelope_and_its_numbers() {
    use ssh_key::{Algorithm, EcdsaCurve, LineEnding, PrivateKey};
    let random = |algorithm| {
        let mut key = PrivateKey::random(&mut keys::OsRng, algorithm).unwrap();
        key.set_comment("test words");
        key
    };
    let rsa = include_str!("../../tntmux-core/tests/fixtures/import-keys/rsa2048-pkcs1.pem");
    let cases = [
        (
            random(Algorithm::Ed25519)
                .to_openssh(LineEnding::LF)
                .unwrap()
                .to_string(),
            "ssh-ed25519",
            256,
        ),
        (
            random(Algorithm::Ecdsa {
                curve: EcdsaCurve::NistP256,
            })
            .to_openssh(LineEnding::LF)
            .unwrap()
            .to_string(),
            "ecdsa-sha2-nistp256",
            256,
        ),
        (
            random(Algorithm::Ecdsa {
                curve: EcdsaCurve::NistP384,
            })
            .to_openssh(LineEnding::LF)
            .unwrap()
            .to_string(),
            "ecdsa-sha2-nistp384",
            384,
        ),
        (
            random(Algorithm::Ecdsa {
                curve: EcdsaCurve::NistP521,
            })
            .to_openssh(LineEnding::LF)
            .unwrap()
            .to_string(),
            "ecdsa-sha2-nistp521",
            521,
        ),
        (rsa.to_string(), "ssh-rsa", 2048),
    ];
    for (text, algorithm, bits) in cases {
        let imported = parse_private_key(text, Some("unused".into())).unwrap();
        assert_eq!(
            (imported.algorithm.as_str(), imported.bits),
            (algorithm, bits)
        );
        // The envelope's copy is the same key, unencrypted.
        let private = PrivateKey::from_openssh(&imported.private_key).unwrap();
        assert!(!private.is_encrypted());
        assert_eq!(
            private.public_key().to_openssh().unwrap(),
            imported.public_key
        );
        assert_eq!(
            public_key_fingerprint(imported.public_key.clone()).unwrap(),
            imported.fingerprint
        );
        match (imported.material, private.key_data()) {
            (
                ImportedKeyMaterial::Ed25519 { seed },
                ssh_key::private::KeypairData::Ed25519(pair),
            ) => {
                assert_eq!(seed, pair.private.to_bytes());
            }
            (
                ImportedKeyMaterial::Ecdsa { curve, scalar },
                ssh_key::private::KeypairData::Ecdsa(pair),
            ) => {
                let expected = match bits {
                    256 => "secp256r1",
                    384 => "secp384r1",
                    _ => "secp521r1",
                };
                assert_eq!(curve, expected);
                assert_eq!(scalar, pair.private_key_bytes());
            }
            (
                ImportedKeyMaterial::Rsa {
                    modulus,
                    public_exponent,
                    private_exponent,
                    prime_p,
                    prime_q,
                    crt_coefficient,
                },
                ssh_key::private::KeypairData::Rsa(pair),
            ) => {
                let positive = |value: &ssh_key::Mpint| value.as_bytes().to_vec();
                assert_eq!(modulus, positive(pair.public().n()));
                assert_eq!(modulus.len() * 8, 2048);
                assert_eq!(public_exponent, positive(pair.public().e()));
                assert_eq!(private_exponent, positive(pair.private().d()));
                assert_eq!(prime_p, positive(pair.private().p()));
                assert_eq!(prime_q, positive(pair.private().q()));
                assert_eq!(crt_coefficient, positive(pair.private().iqmp()));
            }
            _ => panic!("{algorithm}: the wrong numbers"),
        }
    }
}

#[test]
fn each_import_refusal_crosses_typed() {
    let rsa = include_str!("../../tntmux-core/tests/fixtures/import-keys/rsa1024-pkcs1.pem");
    assert!(matches!(
        parse_private_key(rsa.into(), None),
        Err(KeyImportError::RsaSize { bits: 1024 })
    ));
    assert!(matches!(
        parse_private_key("not a key".into(), None),
        Err(KeyImportError::NotAKey)
    ));
    use keys::ImportRefusal as Refusal;
    for (refusal, expected) in [
        (Refusal::NotAKey, "NotAKey"),
        (Refusal::PassphraseNeeded, "PassphraseNeeded"),
        (Refusal::WrongPassphrase, "WrongPassphrase"),
        (Refusal::UnsupportedEncryption, "UnsupportedEncryption"),
        (Refusal::Dsa, "Dsa"),
        (Refusal::SecurityKey, "SecurityKey"),
        (Refusal::RsaSize { bits: 1024 }, "RsaSize { bits: 1024 }"),
        (
            Refusal::Unsupported {
                algorithm: "x".into(),
            },
            "Unsupported { algorithm: \"x\" }",
        ),
    ] {
        assert_eq!(KeyImportError::from(refusal).to_string(), expected);
    }
}
