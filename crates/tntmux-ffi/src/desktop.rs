//! Desktop-only FFI exports: `ChainVerifier` core construction, Tailscale peer discovery,
//! and read-only `~/.ssh/config` host-alias lookup.

use std::path::PathBuf;
use std::sync::Arc;

use tntmux_core::discovery::{Discovery, DiscoveryError, Peer};
use tntmux_core::hostkey::{
    ChainVerifier, HostKeyVerifier, HostPinStore, KnownHostsVerifier, TailnetVerifier, TrustSource,
};
use tntmux_core::ssh_config::{SshConfigHost, parse_ssh_config_file};

use crate::errors::map_pin_store;
use crate::{RetryClass, TntmuxCore, TntmuxError};

/// Host-key verification settings for a desktop [`TntmuxCore`].
#[derive(uniffi::Record, Clone, Debug, Default)]
pub struct DesktopCoreConfig {
    /// User-managed OpenSSH `known_hosts` files, read only (typically `~/.ssh/known_hosts`).
    pub known_hosts_files: Vec<String>,
    /// TNTmux's writable TOFU pin store (`host_pins`). Verified alongside `known_hosts_files` in
    /// one [`KnownHostsVerifier`] so `@revoked` entries in `~/.ssh/known_hosts` override app pins.
    pub host_pins_file: Option<String>,
    /// When `true`, check Tailscale's distributed `sshHostKeys` first (falling through to
    /// `known_hosts` when Tailscale is absent, stopped, or has no pin for the host).
    #[uniffi(default = true)]
    pub enable_tailnet_verifier: bool,
}

/// One peer discovered from the local Tailscale command-line tool (`tailscale status --json`).
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct TailscalePeer {
    /// First MagicDNS label (the peer's short identity, for example `devbox`).
    pub name: String,
    /// Full MagicDNS name with trailing dot stripped (for example `devbox.tail123.ts.net`).
    pub dns_name: String,
    /// Whether Tailscale currently reports the peer online.
    pub online: bool,
    /// Operating system reported by Tailscale (`linux`, `macos`, `android`, and so on).
    pub os: String,
    /// ACL tags assigned to the peer, such as `tag:server`.
    pub tags: Vec<String>,
    /// Whether the peer is shared from another tailnet (`ShareeNode`).
    pub shared: bool,
}

impl From<Peer> for TailscalePeer {
    fn from(value: Peer) -> Self {
        Self {
            name: value.name,
            dns_name: value.dns_name,
            online: value.online,
            os: value.os,
            tags: value.tags,
            shared: value.shared,
        }
    }
}

/// One concrete `Host` alias parsed read-only from `~/.ssh/config`.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct SshConfigHostRecord {
    /// Concrete `Host` alias name.
    pub alias: String,
    /// Resolved `HostName` directive, when present.
    pub hostname: Option<String>,
    /// Resolved `User` directive, when present.
    pub user: Option<String>,
    /// Resolved `Port` directive, when present.
    pub port: Option<u16>,
    /// First `IdentityFile` path with `~/` expanded, when present.
    pub identity_file: Option<String>,
    /// Resolved `IdentityAgent` socket path with `~/` expanded, when present.
    pub identity_agent: Option<String>,
}

impl From<SshConfigHost> for SshConfigHostRecord {
    fn from(value: SshConfigHost) -> Self {
        Self {
            alias: value.alias,
            hostname: value.hostname,
            user: value.user,
            port: value.port,
            identity_file: value.identity_file,
            identity_agent: value.identity_agent,
        }
    }
}

/// Parses an OpenSSH client config file (and its `Include` files) read-only.
///
/// Missing files return an empty list; unreadable existing files fail with
/// [`TntmuxError::Internal`].
#[uniffi::export]
pub fn parse_ssh_config(
    path: String,
    home_dir: Option<String>,
) -> Result<Vec<SshConfigHostRecord>, TntmuxError> {
    let home = home_dir.map(PathBuf::from);
    let hosts = parse_ssh_config_file(&PathBuf::from(path), home.as_deref()).map_err(|_| {
        TntmuxError::Internal {
            retry: RetryClass::NeedsUser,
        }
    })?;
    Ok(hosts.into_iter().map(Into::into).collect())
}

pub(super) fn build_desktop_verifier(
    known_hosts_files: Vec<String>,
    host_pins_file: Option<String>,
    enable_tailnet_verifier: bool,
) -> Arc<dyn HostKeyVerifier> {
    let mut sources: Vec<(PathBuf, TrustSource)> = known_hosts_files
        .into_iter()
        .map(|path| (PathBuf::from(path), TrustSource::KnownHosts))
        .collect();
    if let Some(pin_path) = host_pins_file {
        let pin_buf = PathBuf::from(pin_path);
        if !sources.iter().any(|(existing, _)| *existing == pin_buf) {
            sources.push((pin_buf, TrustSource::AppPinStore));
        }
    }
    let known_hosts = KnownHostsVerifier::with_sources(sources);
    if enable_tailnet_verifier {
        Arc::new(ChainVerifier::new(
            TailnetVerifier::optional_desktop(),
            known_hosts,
        ))
    } else {
        Arc::new(known_hosts)
    }
}

pub(super) fn map_discovery_error(error: DiscoveryError) -> TntmuxError {
    match error {
        DiscoveryError::Unavailable(_) => TntmuxError::Connect {
            retry: RetryClass::Transient,
        },
        DiscoveryError::Malformed(_) => TntmuxError::Protocol {
            retry: RetryClass::Transient,
        },
    }
}

#[uniffi::export]
impl TntmuxCore {
    /// Creates a desktop core using [`ChainVerifier`] over optional Tailscale pins and a unified
    /// [`KnownHostsVerifier`] spanning read-only `~/.ssh/known_hosts` and TNTmux's writable
    /// `host_pins`.
    #[uniffi::constructor]
    pub fn new_desktop(config: DesktopCoreConfig) -> Result<Arc<Self>, TntmuxError> {
        let pin_store = config
            .host_pins_file
            .as_ref()
            .map(|path| HostPinStore::new(PathBuf::from(path)).map(Arc::new))
            .transpose()
            .map_err(map_pin_store)?;
        let verifier = build_desktop_verifier(
            config.known_hosts_files,
            config.host_pins_file,
            config.enable_tailnet_verifier,
        );
        Self::from_verifier(verifier, pin_store)
    }

    /// Discovers peers from the local `tailscale` command-line tool (`Tailscale.app`, Homebrew,
    /// or `PATH`), reusing this core's short in-process cache.
    ///
    /// Returns an empty list when Tailscale is installed but stopped; fails with
    /// [`TntmuxError::Connect`] when the binary is unavailable.
    pub fn discover_tailscale_peers(&self) -> Result<Vec<TailscalePeer>, TntmuxError> {
        self.discover_peers_with(self.discovery.as_ref())
    }
}

impl TntmuxCore {
    pub(super) fn discover_peers_with(
        &self,
        discovery: &dyn Discovery,
    ) -> Result<Vec<TailscalePeer>, TntmuxError> {
        let peers = self
            .runtime
            .block_on(discovery.peers())?
            .map_err(map_discovery_error)?;
        Ok(peers.into_iter().map(Into::into).collect())
    }
}
