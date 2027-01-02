use std::ffi::OsStr;
use std::sync::Arc;

use async_trait::async_trait;
use russh::keys::HashAlg;

use super::auth::{
    AuthDriver, PlannedMethod, local_signing_algorithm_allowed, planned_methods,
    resolve_agent_socket, run_auth_chain,
};
use super::fixtures_tests::{CHECK_BANNER, no_banner, test_key};
use super::handler::{AuthBanners, SessionEnd};
use crate::transport::{
    AuthMethod, CredentialError, CredentialKey, DEVICE_KEY_ID, KeyHolding, Password, TransportError,
};

#[test]
fn device_key_permission_matrix() {
    for allowed in [false, true] {
        for device in [false, true] {
            for password in [None, Some("pw-1")] {
                for agent in [None, Some(OsStr::new("/agent"))] {
                    // A host naming the device key's id gets no key
                    // step: only the permission offers it.
                    for key in [None, Some("key-1"), Some(DEVICE_KEY_ID)] {
                        let mut expected = vec![PlannedMethod::None];
                        if agent.is_some() {
                            expected.push(PlannedMethod::Agent);
                        }
                        if key == Some("key-1") {
                            expected.push(PlannedMethod::Key("key-1".into()));
                        }
                        if allowed && device {
                            expected.push(PlannedMethod::DeviceKey);
                        }
                        if let Some(id) = password {
                            expected.push(PlannedMethod::Password(id.into()));
                        }
                        assert_eq!(
                            planned_methods(allowed, agent, key, device, password),
                            expected
                        );
                    }
                }
            }
        }
    }
}

#[test]
fn resolve_agent_socket_honors_explicit_path_none_and_env_fallback() {
    use std::path::PathBuf;
    let env = Some(OsStr::new("/tmp/env.sock"));
    assert_eq!(
        resolve_agent_socket(Some("/tmp/1password.sock"), env),
        Some(PathBuf::from("/tmp/1password.sock"))
    );
    assert_eq!(resolve_agent_socket(Some("none"), env), None);
    assert_eq!(resolve_agent_socket(Some("NONE"), env), None);
    assert_eq!(
        resolve_agent_socket(Some("SSH_AUTH_SOCK"), env),
        Some(PathBuf::from("/tmp/env.sock"))
    );
    assert_eq!(
        resolve_agent_socket(None, env),
        Some(PathBuf::from("/tmp/env.sock"))
    );
    assert_eq!(resolve_agent_socket(Some("  "), Some(OsStr::new(""))), None);
}

// --- planned_methods (the auth chain's pure plan) ---

#[test]
fn plan_orders_none_agent_key() {
    let methods = planned_methods(
        true,
        Some(OsStr::new("/tmp/sock")),
        Some("key-1"),
        false,
        None,
    );
    assert_eq!(
        methods,
        vec![
            PlannedMethod::None,
            PlannedMethod::Agent,
            PlannedMethod::Key("key-1".into()),
        ]
    );
}

#[test]
fn plan_skips_agent_without_sock_and_key_without_config() {
    assert_eq!(
        planned_methods(true, None, None, false, None),
        vec![PlannedMethod::None]
    );
    // An empty SSH_AUTH_SOCK is as good as absent.
    assert_eq!(
        planned_methods(true, Some(OsStr::new("")), None, false, None),
        vec![PlannedMethod::None]
    );
    assert_eq!(
        planned_methods(true, None, Some("k"), false, None),
        vec![PlannedMethod::None, PlannedMethod::Key("k".into())]
    );
}

#[test]
fn plan_orders_device_key_before_password() {
    let methods = planned_methods(true, None, None, true, Some("pw-1"));
    assert_eq!(
        methods,
        vec![
            PlannedMethod::None,
            PlannedMethod::DeviceKey,
            PlannedMethod::Password("pw-1".into()),
        ]
    );
    // Device key without a password: no Password link.
    assert_eq!(
        planned_methods(true, None, None, true, None),
        vec![PlannedMethod::None, PlannedMethod::DeviceKey]
    );
    // Password without a device key still plans, always last.
    assert_eq!(
        planned_methods(true, None, Some("k"), false, Some("pw-1")),
        vec![
            PlannedMethod::None,
            PlannedMethod::Key("k".into()),
            PlannedMethod::Password("pw-1".into()),
        ]
    );
}

#[test]
fn password_debug_and_display_are_redacted() {
    let password = Password::new("hunter2".into());
    assert_eq!(format!("{password:?}"), "Password(***)");
    assert_eq!(format!("{password}"), "***");
}

// --- run_auth_chain with a scripted driver ---

