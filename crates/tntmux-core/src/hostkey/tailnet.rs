//! Tailnet policy (desktop): pin against the host keys Tailscale
//! itself distributes in `tailscale status --json`, as each peer's
//! `sshHostKeys` (full `<alg> <base64>` lines).
//!
//! Trust argument (`docs/security/host-keys-and-auth.md`,
//! "Desktop: tailnet hosts"): tailscaled learns peers' SSH host keys
//! over the authenticated control plane, so a match binds the SSH
//! server to the WireGuard identity the connection already routes to.
//! No TOFU window at all for tailnet hosts.
//!
//! Scope guard: Tailscale SSH answers on port 22 of the tailnet
//! address only. For any other port this verifier returns
//! [`VerifyOutcome::Unknown`]: a sidecar sshd on :2222 is *not*
//! vouched for by the control plane; that's `known_hosts` territory.

use std::process::Command;

use super::{FirstContact, HostKey, HostKeyError, HostKeyVerifier, VerifyOutcome};

pub struct TailnetVerifier {
    source: StatusSource,
}

enum StatusSource {
    /// Run `<binary> status --json` per verification (the status is
    /// cheap: tailscaled answers from memory over the LocalAPI).
    Command(String),
    /// Canned JSON for tests.
    #[cfg(test)]
    Fixed(String),
}

impl TailnetVerifier {
    pub fn new() -> Self {
        Self::with_binary("tailscale")
    }

    pub fn with_binary(binary: impl Into<String>) -> Self {
        Self {
            source: StatusSource::Command(binary.into()),
        }
    }

    /// Test constructor: verify against fixed status JSON.
    #[cfg(test)]
    pub fn from_status_json(json: impl Into<String>) -> Self {
        Self {
            source: StatusSource::Fixed(json.into()),
        }
    }

    fn status_json(&self) -> Result<String, HostKeyError> {
        match &self.source {
            #[cfg(test)]
            StatusSource::Fixed(json) => Ok(json.clone()),
            StatusSource::Command(binary) => {
                let out = Command::new(binary)
                    .args(["status", "--json"])
                    .output()
                    .map_err(|e| HostKeyError::Source(format!("running {binary}: {e}")))?;
                if !out.status.success() {
                    return Err(HostKeyError::Source(format!(
                        "{binary} status --json failed: {}",
                        String::from_utf8_lossy(&out.stderr).trim()
                    )));
                }
                String::from_utf8(out.stdout)
                    .map_err(|e| HostKeyError::Source(format!("status output not UTF-8: {e}")))
            }
        }
    }
}

impl Default for TailnetVerifier {
    fn default() -> Self {
        Self::new()
    }
}

impl HostKeyVerifier for TailnetVerifier {
    fn verify(&self, host: &str, port: u16, key: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        let unknown = |known_other_algorithms: Vec<String>| VerifyOutcome::Unknown {
            first_contact: FirstContact {
                host: host.to_string(),
                port,
                algorithm: key.algorithm(),
                fingerprint_sha256: key.fingerprint_sha256(),
                public_key_openssh: key
                    .to_openssh()
                    .expect("an already parsed public key must encode"),
                known_other_algorithms,
            },
        };

        if port != 22 {
            return Ok(unknown(Vec::new()));
        }

        let status: serde_json::Value = serde_json::from_str(&self.status_json()?)
            .map_err(|e| HostKeyError::Source(format!("bad status JSON: {e}")))?;
        let peers = status
            .get("Peer")
            .and_then(|p| p.as_object())
            .ok_or_else(|| HostKeyError::Source("status JSON has no Peer map".into()))?;

        let Some(peer) = peers.values().find(|p| peer_is(p, host)) else {
            return Ok(unknown(Vec::new()));
        };

        let mut same_alg_fingerprints = Vec::new();
        let mut other_algorithms = Vec::new();
        for line in peer
            .get("sshHostKeys")
            .and_then(|k| k.as_array())
            .into_iter()
            .flatten()
            .filter_map(|k| k.as_str())
        {
            // A malformed distributed key must not mask a valid pin on
            // another line, but is worth failing closed on if it's the
            // only line for this algorithm: parse errors are skipped
            // here and the presented key simply never matches them.
            let Ok(pinned) = HostKey::from_openssh(line) else {
                continue;
            };
            if key.matches(pinned.as_public_key()) {
                return Ok(VerifyOutcome::Trusted);
            }
            if pinned.algorithm() == key.algorithm() {
                same_alg_fingerprints.push(pinned.fingerprint_sha256());
            } else {
                other_algorithms.push(pinned.algorithm());
            }
        }

        if !same_alg_fingerprints.is_empty() {
            return Ok(VerifyOutcome::Mismatch {
                expected: same_alg_fingerprints,
                got: key.fingerprint_sha256(),
            });
        }
        Ok(unknown(other_algorithms))
    }
}

