use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::keys::HashAlg;

use super::RusshTransport;
use super::fixtures_tests::{FixedVerifier, SavedPasswords, Swap, device_key, unknown_outcome};
use crate::hostkey::VerifyOutcome;
use crate::transport::{
    AuthMethod, CredentialError, CredentialKey, Credentials, Host, KeyHolding, Password, Transport,
    TransportError,
};

struct CredentialRecorder {
    events: Arc<std::sync::Mutex<Vec<String>>>,
    /// Whether the offered key is one the user may sign in with.
    accept_offer: bool,
    accept_key: bool,
}
impl russh::server::Handler for CredentialRecorder {
    type Error = russh::Error;
    async fn auth_publickey_offered(
        &mut self,
        _: &str,
        _: russh::server::PublicKeyOffer<'_>,
    ) -> Result<russh::server::Auth, Self::Error> {
        self.events.lock().unwrap().push("probe".into());
        Ok(if self.accept_offer {
            russh::server::Auth::Accept
        } else {
            russh::server::Auth::reject()
        })
    }
    async fn auth_publickey(
        &mut self,
        _: &str,
        key: russh::server::VerifiedPublicKey<'_>,
    ) -> Result<russh::server::Auth, Self::Error> {
        assert_eq!(
            key.public_key.key_data(),
            device_key().public_key().key_data()
        );
        self.events.lock().unwrap().push("signed".into());
        Ok(if self.accept_key {
            russh::server::Auth::Accept
        } else {
            russh::server::Auth::reject()
        })
    }
    async fn auth_password(
        &mut self,
        _: &str,
        password: &str,
    ) -> Result<russh::server::Auth, Self::Error> {
        self.events
            .lock()
            .unwrap()
            .push(format!("password:{password}"));
        Ok(russh::server::Auth::Accept)
    }
}

/// One sign-in against the recording server.
struct WireCase {
    allowed: bool,
    holding: KeyHolding,
    /// What signing or unsealing the device key fails with.
    fail: Option<CredentialError>,
    accept_offer: bool,
    accept_key: bool,
    trusted: bool,
    secret: Option<&'static str>,
    swap: Swap,
}

const WIRE: WireCase = WireCase {
    allowed: true,
    holding: KeyHolding::Held,
    fail: None,
    accept_offer: true,
    accept_key: true,
    trusted: true,
    secret: Some(" fallback "),
    swap: Swap::None,
};

