use std::sync::Arc;

use tntmux_core::ssh_key;
use tntmux_core::transport::Credentials;
use tntmux_core::transport::{
    CredentialError, CredentialKey, KeyHolding as CoreKeyHolding, Password,
};

use crate::credentials::CredentialRelay;
use crate::{CredentialFailure, CredentialSource, KeyHolding, SavedKey, generate_ed25519_key};

/// One saved password, or a failure for every id.
struct OneSaved(Result<Option<String>, CredentialFailure>);

impl CredentialSource for OneSaved {
    fn password(&self, password_id: String) -> Result<Option<String>, CredentialFailure> {
        assert_eq!(password_id, "host-1");
        self.0.clone()
    }
    fn key(&self, _: String) -> Result<Option<SavedKey>, CredentialFailure> {
        Ok(None)
    }
    fn sign(&self, _: String, _: String, _: Vec<u8>) -> Result<Vec<u8>, CredentialFailure> {
        Err(CredentialFailure::Lost)
    }
    fn unseal(&self, _: String) -> Result<Vec<u8>, CredentialFailure> {
        Err(CredentialFailure::Lost)
    }
}

/// Predictable bytes: enough to encrypt a test key.
struct CountingRng(u8);

impl ssh_key::rand_core::TryRng for CountingRng {
    type Error = std::convert::Infallible;

    fn try_next_u32(&mut self) -> Result<u32, Self::Error> {
        Ok(self.try_next_u64()? as u32)
    }

    fn try_next_u64(&mut self) -> Result<u64, Self::Error> {
        let mut bytes = [0; 8];
        self.try_fill_bytes(&mut bytes)?;
        Ok(u64::from_le_bytes(bytes))
    }

    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Self::Error> {
        for byte in dst {
            self.0 = self.0.wrapping_add(1);
            *byte = self.0;
        }
        Ok(())
    }
}

impl ssh_key::rand_core::TryCryptoRng for CountingRng {}

/// The device key, or a failure for every request.
struct DeviceKey {
    key: Result<Option<SavedKey>, CredentialFailure>,
    signature: Result<Vec<u8>, CredentialFailure>,
    sealed: Result<Vec<u8>, CredentialFailure>,
}

impl CredentialSource for DeviceKey {
    fn password(&self, _: String) -> Result<Option<String>, CredentialFailure> {
        Ok(None)
    }
    fn key(&self, key_id: String) -> Result<Option<SavedKey>, CredentialFailure> {
        assert_eq!(key_id, "device");
        self.key.clone()
    }
    fn sign(
        &self,
        key_id: String,
        algorithm: String,
        data: Vec<u8>,
    ) -> Result<Vec<u8>, CredentialFailure> {
        assert_eq!(
            (key_id.as_str(), algorithm.as_str(), data.as_slice()),
            ("device", "ssh-ed25519", &b"to sign"[..])
        );
        self.signature.clone()
    }
    fn unseal(&self, key_id: String) -> Result<Vec<u8>, CredentialFailure> {
        assert_eq!(key_id, "device");
        self.sealed.clone()
    }
}

#[test]
fn the_credential_relay_hands_over_keys_or_typed_failures() {
    let relay = CredentialRelay::default();
    // No source yet: no key.
    assert_eq!(relay.key("device"), Ok(None));
    assert_eq!(
        relay.sign("device", "ssh-ed25519", b"to sign"),
        Err(CredentialError::Lost)
    );
    assert!(matches!(relay.unseal("device"), Err(CredentialError::Lost)));

    let generated = generate_ed25519_key("tntmux-android".into()).unwrap();
    let public_key = ssh_key::PublicKey::from_openssh(&generated.public_key).unwrap();
    let source = |key, signature, sealed| -> Option<Arc<dyn CredentialSource>> {
        Some(Arc::new(DeviceKey {
            key,
            signature,
            sealed,
        }))
    };
    *relay.source.write().unwrap() = source(
        Ok(Some(SavedKey {
            public_key: generated.public_key.clone(),
            holding: KeyHolding::Held,
        })),
        Ok(vec![7; 64]),
        Ok(generated.private_key.clone()),
    );
    assert_eq!(
        relay.key("device"),
        Ok(Some(CredentialKey {
            public_key: public_key.clone(),
            holding: CoreKeyHolding::Held,
        }))
    );
    assert_eq!(
        relay.sign("device", "ssh-ed25519", b"to sign"),
        Ok(vec![7; 64])
    );
    assert_eq!(relay.unseal("device").unwrap().public_key(), &public_key);
    assert_eq!(
        CoreKeyHolding::from(KeyHolding::Sealed),
        CoreKeyHolding::Sealed
    );

    // A public half or a sealed key that doesn't parse is lost.
    let encrypted = ssh_key::PrivateKey::from_openssh(&generated.private_key)
        .unwrap()
        .encrypt(&mut CountingRng(0), "pass")
        .unwrap()
        .to_openssh(ssh_key::LineEnding::LF)
        .unwrap()
        .as_bytes()
        .to_vec();
    for sealed in [b"not a key".to_vec(), encrypted] {
        *relay.source.write().unwrap() = source(
            Ok(Some(SavedKey {
                public_key: "ssh-ed25519 not-base64".into(),
                holding: KeyHolding::Sealed,
            })),
            Ok(Vec::new()),
            Ok(sealed),
        );
        assert_eq!(relay.key("device"), Err(CredentialError::Lost));
        assert!(matches!(relay.unseal("device"), Err(CredentialError::Lost)));
    }
    // The source's failures arrive typed.
    for (failure, error) in [
        (CredentialFailure::Lost, CredentialError::Lost),
        (CredentialFailure::Busy, CredentialError::Busy),
    ] {
        *relay.source.write().unwrap() = source(Err(failure), Err(failure), Err(failure));
        assert_eq!(relay.key("device"), Err(error));
        assert_eq!(relay.sign("device", "ssh-ed25519", b"to sign"), Err(error));
        assert!(matches!(relay.unseal("device"), Err(e) if e == error));
    }
}

#[test]
fn the_credential_relay_hands_over_the_exact_password_or_a_typed_failure() {
    let relay = CredentialRelay::default();
    // No source yet: nothing is saved.
    assert_eq!(relay.password("host-1"), Ok(None));
    for (answer, expected) in [
        (
            Ok(Some(" exact café ".to_string())),
            Ok(Some(Password::new(" exact café ".into()))),
        ),
        (Ok(None), Ok(None)),
        (Err(CredentialFailure::Lost), Err(CredentialError::Lost)),
        (Err(CredentialFailure::Busy), Err(CredentialError::Busy)),
    ] {
        *relay.source.write().unwrap() = Some(Arc::new(OneSaved(answer)));
        assert_eq!(relay.password("host-1"), expected);
    }
    // Whatever else the app's source throws reads as busy.
    assert_eq!(
        CredentialFailure::from(uniffi::UnexpectedUniFFICallbackError::new("boom")),
        CredentialFailure::Busy
    );
}