/// Does this status peer entry denote `host`? Accepts every form a user
/// can type: the tailnet short name (`HostName`), the MagicDNS name
/// (`DNSName`, which carries a trailing dot), or a Tailscale IP.
/// Comparison is case-insensitive and trailing-dot-blind.
fn peer_is(peer: &serde_json::Value, host: &str) -> bool {
    let want = host.trim_end_matches('.').to_ascii_lowercase();
    let field = |name: &str| {
        peer.get(name)
            .and_then(|v| v.as_str())
            .map(|s| s.trim_end_matches('.').to_ascii_lowercase())
    };
    if field("HostName").is_some_and(|h| h == want) || field("DNSName").is_some_and(|d| d == want) {
        return true;
    }
    peer.get("TailscaleIPs")
        .and_then(|v| v.as_array())
        .into_iter()
        .flatten()
        .filter_map(|v| v.as_str())
        .any(|ip| ip.eq_ignore_ascii_case(&want))
}

#[cfg(test)]
mod tests {
    use super::super::tests::ED25519_A;
    use super::*;

    #[test]
    fn the_default_asks_tailscale_and_a_failed_status_is_a_source_error() {
        assert!(matches!(
            TailnetVerifier::default().source,
            StatusSource::Command(ref binary) if binary == "tailscale"
        ));
        // `false` exits non-zero: reported, never parsed as an empty status.
        let error = TailnetVerifier::with_binary("false")
            .status_json()
            .unwrap_err();
        assert!(
            matches!(error, HostKeyError::Source(ref message) if message.starts_with("false status --json failed")),
            "{error:?}"
        );
        // Whatever the command prints is the status, as is.
        assert_eq!(
            TailnetVerifier::with_binary("echo").status_json().unwrap(),
            "status --json\n"
        );
    }

    const ED25519_B: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJl0dPYnPk0aAf+ln1t4YePLdSvufE4CQrTgFAMPS4X";

    fn key(s: &str) -> HostKey {
        HostKey::from_openssh(s).unwrap()
    }

    /// Shape captured from real `tailscale status --json` (2026-07-18,
    /// sanitized): peers keyed by node key, `DNSName` with trailing
    /// dot, `sshHostKeys` as full key lines. `Self` present to prove
    /// the verifier never matches it as a peer, even by its name's
    /// prefix.
    fn status(ssh_host_keys: &str) -> String {
        format!(
            r#"{{
              "Self": {{ "HostName": "dev", "DNSName": "dev.tail123.ts.net.",
                         "TailscaleIPs": ["100.1.1.1"] }},
              "Peer": {{
                "nodekey:aaa": {{
                  "HostName": "devbox",
                  "DNSName": "devbox.tail123.ts.net.",
                  "TailscaleIPs": ["100.64.0.2", "fd7a:115c:a1e0::2"],
                  "sshHostKeys": [{ssh_host_keys}]
                }},
                "nodekey:bbb": {{
                  "HostName": "nosshkeys",
                  "DNSName": "nosshkeys.tail123.ts.net.",
                  "TailscaleIPs": ["100.2.2.2"]
                }}
              }}
            }}"#
        )
    }

    #[test]
    fn matches_by_short_name_dnsname_and_ip() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        for host in [
            "devbox",
            "DEVBOX",
            "devbox.tail123.ts.net",
            "devbox.tail123.ts.net.",
            "100.64.0.2",
        ] {
            assert_eq!(
                v.verify(host, 22, &key(ED25519_A)).unwrap(),
                VerifyOutcome::Trusted,
                "host form {host}"
            );
        }
    }

    #[test]
    fn wrong_key_same_algorithm_is_mismatch() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        match v.verify("devbox", 22, &key(ED25519_B)).unwrap() {
            VerifyOutcome::Mismatch { expected, got } => {
                assert_eq!(expected, vec![key(ED25519_A).fingerprint_sha256()]);
                assert_eq!(got, key(ED25519_B).fingerprint_sha256());
            }
            other => panic!("expected Mismatch, got {other:?}"),
        }
    }

    #[test]
    fn peer_without_ssh_host_keys_is_unknown_never_trusted() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        assert!(matches!(
            v.verify("nosshkeys", 22, &key(ED25519_A)).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn unknown_peer_is_unknown() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        assert!(matches!(
            v.verify("stranger", 22, &key(ED25519_A)).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn self_node_is_not_matched_as_a_peer() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        assert!(matches!(
            v.verify("dev", 22, &key(ED25519_A)).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn non_22_port_is_never_vouched_for() {
        let v = TailnetVerifier::from_status_json(status(&format!("\"{ED25519_A}\"")));
        assert!(matches!(
            v.verify("devbox", 2222, &key(ED25519_A)).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn malformed_distributed_line_does_not_mask_a_valid_pin() {
        let keys = format!("\"garbage keyline\", \"{ED25519_A}\"");
        let v = TailnetVerifier::from_status_json(status(&keys));
        assert_eq!(
            v.verify("devbox", 22, &key(ED25519_A)).unwrap(),
            VerifyOutcome::Trusted
        );
    }

    #[test]
    fn malformed_status_json_is_an_error_not_a_pass() {
        for bad in ["not json", "{}", r#"{"Peer": 42}"#] {
            let v = TailnetVerifier::from_status_json(bad);
            assert!(matches!(
                v.verify("devbox", 22, &key(ED25519_A)),
                Err(HostKeyError::Source(_))
            ));
        }
    }

    #[test]
    fn missing_binary_is_a_source_error() {
        let v = TailnetVerifier::with_binary("/nonexistent/tailscale");
        assert!(matches!(
            v.verify("devbox", 22, &key(ED25519_A)),
            Err(HostKeyError::Source(_))
        ));
    }
}