#[tokio::test]
async fn credential_wire_permission_and_exact_password() {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    const CHILD: &str = "TNTMUX_CREDENTIAL_WIRE_CHILD";
    if std::env::var_os(CHILD).is_none() {
        let status = tokio::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "transport::russh::credential_wire_tests::credential_wire_permission_and_exact_password",
                "--exact",
                "--nocapture",
            ])
            .env_remove("SSH_AUTH_SOCK")
            .env(CHILD, "1")
            .kill_on_drop(true)
            .status()
            .await
            .unwrap();
        assert!(status.success());
        return;
    }
    let cases = [
        WireCase {
            allowed: false,
            secret: Some(" café e\u{301} "),
            ..WIRE
        },
        WireCase {
            allowed: false,
            secret: Some("   "),
            ..WIRE
        },
        WireCase {
            secret: None,
            ..WIRE
        },
        WireCase {
            holding: KeyHolding::Sealed,
            secret: None,
            ..WIRE
        },
        WireCase {
            accept_key: false,
            ..WIRE
        },
        WireCase {
            holding: KeyHolding::Sealed,
            accept_key: false,
            ..WIRE
        },
        WireCase {
            trusted: false,
            secret: Some(" never disclose "),
            ..WIRE
        },
        // A host without the key installed: nothing is signed or unsealed.
        WireCase {
            accept_offer: false,
            ..WIRE
        },
        WireCase {
            holding: KeyHolding::Sealed,
            accept_offer: false,
            ..WIRE
        },
        // A signature that can't be made falls through to the password at
        // once, rather than stalling the sign-in.
        WireCase {
            fail: Some(CredentialError::Busy),
            ..WIRE
        },
        WireCase {
            holding: KeyHolding::Sealed,
            fail: Some(CredentialError::Lost),
            ..WIRE
        },
        // A decrypted key that isn't the one offered signs nothing; an
        // encrypted RSA key is never offered, nor decrypted
        // (RUSTSEC-2023-0071).
        WireCase {
            holding: KeyHolding::Sealed,
            swap: Swap::OtherPrivate,
            ..WIRE
        },
        WireCase {
            holding: KeyHolding::Sealed,
            swap: Swap::RsaPublic,
            ..WIRE
        },
    ];
    for case in cases {
        let WireCase {
            allowed,
            holding,
            fail,
            accept_offer,
            accept_key,
            trusted,
            secret,
            swap,
        } = case;
        let events = Arc::new(std::sync::Mutex::new(Vec::new()));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let key = ssh_key::PrivateKey::new(
            KeypairData::Ed25519(Ed25519Keypair::from_seed(&[9; 32])),
            "",
        )
        .unwrap();
        let mut config = russh::server::Config::default();
        config.keys = vec![key];
        config.auth_rejection_time = Duration::ZERO;
        let config = Arc::new(config);
        let recorded = events.clone();
        let server = tntmux_testkit::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            if let Ok(session) = russh::server::run_stream(
                config,
                socket,
                CredentialRecorder {
                    events: recorded,
                    accept_offer,
                    accept_key,
                },
            )
            .await
            {
                let _ = session.await;
            }
        });
        let verdict = if trusted {
            VerifyOutcome::Trusted
        } else {
            unknown_outcome()
        };
        let credentials = Arc::new(
            SavedPasswords::saving(secret.map(|s| ("pw-1", s))).with_device(holding, fail, swap),
        );
        let transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(verdict))))
            .with_credentials(credentials.clone());
        let host = Host {
            name: "127.0.0.1".into(),
            port: Some(port),
            user: Some("test".into()),
            allow_device_key: allowed,
            password_id: secret.map(|_| "pw-1".into()),
            ..Default::default()
        };
        let result = tokio::time::timeout(Duration::from_secs(10), transport.connect(&host))
            .await
            .unwrap();
        assert_eq!(result.is_ok(), trusted);
        let captured = events.lock().unwrap().clone();
        // The key's private half is used only once the server accepts it,
        // and only once.
        let used = credentials.used();
        let offered = allowed && swap != Swap::RsaPublic;
        let used_key = offered && trusted && accept_offer && fail.is_none();
        let signs = used_key && swap == Swap::None;
        let expected: &[&str] = match (used_key, holding) {
            (false, _) => &[],
            (true, KeyHolding::Held) => &["signed"],
            (true, KeyHolding::Sealed) => &["unsealed"],
        };
        assert_eq!(used, expected, "{swap:?}");
        if !trusted {
            assert!(captured.is_empty());
        } else {
            assert_eq!(captured.iter().any(|s| s == "probe"), offered);
            assert_eq!(captured.iter().any(|s| s == "signed"), signs);
            if !signs || !accept_key {
                assert_eq!(
                    captured.last(),
                    Some(&format!("password:{}", secret.unwrap()))
                );
            } else {
                assert!(!captured.iter().any(|s| s.starts_with("password:")));
            }
        }
        // The password is read only when sent: never for an untrusted
        // host, nor once the device key signed in.
        let sent = captured.iter().any(|s| s.starts_with("password:"));
        let fetched = credentials.fetched.lock().unwrap().clone();
        assert_eq!(fetched.len(), usize::from(sent), "{fetched:?}");
        drop(result);
        server.abort();
    }
}

/// A host's own imported key, held or encrypted, which records each
/// signature and each unsealing.
struct ImportedKey {
    key: Option<(ssh_key::PrivateKey, KeyHolding)>,
    /// What looking the key up fails with.
    missing: Option<CredentialError>,
    used: Mutex<Vec<String>>,
}