struct FakeDriver {
    none_ok: bool,
    agent: (bool, usize),
    key_ok: bool,
    /// What the credentials give for the device key.
    device: Result<Option<CredentialKey>, CredentialError>,
    device_ok: bool,
    password_ok: bool,
    /// What the credentials give for the saved password.
    saved: Result<Option<Password>, CredentialError>,
    /// The password ids fetched, in order.
    fetched: Vec<String>,
    calls: Vec<&'static str>,
    /// The session ends during this call, as the handler records it.
    ends: Option<(&'static str, Arc<AuthBanners>, SessionEnd)>,
}

impl FakeDriver {
    fn call(&mut self, name: &'static str) {
        self.calls.push(name);
        if let Some((at, banners, end)) = &self.ends
            && *at == name
        {
            banners.session_ended(*end);
        }
    }
}

#[async_trait]
impl AuthDriver for FakeDriver {
    async fn try_none(&mut self) -> bool {
        self.call("none");
        self.none_ok
    }
    async fn try_agent(&mut self) -> (bool, usize) {
        self.call("agent");
        self.agent
    }
    fn key(&mut self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        if key_id == HOST_KEY_ID {
            return Ok(Some(CredentialKey {
                public_key: test_key(),
                holding: KeyHolding::Sealed,
            }));
        }
        assert_eq!(key_id, DEVICE_KEY_ID);
        self.device.clone()
    }
    async fn try_key(&mut self, key_id: &str, key: &CredentialKey) -> bool {
        assert_eq!(key.public_key, test_key());
        if key_id == HOST_KEY_ID {
            self.call("key");
            return self.key_ok;
        }
        assert_eq!(key_id, DEVICE_KEY_ID);
        self.call("devicekey");
        self.device_ok
    }
    fn password(&mut self, id: &str) -> Result<Option<Password>, CredentialError> {
        self.fetched.push(id.into());
        self.saved.clone()
    }
    async fn try_password(&mut self, password: &Password) -> bool {
        assert_eq!(password, &Password::new("hunter2".into()));
        self.call("password");
        self.password_ok
    }
}

/// The fake's own key for the host, as an SSH-key host names it.
const HOST_KEY_ID: &str = "key-1";

fn chain_input() -> Vec<PlannedMethod> {
    vec![
        PlannedMethod::None,
        PlannedMethod::Agent,
        PlannedMethod::Key(HOST_KEY_ID.into()),
    ]
}

fn banner(text: &str) -> AuthBanners {
    let banners = no_banner();
    banners.received(text);
    banners
}

fn fake(none_ok: bool, agent: (bool, usize), key_ok: bool) -> FakeDriver {
    FakeDriver {
        none_ok,
        agent,
        key_ok,
        device: Ok(Some(CredentialKey {
            public_key: test_key(),
            holding: KeyHolding::Held,
        })),
        device_ok: false,
        password_ok: false,
        saved: Ok(Some(Password::new("hunter2".into()))),
        fetched: Vec::new(),
        calls: Vec::new(),
        ends: None,
    }
}

#[tokio::test]
async fn a_session_lost_mid_chain_is_a_dead_connection_not_a_refusal() {
    // Once, a killed connection during the device key read as a
    // rejected key, so the tile never retried.
    let banners = Arc::new(no_banner());
    let mut d = FakeDriver {
        ends: Some(("devicekey", Arc::clone(&banners), SessionEnd::Lost)),
        ..fake(false, (false, 0), false)
    };
    let err = run_auth_chain(&mut d, &device_chain(), &banners)
        .await
        .unwrap_err();
    assert!(matches!(err, TransportError::ConnectionDead), "{err:?}");
    // Nothing more is tried on a dead session.
    assert_eq!(d.calls, ["none", "devicekey"]);
    // Lost under the last method too.
    let banners = Arc::new(no_banner());
    let mut d = FakeDriver {
        ends: Some(("password", Arc::clone(&banners), SessionEnd::Lost)),
        ..fake(false, (false, 0), false)
    };
    let err = run_auth_chain(&mut d, &device_chain(), &banners)
        .await
        .unwrap_err();
    assert!(matches!(err, TransportError::ConnectionDead), "{err:?}");
}

#[tokio::test]
async fn a_server_that_disconnects_mid_chain_still_refused_it() {
    // Too many failures, or no methods left: sshd sends DISCONNECT.
    // Retrying that would never succeed, so it stays AuthFailed.
    let banners = Arc::new(no_banner());
    let mut d = FakeDriver {
        ends: Some(("devicekey", Arc::clone(&banners), SessionEnd::ByServer)),
        ..fake(false, (false, 0), false)
    };
    let err = run_auth_chain(&mut d, &device_chain(), &banners)
        .await
        .unwrap_err();
    assert!(matches!(err, TransportError::AuthFailed { .. }), "{err:?}");
    // Nothing more is tried once the server has ended it.
    assert_eq!(d.calls, ["none", "devicekey"]);
    // The first record wins: the handler's drop after a DISCONNECT
    // doesn't turn it into a lost connection.
    banners.session_ended(SessionEnd::Lost);
    assert_eq!(banners.session_end(), Some(SessionEnd::ByServer));
}

#[tokio::test]
async fn a_session_lost_during_a_check_mode_hold_retries_and_prompts_again() {
    let banners = Arc::new(banner(CHECK_BANNER));
    let mut d = FakeDriver {
        ends: Some(("agent", Arc::clone(&banners), SessionEnd::Lost)),
        ..fake(false, (false, 1), false)
    };
    let err = run_auth_chain(&mut d, &chain_input(), &banners)
        .await
        .unwrap_err();
    assert!(matches!(err, TransportError::ConnectionDead), "{err:?}");
}

#[tokio::test]
async fn chain_short_circuits_at_none() {
    let mut d = fake(true, (true, 2), true);
    assert!(
        run_auth_chain(&mut d, &chain_input(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.calls, ["none"]);
}

#[tokio::test]
async fn chain_falls_through_in_order() {
    let mut d = fake(false, (true, 2), true);
    assert!(
        run_auth_chain(&mut d, &chain_input(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.calls, ["none", "agent"]);

    let mut d = fake(false, (false, 2), true);
    assert!(
        run_auth_chain(&mut d, &chain_input(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.calls, ["none", "agent", "key"]);
}

fn device_chain() -> Vec<PlannedMethod> {
    vec![
        PlannedMethod::None,
        PlannedMethod::DeviceKey,
        PlannedMethod::Password("pw-1".into()),
    ]
}

#[tokio::test]
async fn chain_device_key_success_skips_password() {
    let mut d = FakeDriver {
        device_ok: true,
        ..fake(false, (false, 0), false)
    };
    assert!(
        run_auth_chain(&mut d, &device_chain(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.calls, ["none", "devicekey"]);
}

#[tokio::test]
async fn chain_password_is_last_resort() {
    let mut d = FakeDriver {
        password_ok: true,
        ..fake(false, (false, 0), false)
    };
    assert!(
        run_auth_chain(&mut d, &device_chain(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.calls, ["none", "devicekey", "password"]);
}

#[tokio::test]
async fn chain_exhaustion_lists_device_key_and_password() {
    let mut d = fake(false, (false, 0), false);
    let err = run_auth_chain(&mut d, &device_chain(), &no_banner())
        .await
        .unwrap_err();
    match err {
        TransportError::AuthFailed { methods_tried, .. } => {
            assert_eq!(
                methods_tried,
                vec![
                    AuthMethod::None,
                    AuthMethod::DeviceKey,
                    AuthMethod::Password,
                ]
            );
        }
        other => panic!("expected AuthFailed, got {other:?}"),
    }
    // The error text names the methods but never the secret.
    let mut d = fake(false, (false, 0), false);
    let msg = run_auth_chain(&mut d, &device_chain(), &no_banner())
        .await
        .unwrap_err()
        .to_string();
    assert!(msg.contains("device key, password"), "{msg}");
    assert!(!msg.contains("hunter2"), "{msg}");
}

#[tokio::test]
async fn a_missing_or_unreadable_device_key_is_skipped_untried() {
    for device in [
        Ok(None),
        Err(CredentialError::Lost),
        Err(CredentialError::Busy),
    ] {
        let mut d = FakeDriver {
            device,
            password_ok: true,
            ..fake(false, (false, 0), false)
        };
        assert!(
            run_auth_chain(&mut d, &device_chain(), &no_banner())
                .await
                .is_ok()
        );
        assert_eq!(d.calls, ["none", "password"]);
        let mut d = FakeDriver {
            device: d.device,
            ..fake(false, (false, 0), false)
        };
        match run_auth_chain(&mut d, &device_chain(), &no_banner()).await {
            Err(TransportError::AuthFailed { methods_tried, .. }) => {
                assert_eq!(methods_tried, [AuthMethod::None, AuthMethod::Password])
            }
            other => panic!("expected AuthFailed, got {other:?}"),
        }
    }
}

#[tokio::test]
async fn the_password_is_fetched_only_when_the_chain_reaches_it() {
    // An installed device key retires the password: it isn't even read.
    let mut d = FakeDriver {
        device_ok: true,
        ..fake(false, (false, 0), false)
    };
    assert!(
        run_auth_chain(&mut d, &device_chain(), &no_banner())
            .await
            .is_ok()
    );
    assert!(d.fetched.is_empty(), "{:?}", d.fetched);
    // Reached, it's fetched once, by its id.
    let mut d = FakeDriver {
        password_ok: true,
        ..fake(false, (false, 0), false)
    };
    assert!(
        run_auth_chain(&mut d, &device_chain(), &no_banner())
            .await
            .is_ok()
    );
    assert_eq!(d.fetched, ["pw-1"]);
}

#[tokio::test]
async fn an_unsaved_password_is_skipped_untried() {
    let mut d = FakeDriver {
        saved: Ok(None),
        ..fake(false, (false, 0), false)
    };
    let err = run_auth_chain(&mut d, &device_chain(), &no_banner())
        .await
        .unwrap_err();
    match err {
        TransportError::AuthFailed { methods_tried, .. } => assert_eq!(
            methods_tried,
            vec![AuthMethod::None, AuthMethod::DeviceKey,]
        ),
        other => panic!("expected AuthFailed, got {other:?}"),
    }
    assert_eq!(d.calls, ["none", "devicekey"]);
}

#[tokio::test]
async fn an_unreadable_password_stops_the_chain_typed() {
    for (error, words) in [
        (CredentialError::Lost, "clear and replace it"),
        (CredentialError::Busy, "busy"),
    ] {
        let mut d = FakeDriver {
            saved: Err(error),
            ..fake(false, (false, 0), false)
        };
        let err = run_auth_chain(&mut d, &device_chain(), &no_banner())
            .await
            .unwrap_err();
        let msg = err.to_string();
        match err {
            TransportError::CredentialUnavailable {
                method: AuthMethod::Password,
                error: got,
            } => assert_eq!(got, error),
            other => panic!("expected CredentialUnavailable, got {other:?}"),
        }
        assert!(
            msg.contains("saved password") && msg.contains(words),
            "{msg}"
        );
        assert_eq!(d.calls, ["none", "devicekey"]);
    }
}

#[tokio::test]
async fn chain_exhaustion_lists_methods_tried() {
    let mut d = fake(false, (false, 3), false);
    let err = run_auth_chain(&mut d, &chain_input(), &no_banner())
        .await
        .unwrap_err();
    match err {
        TransportError::AuthFailed {
            methods_tried,
            banner,
        } => {
            assert_eq!(
                methods_tried,
                vec![
                    AuthMethod::None,
                    AuthMethod::Agent { identities: 3 },
                    AuthMethod::Key,
                ]
            );
            assert_eq!(banner, None);
        }
        other => panic!("expected AuthFailed, got {other:?}"),
    }
    // The readability bar of `docs/security/host-keys-and-auth.md`,
    // "Authentication chain": the message writes itself.
    let mut d = fake(false, (false, 3), false);
    let msg = run_auth_chain(&mut d, &chain_input(), &no_banner())
        .await
        .unwrap_err()
        .to_string();
    assert!(
        msg.contains("none, agent (3 identities), imported key"),
        "{msg}"
    );
}

#[tokio::test]
async fn reauth_banner_yields_check_reauth() {
    let banner = banner(CHECK_BANNER);
    let mut d = fake(false, (false, 0), false);
    let err = run_auth_chain(&mut d, &chain_input(), &banner)
        .await
        .unwrap_err();
    match err {
        TransportError::CheckReauth { url } => {
            assert_eq!(url, "https://login.tailscale.com/a/abc123def");
        }
        other => panic!("expected CheckReauth, got {other:?}"),
    }
}

#[tokio::test]
async fn non_reauth_banner_stays_auth_failed() {
    let banner = banner("see https://example.com for help");
    let mut d = fake(false, (false, 0), false);
    match run_auth_chain(&mut d, &chain_input(), &banner)
        .await
        .unwrap_err()
    {
        TransportError::AuthFailed { banner, .. } => {
            assert_eq!(banner.as_deref(), Some("see https://example.com for help"));
        }
        other => panic!("expected AuthFailed, got {other:?}"),
    }
}

#[test]
fn local_private_key_signing_rejects_every_rsa_variant() {
    use russh::keys::Algorithm;
    assert!(local_signing_algorithm_allowed(Algorithm::Ed25519));
    for hash in [None, Some(HashAlg::Sha256), Some(HashAlg::Sha512)] {
        assert!(!local_signing_algorithm_allowed(Algorithm::Rsa { hash }));
    }
}
