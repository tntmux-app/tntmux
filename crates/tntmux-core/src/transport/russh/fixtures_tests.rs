use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::keys::PublicKey;

use super::SignInPrompts;
use super::handler::AuthBanners;
use crate::energy::{ConnectionStats, EnergyStats};
use crate::hostkey::{HostKey, HostKeyError, HostKeyVerifier, VerifyOutcome};
use crate::transport::{
    CredentialError, CredentialKey, Credentials, DEVICE_KEY_ID, Host, KeyHolding, Password,
};

// A fixed ed25519 public key (same fixture as the hostkey tests).
const ED25519_A: &str =
    "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIB3faJVLBInJmVX5wFSJDVwCPdb0h5rq/hUZKPvOu5DK test-a";

pub(super) fn test_key() -> PublicKey {
    PublicKey::from_openssh(ED25519_A).expect("fixture key parses")
}

pub(super) fn no_banner() -> AuthBanners {
    AuthBanners::new(None, ("example".into(), 22, "tim".into()))
}

pub(super) const CHECK_BANNER: &str = "# Tailscale SSH requires an additional check.\n\
     # To authenticate, visit: https://login.tailscale.com/a/abc123def\n";

#[derive(Default)]
pub(super) struct RecordedPrompts {
    events: Mutex<Vec<String>>,
    changed: tokio::sync::Notify,
}

impl RecordedPrompts {
    pub(super) fn events(&self) -> Vec<String> {
        self.events.lock().unwrap().clone()
    }

    pub(super) async fn wait_for(&self, count: usize) -> Vec<String> {
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let changed = self.changed.notified();
                let events = self.events();
                if events.len() >= count {
                    return events;
                }
                changed.await;
            }
        })
        .await
        .expect("sign-in prompt events")
    }

    fn push(&self, event: String) {
        self.events.lock().unwrap().push(event);
        self.changed.notify_waiters();
    }
}

impl SignInPrompts for RecordedPrompts {
    fn required(&self, _wait: u64, host: &str, port: u16, user: &str, url: &str) {
        self.push(format!("required {user}@{host}:{port} {url}"));
    }
    fn finished(&self, _wait: u64) {
        self.push("finished".into());
    }
}

pub(super) struct FixedVerifier(pub(super) Result<VerifyOutcome, HostKeyError>);
impl HostKeyVerifier for FixedVerifier {
    fn verify(&self, _h: &str, _p: u16, _k: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        self.0.clone()
    }
}

pub(super) fn unknown_outcome() -> VerifyOutcome {
    VerifyOutcome::Unknown {
        first_contact: crate::hostkey::FirstContact {
            host: "example".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            fingerprint_sha256: "SHA256:x".into(),
            public_key_openssh: HostKey::from(test_key()).to_openssh().unwrap(),
            known_other_algorithms: Vec::new(),
        },
    }
}

pub(super) struct AcceptNone;

impl russh::server::Handler for AcceptNone {
    type Error = russh::Error;

    async fn auth_none(&mut self, _user: &str) -> Result<russh::server::Auth, Self::Error> {
        Ok(russh::server::Auth::Accept)
    }
}

/// The in-process server's host, as a test's user.
pub(super) fn local_host(port: u16) -> Host {
    Host {
        name: "127.0.0.1".into(),
        port: Some(port),
        user: Some("tim".into()),
        ..Default::default()
    }
}

/// A russh server for one connection, running `handler`, and its port.
pub(super) async fn serve_once<H: russh::server::Handler + Send + 'static>(
    handler: H,
) -> (u16, tntmux_testkit::TestTask<()>) {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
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
    let server = tntmux_testkit::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        if let Ok(session) = russh::server::run_stream(config, socket, handler).await {
            let _ = session.await;
        }
    });
    (port, server)
}

pub(super) fn energy_connection() -> (Arc<EnergyStats>, Arc<ConnectionStats>) {
    let energy = EnergyStats::new();
    let host = Host {
        name: "example".into(),
        ..Host::default()
    };
    let stats = energy.connection(&host);
    stats.established();
    (energy, stats)
}

/// Saved passwords by id and an optional device key, recording each
/// fetch, signature, and unsealing.
#[derive(Default)]
pub(super) struct SavedPasswords {
    saved: BTreeMap<String, Password>,
    pub(super) fetched: Mutex<Vec<String>>,
    /// The device key and how it's held.
    device: Option<(ssh_key::PrivateKey, KeyHolding)>,
    /// What signing or unsealing the device key fails with.
    fail: Option<CredentialError>,
    /// Signatures made and keys unsealed.
    used: Mutex<Vec<&'static str>>,
    /// What the credentials hand over in place of the device key's halves.
    swap: Swap,
}

