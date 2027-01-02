//! Tailnet peer discovery.
//!
//! Desktop callers query this adapter independently of the session client and transport.
//! Saved hosts and SSH config aliases work with either transport.
//!
//! [`TailscaleDiscovery`] runs `tailscale status --json` with Tailscale's
//! own command-line tool, parsed by [`parse_status`], with a short
//! in-process cache so a caller that polls stays cheap.

use std::sync::Mutex;
use std::time::{Duration, Instant};

use async_trait::async_trait;

/// One reachable-in-principle host on the tailnet.
///
/// `name` is the first MagicDNS label: the peer's identity.
/// `HostName` is *not* an identity: it can contain spaces
/// ("Pixel 9 Pro").
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Peer {
    /// First label of the MagicDNS name, for example `devbox`.
    pub name: String,
    /// Full DNS name, trailing dot stripped, for example
    /// `devbox.tail123.ts.net`.
    pub dns_name: String,
    /// Whether tailscale reports the peer online.
    pub online: bool,
    /// `OS` field as reported (`linux`, `android`, and so on); empty if unknown.
    pub os: String,
    /// ACL tags, such as `tag:server`.
    pub tags: Vec<String>,
    /// Shared into this tailnet from another one (`ShareeNode`).
    pub shared: bool,
}

#[derive(Debug)]
pub enum DiscoveryError {
    /// The discovery backend could not run at all (missing binary, …).
    Unavailable(String),
    /// The backend ran but produced unparseable output.
    Malformed(String),
}

impl std::fmt::Display for DiscoveryError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DiscoveryError::Unavailable(e) => write!(f, "discovery unavailable: {e}"),
            DiscoveryError::Malformed(e) => write!(f, "discovery output malformed: {e}"),
        }
    }
}

impl std::error::Error for DiscoveryError {}

#[async_trait]
pub trait Discovery: Send + Sync {
    async fn peers(&self) -> Result<Vec<Peer>, DiscoveryError>;
}

/// Parse `tailscale status --json`. Pure, so the fixture tests live on
/// this function.
///
/// Reads `BackendState` and `Peer.*.{DNSName, Online, OS, Tags,
/// ShareeNode}`. `Self` is not a peer. A backend that is not
/// `Running` yields an empty list (degraded, not an error): config
/// hosts must keep working with tailscale stopped.
pub fn parse_status(json: &str) -> Result<Vec<Peer>, DiscoveryError> {
    let v: serde_json::Value =
        serde_json::from_str(json).map_err(|e| DiscoveryError::Malformed(e.to_string()))?;

    if v.get("BackendState").and_then(|s| s.as_str()) != Some("Running") {
        return Ok(Vec::new());
    }

    let mut peers = Vec::new();
    let Some(map) = v.get("Peer").and_then(|p| p.as_object()) else {
        // No peers at all is a lonely but valid tailnet.
        return Ok(Vec::new());
    };
    for peer in map.values() {
        let dns_name = peer
            .get("DNSName")
            .and_then(|d| d.as_str())
            .unwrap_or("")
            .trim_end_matches('.')
            .to_string();
        if dns_name.is_empty() {
            // Nothing addressable: skip rather than invent a name.
            continue;
        }
        let name = dns_name
            .split('.')
            .next()
            .expect("split always yields one item")
            .to_string();
        peers.push(Peer {
            name,
            dns_name,
            online: peer
                .get("Online")
                .and_then(|o| o.as_bool())
                .unwrap_or(false),
            os: peer
                .get("OS")
                .and_then(|o| o.as_str())
                .unwrap_or("")
                .to_string(),
            tags: peer
                .get("Tags")
                .and_then(|t| t.as_array())
                .map(|a| {
                    a.iter()
                        .filter_map(|t| t.as_str())
                        .map(str::to_string)
                        .collect()
                })
                .unwrap_or_default(),
            shared: peer
                .get("ShareeNode")
                .and_then(|s| s.as_bool())
                .unwrap_or(false),
        });
    }
    Ok(peers)
}

/// How long a `tailscale status` result stays fresh, so a caller that
/// polls doesn't run the `tailscale` command each time.
const CACHE_TTL: Duration = Duration::from_secs(5);

pub struct TailscaleDiscovery {
    binary: String,
    cache: Mutex<Option<(Instant, Vec<Peer>)>>,
}

impl TailscaleDiscovery {
    pub fn new() -> Self {
        Self::with_binary("tailscale")
    }

