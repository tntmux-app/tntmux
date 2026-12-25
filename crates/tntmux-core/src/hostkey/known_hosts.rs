//! OpenSSH `known_hosts` policy (desktop, non-tailnet hosts).
//!
//! Entry *parsing* is `ssh_key::known_hosts`; the host *matching*
//! semantics live here and mirror sshd(8) SSH_KNOWN_HOSTS FILE FORMAT:
//!
//! - The candidate name is the bare lowercased hostname for port 22
//!   and `[host]:port` otherwise (exactly what OpenSSH writes).
//! - A pattern list applies if any positive pattern matches and no
//!   negated pattern matches (a negation anywhere vetoes the entry).
//! - `*` and `?` glob. `|1|salt|hash` entries compare
//!   `HMAC-SHA1(salt, candidate)` against the stored hash.
//! - `@revoked` + matching key ⇒ [`VerifyOutcome::Revoked`], and it
//!   wins over any other entry in any file.
//! - `@cert-authority` is out of scope (`docs/security/host-keys-and-auth.md`,
//!   "Desktop: other hosts"): the entry is ignored, neither trusted nor a
//!   mismatch.
//! - Malformed lines are skipped (never fatal, never trusted); an
//!   unreadable *existing* file is [`HostKeyError::Source`], which
//!   fails closed, not open. A missing file simply means no pins.

use std::path::PathBuf;

use hmac::{Hmac, KeyInit, Mac};
use sha1::Sha1;
use ssh_key::known_hosts::{Entry, HostPatterns, KnownHosts, Marker};

use super::{FirstContact, HostKey, HostKeyError, HostKeyVerifier, VerifyOutcome};

pub struct KnownHostsVerifier {
    paths: Vec<PathBuf>,
}

impl KnownHostsVerifier {
    /// Verify against explicit files, in order (revocation still wins
    /// across all of them, matching OpenSSH's UserKnownHostsFile list).
    pub fn new(paths: Vec<PathBuf>) -> Self {
        Self { paths }
    }

    fn verify_content(content: &str, host: &str, port: u16, key: &HostKey, state: &mut MatchState) {
        let candidate = candidate_name(host, port);
        for entry in KnownHosts::new(content) {
            let Ok(entry) = entry else {
                continue; // malformed line: skipped, never trusted
            };
            if !entry_applies(&entry, &candidate) {
                continue;
            }
            let same_key = key.matches(entry.public_key());
            match entry.marker() {
                Some(Marker::Revoked) => {
                    if same_key {
                        state.revoked = true;
                    }
                }
                Some(Marker::CertAuthority) => {}
                None => {
                    if same_key {
                        state.trusted = true;
                    } else if entry.public_key().algorithm() == key.as_public_key().algorithm() {
                        state
                            .same_alg_fingerprints
                            .push(HostKey::from(entry.public_key().clone()).fingerprint_sha256());
                    } else {
                        state
                            .other_algorithms
                            .push(entry.public_key().algorithm().to_string());
                    }
                }
            }
        }
    }
}

#[derive(Default)]
struct MatchState {
    revoked: bool,
    trusted: bool,
    same_alg_fingerprints: Vec<String>,
    other_algorithms: Vec<String>,
}

impl HostKeyVerifier for KnownHostsVerifier {
    fn verify(&self, host: &str, port: u16, key: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        let mut state = MatchState::default();
        for path in &self.paths {
            let content = match std::fs::read_to_string(path) {
                Ok(c) => c,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => {
                    return Err(HostKeyError::Source(format!(
                        "cannot read {}: {e}",
                        path.display()
                    )));
                }
            };
            Self::verify_content(&content, host, port, key, &mut state);
        }
        Ok(state.into_outcome(host, port, key))
    }
}

impl MatchState {
    fn into_outcome(self, host: &str, port: u16, key: &HostKey) -> VerifyOutcome {
        // Precedence: revocation > pin match > same-algorithm
        // disagreement > unknown. A revoked key stays revoked even if
        // another (for example, stale) entry still lists it as good.
        if self.revoked {
            VerifyOutcome::Revoked
        } else if self.trusted {
            VerifyOutcome::Trusted
        } else if !self.same_alg_fingerprints.is_empty() {
            VerifyOutcome::Mismatch {
                expected: self.same_alg_fingerprints,
                got: key.fingerprint_sha256(),
            }
        } else {
            VerifyOutcome::Unknown {
                first_contact: FirstContact {
                    host: host.to_string(),
                    port,
                    algorithm: key.algorithm(),
                    fingerprint_sha256: key.fingerprint_sha256(),
                    public_key_openssh: key
                        .to_openssh()
                        .expect("an already parsed public key must encode"),
                    known_other_algorithms: self.other_algorithms,
                },
            }
        }
    }
}

