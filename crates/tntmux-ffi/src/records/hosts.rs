use tntmux_core::hostkey::{FirstContact as CoreFirstContact, HostPin as CoreHostPin};
use tntmux_core::transport::Host;

#[cfg(doc)]
use crate::{CredentialSource, TntmuxCore, TntmuxError};

/// The host-key trust sources a [`TntmuxCore`] verifies against.
#[derive(uniffi::Record, Clone, Debug, Default)]
pub struct CoreConfig {
    /// App-owned `known_hosts` files, read only. The app's writable pin store uses the same
    /// format, so the security policy stays in the core.
    pub known_hosts_files: Vec<String>,
    /// The writable pin store: a `known_hosts` file the app names explicitly, never inferred from
    /// `known_hosts_files`. The core verifies against it too. Without it,
    /// [`TntmuxCore::accept_host_key`], [`TntmuxCore::list_host_pins`], and
    /// [`TntmuxCore::remove_host_pin`] fail with [`TntmuxError::PinStore`].
    pub host_pins_file: Option<String>,
}

/// What the first-contact prompt shows for a host key that has no pin, carried by
/// [`TntmuxError::HostKeyUnknown`].
///
/// To pin the key, pass the record unchanged to [`TntmuxCore::accept_host_key`]. Kotlin shows
/// these values but never parses or builds `known_hosts` lines.
#[derive(uniffi::Record, Clone, Debug)]
pub struct HostKeyFirstContact {
    /// The SSH host name that presented the key.
    pub host: String,
    /// The SSH port that presented the key.
    pub port: u16,
    /// The key's SSH algorithm, such as `ssh-ed25519`.
    pub algorithm: String,
    /// The SHA-256 fingerprint to show (`SHA256:…`).
    pub fingerprint_sha256: String,
    /// The canonical OpenSSH public key: input to [`TntmuxCore::accept_host_key`], never text to
    /// show.
    pub public_key_openssh: String,
    /// The algorithms this host already has pins for. Empty on a true first contact; otherwise,
    /// the host is known but presents a key type that has no pin.
    pub known_other_algorithms: Vec<String>,
}

impl From<CoreFirstContact> for HostKeyFirstContact {
    fn from(value: CoreFirstContact) -> Self {
        Self {
            host: value.host,
            port: value.port,
            algorithm: value.algorithm,
            fingerprint_sha256: value.fingerprint_sha256,
            public_key_openssh: value.public_key_openssh,
            known_other_algorithms: value.known_other_algorithms,
        }
    }
}

impl From<HostKeyFirstContact> for CoreFirstContact {
    fn from(value: HostKeyFirstContact) -> Self {
        Self {
            host: value.host,
            port: value.port,
            algorithm: value.algorithm,
            fingerprint_sha256: value.fingerprint_sha256,
            public_key_openssh: value.public_key_openssh,
            known_other_algorithms: value.known_other_algorithms,
        }
    }
}

/// One pin in the writable pin store, as [`TntmuxCore::list_host_pins`] lists it.
#[derive(uniffi::Record, Clone, Debug)]
pub struct HostPin {
    /// The host name stored in the pin.
    pub host: String,
    /// The SSH port stored in the pin.
    pub port: u16,
    /// The pinned key's SSH algorithm.
    pub algorithm: String,
    /// The pinned key's SHA-256 fingerprint (`SHA256:…`).
    pub fingerprint_sha256: String,
    /// The pin line's comment: for a pin the app made, the date it was pinned (`YYYY-MM-DD`).
    pub pinned_on: String,
}

impl From<CoreHostPin> for HostPin {
    fn from(value: CoreHostPin) -> Self {
        Self {
            host: value.host,
            port: value.port,
            algorithm: value.algorithm,
            fingerprint_sha256: value.fingerprint_sha256,
            pinned_on: value.pinned_on,
        }
    }
}

impl From<HostPin> for CoreHostPin {
    fn from(value: HostPin) -> Self {
        Self {
            host: value.host,
            port: value.port,
            algorithm: value.algorithm,
            fingerprint_sha256: value.fingerprint_sha256,
            pinned_on: value.pinned_on,
        }
    }
}

/// A host to connect to.
///
/// It holds no secret: the core fetches a saved password or key from the app's
/// [`CredentialSource`] only when the auth chain reaches it. SSH client options never cross the
/// boundary. The core pools one SSH connection for each distinct `HostConfig`.
#[derive(uniffi::Record, Clone, Debug, Default)]
pub struct HostConfig {
    /// The host's name or address.
    pub name: String,
    /// The SSH port; 22 when unset.
    pub port: Option<u16>,
    /// The login user. When it's unset, the core uses `$USER` or `$LOGNAME`, and fails with
    /// [`TntmuxError::Auth`] when neither is set.
    pub user: Option<String>,
    /// Permission to offer the app's device key, after the host's own key. Defaults to false.
    pub allow_device_key: bool,
    /// The id the app's [`CredentialSource`] knows this host's saved password by. The password
    /// is the auth chain's last resort.
    pub password_id: Option<String>,
    /// The id the app's [`CredentialSource`] knows this host's own imported key by. `"device"`
    /// here offers nothing: only `allow_device_key` offers the device key.
    #[uniffi(default = None)]
    pub key_id: Option<String>,
    /// Explicit SSH agent Unix socket path (for example, 1Password or Secretive on macOS) or
    /// `"none"` to suppress agent auth; unset falls back to `SSH_AUTH_SOCK`.
    #[cfg(feature = "desktop")]
    #[uniffi(default = None)]
    pub identity_agent: Option<String>,
}

impl From<&HostConfig> for Host {
    fn from(value: &HostConfig) -> Self {
        #[cfg(feature = "desktop")]
        let identity_agent = value.identity_agent.clone();
        #[cfg(not(feature = "desktop"))]
        let identity_agent = None;
        Self {
            name: value.name.clone(),
            port: value.port,
            user: value.user.clone(),
            key_id: value.key_id.clone(),
            allow_device_key: value.allow_device_key,
            password_id: value.password_id.clone(),
            identity_agent,
        }
    }
}