/// The SSH ECDSA blob `mpint r || mpint s` as the DER a keystore gives.
fn ecdsa_der(blob: &[u8]) -> Vec<u8> {
    use russh::keys::ssh_encoding::{Decode as _, Decoder};
    fn length(out: &mut Vec<u8>, length: usize) {
        match length {
            0..=0x7f => out.push(length as u8),
            0x80..=0xff => out.extend([0x81, length as u8]),
            _ => out.extend([0x82, (length >> 8) as u8, length as u8]),
        }
    }
    let mut reader = Decoder::new(blob).unwrap();
    let mut body = Vec::new();
    for _ in 0..2 {
        let value = ssh_key::Mpint::decode(&mut reader).unwrap();
        let bytes = value.as_bytes();
        let pad = bytes.first().is_none_or(|b| b & 0x80 != 0);
        body.push(0x02);
        length(&mut body, bytes.len() + usize::from(pad));
        if pad {
            body.push(0x00);
        }
        body.extend_from_slice(bytes);
    }
    reader.finish(()).unwrap();
    let mut der = vec![0x30];
    length(&mut der, body.len());
    der.extend(body);
    der
}

impl Credentials for ImportedKey {
    fn password(&self, _: &str) -> Result<Option<Password>, CredentialError> {
        Ok(None)
    }

    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        assert_eq!(key_id, "key-1");
        self.missing.map_or(Ok(()), Err)?;
        Ok(self.key.as_ref().map(|(key, holding)| CredentialKey {
            public_key: key.public_key().clone(),
            holding: *holding,
        }))
    }

    fn sign(&self, key_id: &str, algorithm: &str, data: &[u8]) -> Result<Vec<u8>, CredentialError> {
        use russh::keys::signature::Signer as _;
        use ssh_key::private::KeypairData;
        assert_eq!(key_id, "key-1");
        let (key, holding) = self.key.as_ref().unwrap();
        assert_eq!(*holding, KeyHolding::Held);
        self.used.lock().unwrap().push(algorithm.into());
        // Each the way a keystore gives it: RSA's PKCS#1 bytes with the
        // hash asked for, ECDSA's DER pair, Ed25519's 64 bytes.
        Ok(match key.key_data() {
            KeypairData::Rsa(pair) => {
                let hash = match algorithm {
                    "rsa-sha2-256" => HashAlg::Sha256,
                    "rsa-sha2-512" => HashAlg::Sha512,
                    other => panic!("asked for {other}"),
                };
                (pair, Some(hash))
                    .try_sign(data)
                    .unwrap()
                    .as_bytes()
                    .to_vec()
            }
            KeypairData::Ecdsa(_) => {
                assert_eq!(algorithm, key.algorithm().as_str());
                ecdsa_der(key.try_sign(data).unwrap().as_bytes())
            }
            _ => key.try_sign(data).unwrap().as_bytes().to_vec(),
        })
    }

    fn unseal(&self, key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError> {
        assert_eq!(key_id, "key-1");
        let (key, holding) = self.key.as_ref().unwrap();
        assert_eq!(*holding, KeyHolding::Sealed);
        self.used.lock().unwrap().push("unsealed".into());
        Ok(key.clone())
    }
}

/// Accepts the one key it expects, recording each verified signature's
/// algorithm; russh checks the signature before asking.
struct KeyRecorder {
    expected: ssh_key::PublicKey,
    events: Arc<std::sync::Mutex<Vec<String>>>,
}

impl russh::server::Handler for KeyRecorder {
    type Error = russh::Error;
    async fn auth_publickey_offered(
        &mut self,
        _: &str,
        _: russh::server::PublicKeyOffer<'_>,
    ) -> Result<russh::server::Auth, Self::Error> {
        Ok(russh::server::Auth::Accept)
    }
    async fn auth_publickey(
        &mut self,
        _: &str,
        key: russh::server::VerifiedPublicKey<'_>,
    ) -> Result<russh::server::Auth, Self::Error> {
        assert_eq!(key.public_key.key_data(), self.expected.key_data());
        self.events
            .lock()
            .unwrap()
            .push(key.public_key.algorithm().as_str().into());
        Ok(russh::server::Auth::Accept)
    }
}