/// The name OpenSSH matches (and writes) for a host/port pair.
fn candidate_name(host: &str, port: u16) -> String {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    if port == 22 {
        host
    } else {
        format!("[{host}]:{port}")
    }
}

fn entry_applies(entry: &Entry, candidate: &str) -> bool {
    match entry.host_patterns() {
        HostPatterns::Patterns(patterns) => {
            let mut matched = false;
            for pattern in patterns {
                let (negated, pattern) = match pattern.strip_prefix('!') {
                    Some(rest) => (true, rest),
                    None => (false, pattern.as_str()),
                };
                if glob_match(&pattern.to_ascii_lowercase(), candidate) {
                    if negated {
                        return false; // a negation match vetoes the entry
                    }
                    matched = true;
                }
            }
            matched
        }
        HostPatterns::HashedName { salt, hash } => {
            let Ok(mut mac) = Hmac::<Sha1>::new_from_slice(salt) else {
                return false;
            };
            mac.update(candidate.as_bytes());
            mac.verify_slice(hash).is_ok()
        }
    }
}

/// sshd(8) PATTERNS: `*` matches any run (including empty), `?` any
/// single character; everything else is literal. Iterative two-pointer
/// matcher, which neither recurses nor blows up pathologically on
/// adversarial patterns.
fn glob_match(pattern: &str, text: &str) -> bool {
    let p: Vec<char> = pattern.chars().collect();
    let t: Vec<char> = text.chars().collect();
    let (mut pi, mut ti) = (0usize, 0usize);
    let mut star: Option<(usize, usize)> = None;
    while ti < t.len() {
        if pi < p.len() && (p[pi] == '?' || p[pi] == t[ti]) {
            pi += 1;
            ti += 1;
        } else if pi < p.len() && p[pi] == '*' {
            star = Some((pi, ti));
            pi += 1;
        } else if let Some((sp, st)) = star {
            pi = sp + 1;
            ti = st + 1;
            star = Some((sp, st + 1));
        } else {
            return false;
        }
    }
    while pi < p.len() && p[pi] == '*' {
        pi += 1;
    }
    pi == p.len()
}

#[cfg(test)]
mod tests {
    use super::super::tests::ED25519_A;
    use super::*;

    const ED25519_B: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJl0dPYnPk0aAf+ln1t4YePLdSvufE4CQrTgFAMPS4X test-b";
    const RSA_A: &str = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQCq2BUiLvR5Pjp9zyQ3q4wq+nwOhZFOayY+U6Q/+iCWqKmn3szh831XVQDhv7+UUMweEF7I/krYswXLQCWeAoUdkN5Kx4WrZ66bxiaTLN1PN6Y4aqc1Lt9WX9z728Qdni155FA1cc9BALEAB2e8nRCLo35GAUhLsvMHEQqF/uQOvHq7P9Ji92ESNavEsZqWznvmZFIgu6ucwP/2MLdsno7Ynu0WKsXReKp0yWDRdwFVCPgLBCTQpJ3/0e9A+AW6RRnOcANMIQW6/UcZBtPbA+zb0kBklHEjlchQYXAdAbq/a23oPOrWJ2DyjZEbngyXybEFyqZhyiPoO20IQ1asQlel test-rsa";

    fn key(s: &str) -> HostKey {
        HostKey::from_openssh(s).unwrap()
    }

    fn run(content: &str, host: &str, port: u16, k: &HostKey) -> VerifyOutcome {
        let mut state = MatchState::default();
        KnownHostsVerifier::verify_content(content, host, port, k, &mut state);
        state.into_outcome(host, port, k)
    }

    fn line(hosts: &str, key_line: &str) -> String {
        format!("{hosts} {key_line}\n")
    }