/// Credentials that hand over something other than the device key.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) enum Swap {
    #[default]
    None,
    /// Another key's private half, decrypted for the device key's public one.
    OtherPrivate,
    /// An RSA public key, which an encrypted copy must never sign for.
    RsaPublic,
}

/// A 2048-bit RSA public key with no private half anywhere.
const RSA_PUBLIC: &str = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQDL/AGHGDcwQO7mFLz55g9Av1OJMKIwXNXtxu/joXe0zHlzBNbUYopHxagYMndMZ/NOPHKqCK+emyzOZsP27bnQ8/8TMCjwRr4PD1CoirLDJI/cKL3U7BB/IvEi/Bc51HV7QjAOX3ti6vCvyZR/OHhg/mlMR4jrxmfLOrRx5gHOVH1TBAq8vYpSScB8EZN8rCQ1BrfU4QHORMi3Zp+qp+ZsWzCX0QTBwDqiq3w59/kOaRweOLBQxYQTr2CbUWzuCNSIv4MQ16rHotSTnNXoKoYTDRZMTq/+AZlVa93nEsVFVScIupAZMraAO1fH1rL9Wy7BUqiurO3x5OSRI9HUkxi5";

impl SavedPasswords {
    pub(super) fn with(id: &str, secret: &str) -> Arc<Self> {
        Arc::new(Self::saving(Some((id, secret))))
    }

    pub(super) fn saving(saved: Option<(&str, &str)>) -> Self {
        Self {
            saved: saved
                .map(|(id, secret)| (id.into(), Password::new(secret.into())))
                .into_iter()
                .collect(),
            ..Default::default()
        }
    }

    pub(super) fn with_device(
        mut self,
        holding: KeyHolding,
        fail: Option<CredentialError>,
        swap: Swap,
    ) -> Self {
        self.device = Some((device_key(), holding));
        self.fail = fail;
        self.swap = swap;
        self
    }

    pub(super) fn used(&self) -> Vec<&'static str> {
        self.used.lock().unwrap().clone()
    }

    fn device(
        &self,
        key_id: &str,
        holding: KeyHolding,
    ) -> Result<&ssh_key::PrivateKey, CredentialError> {
        assert_eq!(key_id, DEVICE_KEY_ID);
        let (key, held) = self.device.as_ref().expect("a device key");
        assert_eq!(*held, holding, "asked the wrong way for its key");
        self.fail.map_or(Ok(key), Err)
    }
}

/// The device key the test credentials hold.
pub(super) fn device_key() -> ssh_key::PrivateKey {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[7; 32])),
        "tntmux-android",
    )
    .unwrap()
}

impl Credentials for SavedPasswords {
    fn password(&self, password_id: &str) -> Result<Option<Password>, CredentialError> {
        self.fetched.lock().unwrap().push(password_id.into());
        Ok(self.saved.get(password_id).cloned())
    }

    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        assert_eq!(key_id, DEVICE_KEY_ID);
        Ok(self.device.as_ref().map(|(key, holding)| CredentialKey {
            public_key: match self.swap {
                Swap::RsaPublic => ssh_key::PublicKey::from_openssh(RSA_PUBLIC).unwrap(),
                _ => key.public_key().clone(),
            },
            holding: *holding,
        }))
    }

    fn sign(&self, key_id: &str, algorithm: &str, data: &[u8]) -> Result<Vec<u8>, CredentialError> {
        use russh::keys::signature::Signer as _;
        assert_eq!(algorithm, "ssh-ed25519");
        let key = self.device(key_id, KeyHolding::Held)?;
        self.used.lock().unwrap().push("signed");
        // A keystore gives Ed25519's raw 64 bytes.
        Ok(key.try_sign(data).unwrap().as_bytes().to_vec())
    }

    fn unseal(&self, key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError> {
        use ssh_key::private::{Ed25519Keypair, KeypairData};
        let key = self.device(key_id, KeyHolding::Sealed)?.clone();
        self.used.lock().unwrap().push("unsealed");
        Ok(match self.swap {
            Swap::OtherPrivate => ssh_key::PrivateKey::new(
                KeypairData::Ed25519(Ed25519Keypair::from_seed(&[8; 32])),
                "",
            )
            .unwrap(),
            _ => key,
        })
    }
}