#[tokio::test]
async fn an_imported_key_signs_in_held_or_encrypted() {
    use ssh_key::{Algorithm, EcdsaCurve};
    const CHILD: &str = "TNTMUX_IMPORTED_KEY_CHILD";
    if std::env::var_os(CHILD).is_none() {
        let status = tokio::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "transport::russh::credential_wire_tests::an_imported_key_signs_in_held_or_encrypted",
                "--exact",
                "--nocapture",
            ])
            .env_remove("SSH_AUTH_SOCK")
            .env(CHILD, "1")
            .kill_on_drop(true)
            .status()
            .await
            .unwrap();
        assert!(status.success());
        return;
    }
    let random =
        |algorithm| ssh_key::PrivateKey::random(&mut crate::keys::OsRng, algorithm).unwrap();
    let rsa = crate::keys::parse_private_key(
        include_str!("../../../tests/fixtures/import-keys/rsa2048-pkcs1.pem"),
        None,
    )
    .unwrap();
    let ed25519 = random(Algorithm::Ed25519);
    let p256 = random(Algorithm::Ecdsa {
        curve: EcdsaCurve::NistP256,
    });
    let cases = [
        (Some((ed25519, KeyHolding::Held)), None, Ok("ssh-ed25519")),
        (
            Some((p256.clone(), KeyHolding::Held)),
            None,
            Ok("ecdsa-sha2-nistp256"),
        ),
        (
            Some((
                random(Algorithm::Ecdsa {
                    curve: EcdsaCurve::NistP384,
                }),
                KeyHolding::Held,
            )),
            None,
            Ok("ecdsa-sha2-nistp384"),
        ),
        (
            Some((
                random(Algorithm::Ecdsa {
                    curve: EcdsaCurve::NistP521,
                }),
                KeyHolding::Held,
            )),
            None,
            Ok("ecdsa-sha2-nistp521"),
        ),
        (Some((rsa.clone(), KeyHolding::Held)), None, Ok("rsa-sha2-")),
        (
            Some((p256.clone(), KeyHolding::Sealed)),
            None,
            Ok("unsealed"),
        ),
        // An encrypted RSA key is never offered, nor decrypted
        // (RUSTSEC-2023-0071); a key never imported is skipped; one that
        // can't be read ends the sign-in, as a password does.
        (Some((rsa, KeyHolding::Sealed)), None, Err("failed")),
        (None, None, Err("failed")),
        (None, Some(CredentialError::Lost), Err("lost")),
    ];
    for (key, missing, outcome) in cases {
        let events = Arc::new(std::sync::Mutex::new(Vec::new()));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let mut config = russh::server::Config::default();
        config.keys = vec![random(Algorithm::Ed25519)];
        config.auth_rejection_time = Duration::ZERO;
        let config = Arc::new(config);
        let recorder = KeyRecorder {
            expected: key.as_ref().map_or_else(
                || p256.public_key().clone(),
                |(key, _)| key.public_key().clone(),
            ),
            events: events.clone(),
        };
        let server = tntmux_testkit::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            if let Ok(session) = russh::server::run_stream(config, socket, recorder).await {
                let _ = session.await;
            }
        });
        let credentials = Arc::new(ImportedKey {
            key,
            missing,
            used: Mutex::default(),
        });
        let transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))))
            .with_credentials(credentials.clone());
        let host = Host {
            name: "127.0.0.1".into(),
            port: Some(port),
            user: Some("test".into()),
            key_id: Some("key-1".into()),
            ..Default::default()
        };
        let result = tokio::time::timeout(Duration::from_secs(10), transport.connect(&host))
            .await
            .unwrap();
        let used = credentials.used.lock().unwrap().clone();
        let verified = events.lock().unwrap().clone();
        match outcome {
            Ok(expected) => {
                assert!(result.is_ok(), "{expected}: {:?}", result.err());
                assert_eq!(used.len(), 1, "{used:?}");
                assert!(used[0].starts_with(expected), "{used:?}");
                assert_eq!(verified.len(), 1);
            }
            Err(expected) => {
                let error = result.err().expect(expected);
                assert!(
                    used.is_empty() && verified.is_empty(),
                    "{used:?} {verified:?}"
                );
                match (expected, error) {
                    ("failed", TransportError::AuthFailed { methods_tried, .. }) => {
                        assert_eq!(methods_tried[0], AuthMethod::None);
                    }
                    ("lost", TransportError::CredentialUnavailable { method, error }) => {
                        assert_eq!((method, error), (AuthMethod::Key, CredentialError::Lost));
                    }
                    (expected, error) => panic!("{expected}: {error:?}"),
                }
            }
        }
        server.abort();
    }
}