    #[test]
    fn exact_host_trusts_matching_key() {
        let content = line("example.com", ED25519_A);
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
        // Case-insensitive, and a trailing FQDN dot is normalized.
        assert_eq!(
            run(&content, "EXAMPLE.COM.", 22, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
    }

    #[test]
    fn same_algorithm_different_key_is_mismatch_not_unknown() {
        let content = line("example.com", ED25519_A);
        let got = run(&content, "example.com", 22, &key(ED25519_B));
        match got {
            VerifyOutcome::Mismatch { expected, got } => {
                assert_eq!(expected, vec![key(ED25519_A).fingerprint_sha256()]);
                assert_eq!(got, key(ED25519_B).fingerprint_sha256());
            }
            other => panic!("expected Mismatch, got {other:?}"),
        }
    }

    #[test]
    fn other_algorithm_only_is_unknown_with_warning_context() {
        let content = line("example.com", RSA_A);
        match run(&content, "example.com", 22, &key(ED25519_A)) {
            VerifyOutcome::Unknown { first_contact } => {
                assert_eq!(
                    first_contact.known_other_algorithms,
                    vec!["ssh-rsa".to_string()]
                );
            }
            other => panic!("expected Unknown, got {other:?}"),
        }
    }

    #[test]
    fn unknown_host_is_unknown_with_empty_context() {
        match run(
            &line("example.com", ED25519_A),
            "other.com",
            22,
            &key(ED25519_A),
        ) {
            VerifyOutcome::Unknown { first_contact } => {
                assert!(first_contact.known_other_algorithms.is_empty());
                assert_eq!(first_contact.host, "other.com");
                assert_eq!(first_contact.port, 22);
            }
            other => panic!("expected Unknown, got {other:?}"),
        }
    }

    #[test]
    fn nonstandard_port_matches_bracket_syntax_only() {
        let content = line("[example.com]:2222", ED25519_A);
        assert_eq!(
            run(&content, "example.com", 2222, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
        // Port 22 must not match the :2222 pin, and vice versa.
        assert!(matches!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Unknown { .. }
        ));
        let plain = line("example.com", ED25519_A);
        assert!(matches!(
            run(&plain, "example.com", 2222, &key(ED25519_A)),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn revoked_wins_over_a_later_good_entry() {
        let content = format!("@revoked example.com {ED25519_A}\nexample.com {ED25519_A}\n");
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Revoked
        );
        // …and over an EARLIER good entry too (order-independent).
        let content = format!("example.com {ED25519_A}\n@revoked example.com {ED25519_A}\n");
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Revoked
        );
    }

    #[test]
    fn revocation_is_per_key_not_per_host() {
        // Revoking key A must not block key B for the same host.
        let content = format!("@revoked example.com {ED25519_A}\nexample.com {ED25519_B}\n");
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_B)),
            VerifyOutcome::Trusted
        );
    }

    #[test]
    fn cert_authority_entries_are_ignored_not_trusted() {
        let content = format!("@cert-authority example.com {ED25519_A}\n");
        assert!(matches!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn negation_vetoes_even_when_a_positive_pattern_matches() {
        let content = line("*.example.com,!bad.example.com", ED25519_A);
        assert_eq!(
            run(&content, "good.example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
        assert!(matches!(
            run(&content, "bad.example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Unknown { .. }
        ));
        // Negation order must not matter.
        let content = line("!bad.example.com,*.example.com", ED25519_A);
        assert!(matches!(
            run(&content, "bad.example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Unknown { .. }
        ));
    }

    #[test]
    fn glob_semantics() {
        assert!(glob_match("*.example.com", "a.example.com"));
        assert!(glob_match("*", "anything"));
        assert!(glob_match("a?c", "abc"));
        assert!(!glob_match("a?c", "ac"));
        assert!(!glob_match("*.example.com", "example.com"));
        assert!(glob_match("**a**", "banana"));
        // Adversarial: many stars vs long non-matching text terminates.
        assert!(!glob_match(&"*a".repeat(50), &"b".repeat(2000)));
    }

    #[test]
    fn malformed_lines_are_skipped_without_poisoning_good_ones() {
        let content = format!(
            "not a key line\nexample.com ssh-ed25519 truncated!!\n\n# comment\nexample.com {ED25519_A}\n"
        );
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
    }

    #[test]
    fn crlf_endings_are_tolerated() {
        let content = format!("example.com {ED25519_A}\r\nother.com {ED25519_B}\r\n");
        assert_eq!(
            run(&content, "example.com", 22, &key(ED25519_A)),
            VerifyOutcome::Trusted
        );
    }

    #[test]
    fn missing_file_is_unknown_but_unreadable_file_is_an_error() {
        let verifier = KnownHostsVerifier::new(vec![PathBuf::from("/nonexistent/known_hosts")]);
        assert!(matches!(
            verifier.verify("example.com", 22, &key(ED25519_A)),
            Ok(VerifyOutcome::Unknown { .. })
        ));
        // A directory where the file should be is unreadable → Source.
        let verifier = KnownHostsVerifier::new(vec![PathBuf::from("/")]);
        assert!(matches!(
            verifier.verify("example.com", 22, &key(ED25519_A)),
            Err(HostKeyError::Source(_))
        ));
    }
}