    /// Desktop constructor resolving standard macOS app-bundle and Homebrew paths before `PATH`.
    pub fn for_desktop() -> Self {
        Self::with_binary(crate::hostkey::resolve_tailscale_binary())
    }

    /// Override the binary name. Tests point this at a stub or at a
    /// nonexistent name to prove degradation.
    pub fn with_binary(binary: impl Into<String>) -> Self {
        Self {
            binary: binary.into(),
            cache: Mutex::new(None),
        }
    }

    async fn fetch(&self) -> Result<Vec<Peer>, DiscoveryError> {
        let out = tokio::process::Command::new(&self.binary)
            .args(["status", "--json"])
            .stdin(std::process::Stdio::null())
            .output()
            .await
            .map_err(|e| DiscoveryError::Unavailable(format!("{}: {e}", self.binary)))?;
        if !out.status.success() {
            return Err(DiscoveryError::Unavailable(format!(
                "{} status --json exited {:?}",
                self.binary,
                out.status.code()
            )));
        }
        parse_status(&String::from_utf8_lossy(&out.stdout))
    }
}

impl Default for TailscaleDiscovery {
    fn default() -> Self {
        Self::new()
    }
}

#[async_trait]
impl Discovery for TailscaleDiscovery {
    async fn peers(&self) -> Result<Vec<Peer>, DiscoveryError> {
        if let Some((at, peers)) = self.cache.lock().expect("cache lock").as_ref()
            && at.elapsed() < CACHE_TTL
        {
            return Ok(peers.clone());
        }
        let peers = self.fetch().await?;
        *self.cache.lock().expect("cache lock") = Some((Instant::now(), peers.clone()));
        Ok(peers)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A minimal but shape-faithful `tailscale status --json` document.
    fn status_json(backend: &str, peers: &[(&str, &str, bool, &str, &str, bool)]) -> String {
        // (key, dns, online, os, tags-json, sharee)
        let peer_objs: Vec<String> = peers
            .iter()
            .map(|(key, dns, online, os, tags, sharee)| {
                format!(
                    r#""nodekey:{key}": {{
                        "HostName": "irrelevant host name",
                        "DNSName": "{dns}",
                        "Online": {online},
                        "OS": "{os}",
                        "Tags": {tags},
                        "ShareeNode": {sharee},
                        "ID": "x{key}",
                        "TailscaleIPs": ["100.64.0.1"]
                    }}"#
                )
            })
            .collect();
        format!(
            r#"{{
                "Version": "1.98.9",
                "BackendState": "{backend}",
                "Self": {{
                    "HostName": "me",
                    "DNSName": "me.tail.ts.net.",
                    "Online": true
                }},
                "Peer": {{ {} }}
            }}"#,
            peer_objs.join(",")
        )
    }

    #[test]
    fn online_offline_tagged_shared_parse() {
        let json = status_json(
            "Running",
            &[
                ("aa", "devbox.tail.ts.net.", true, "linux", "null", false),
                ("bb", "pi.tail.ts.net.", false, "linux", "null", false),
                (
                    "cc",
                    "srv.tail.ts.net.",
                    true,
                    "linux",
                    r#"["tag:server", "tag:ci"]"#,
                    false,
                ),
                ("dd", "guest.other.ts.net.", true, "darwin", "null", true),
            ],
        );
        let mut peers = parse_status(&json).unwrap();
        peers.sort_by(|a, b| a.name.cmp(&b.name));
        assert_eq!(
            peers.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(),
            ["devbox", "guest", "pi", "srv"]
        );
        let by_name = |n: &str| peers.iter().find(|p| p.name == n).unwrap();
        assert!(by_name("devbox").online);
        assert_eq!(by_name("devbox").dns_name, "devbox.tail.ts.net");
        assert!(!by_name("pi").online);
        assert_eq!(by_name("srv").tags, ["tag:server", "tag:ci"]);
        assert!(by_name("guest").shared);
        assert_eq!(by_name("guest").os, "darwin");
    }

    #[test]
    fn hostname_never_becomes_identity() {
        // The phone: `HostName` has spaces, `DNSName` is the identity.
        let json = status_json(
            "Running",
            &[(
                "ee",
                "pixel-9-pro.tail.ts.net.",
                true,
                "android",
                "null",
                false,
            )],
        );
        let peers = parse_status(&json).unwrap();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].name, "pixel-9-pro");
        assert!(!peers[0].name.contains(' '));
    }

    #[test]
    fn stopped_backend_is_empty_not_error() {
        let json = status_json(
            "Stopped",
            &[("aa", "devbox.tail.ts.net.", true, "linux", "null", false)],
        );
        assert_eq!(parse_status(&json).unwrap(), Vec::new());
        // NeedsLogin likewise.
        let json = status_json("NeedsLogin", &[]);
        assert_eq!(parse_status(&json).unwrap(), Vec::new());
    }

    #[test]
    fn missing_or_null_peer_map_is_empty() {
        assert_eq!(
            parse_status(r#"{"BackendState": "Running"}"#).unwrap(),
            Vec::new()
        );
        assert_eq!(
            parse_status(r#"{"BackendState": "Running", "Peer": null}"#).unwrap(),
            Vec::new()
        );
    }

    #[test]
    fn empty_dnsname_is_skipped() {
        let json = status_json(
            "Running",
            &[
                ("aa", "", true, "linux", "null", false),
                ("bb", "ok.tail.ts.net.", true, "linux", "null", false),
            ],
        );
        let peers = parse_status(&json).unwrap();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].name, "ok");
    }

    #[test]
    fn junk_json_is_malformed() {
        assert!(matches!(
            parse_status("not json at all"),
            Err(DiscoveryError::Malformed(_))
        ));
        // Truncated document.
        let full = status_json("Running", &[]);
        assert!(matches!(
            parse_status(&full[..full.len() / 2]),
            Err(DiscoveryError::Malformed(_))
        ));
    }

    #[test]
    fn big_peer_map_parses() {
        let entries: Vec<(String, String)> = (0..500)
            .map(|i| (format!("k{i}"), format!("host{i}.tail.ts.net.")))
            .collect();
        let peers: Vec<(&str, &str, bool, &str, &str, bool)> = entries
            .iter()
            .map(|(k, d)| (k.as_str(), d.as_str(), true, "linux", "null", false))
            .collect();
        let json = status_json("Running", &peers);
        assert_eq!(parse_status(&json).unwrap().len(), 500);
    }

    #[tokio::test]
    async fn missing_binary_is_unavailable_not_panic() {
        let d = TailscaleDiscovery::with_binary("tntmux-no-such-tailscale");
        match d.peers().await {
            Err(DiscoveryError::Unavailable(_)) => {}
            other => panic!("expected Unavailable, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn cache_hits_within_ttl() {
        use std::os::unix::fs::PermissionsExt;
        let dir =
            std::env::temp_dir().join(format!("tntmux-discovery-cache-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let counter = dir.join("count");
        let script = dir.join("fake-tailscale");
        std::fs::write(
            &script,
            format!(
                "#!/bin/sh\necho x >> '{}'\nprintf '%s' '{}'\n",
                counter.display(),
                r#"{"BackendState":"Running","Peer":{"nodekey:aa":{"DNSName":"h.t.ts.net.","Online":true}}}"#,
            ),
        )
        .unwrap();
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();

        let d = TailscaleDiscovery::with_binary(script.to_str().unwrap());
        // Exec'ing a just-written file can race other tests' fork+exec in
        // this process: a forked child briefly inherits the test's write fd and
        // exec fails ETXTBSY (rust-lang/rust#22315). Retry until the
        // window closes; only this error is retried.
        let p1 = loop {
            match d.peers().await {
                Ok(p) => break p,
                Err(DiscoveryError::Unavailable(e)) if e.contains("Text file busy") => {
                    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                }
                Err(e) => panic!("unexpected discovery error: {e:?}"),
            }
        };
        let p2 = d.peers().await.unwrap();
        assert_eq!(p1, p2);
        assert_eq!(p1.len(), 1);
        assert_eq!(
            std::fs::read_to_string(&counter).unwrap().lines().count(),
            1,
            "second peers() within the TTL must not refetch"
        );
        std::fs::remove_dir_all(&dir).ok();
    }

    /// Failures must bypass the cache, so that a transient tailscale
    /// error doesn't stick for the TTL.
    #[tokio::test]
    async fn errors_are_not_cached() {
        let _ = TailscaleDiscovery::for_desktop();
        let d = TailscaleDiscovery::with_binary("tntmux-no-such-tailscale");
        assert!(d.peers().await.is_err());
        assert!(d.peers().await.is_err());
        assert!(d.cache.lock().unwrap().is_none());
    }
}
