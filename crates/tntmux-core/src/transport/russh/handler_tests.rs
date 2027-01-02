use std::sync::Arc;

use russh::keys::PublicKeyOrCertificate;
use tokio::sync::watch;

use super::fixtures_tests::{
    FixedVerifier, energy_connection, no_banner, test_key, unknown_outcome,
};
use super::handler::{ClientHandler, SessionEnd, disconnect_cause, session_end};
use super::handshake::HandshakeClock;
use super::heartbeat::ActivityDemand;
use crate::energy::EndCause;
use crate::hostkey::{HostKeyError, VerifyOutcome};
use crate::transport::TransportError;

fn handler_with(outcome: Result<VerifyOutcome, HostKeyError>) -> ClientHandler {
    ClientHandler {
        host: "example".into(),
        port: 22,
        verifier: Arc::new(FixedVerifier(outcome)),
        banners: Arc::new(no_banner()),
        closed: watch::channel(false).0,
        activity: Arc::new(ActivityDemand::new()),
        clock: HandshakeClock::new(),
    }
}

#[tokio::test]
async fn trusted_accepts() {
    let mut h = handler_with(Ok(VerifyOutcome::Trusted));
    assert!(
        russh::client::Handler::check_server_key(&mut h, &test_key().into())
            .await
            .unwrap()
    );
}

#[tokio::test]
async fn host_certificate_is_rejected_even_if_plain_key_verifier_trusts_it() {
    use ssh_key::certificate::{Builder, CertType};
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    let ca = ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[7; 32])),
        "test CA",
    )
    .unwrap();
    let mut builder =
        Builder::new(vec![0; 16], test_key().key_data().clone(), 0, u64::MAX).unwrap();
    builder.cert_type(CertType::Host).unwrap();
    builder.valid_principal("example").unwrap();
    let certificate = PublicKeyOrCertificate::Certificate(builder.sign(&ca).unwrap());
    let mut h = handler_with(Ok(VerifyOutcome::Trusted));
    assert!(matches!(
        russh::client::Handler::check_server_key(&mut h, &certificate).await,
        Err(TransportError::HostKeySource(_))
    ));
}

#[tokio::test]
async fn unknown_is_typed_error_not_rejection() {
    let mut h = handler_with(Ok(unknown_outcome()));
    match russh::client::Handler::check_server_key(&mut h, &test_key().into()).await {
        Err(TransportError::HostKeyUnknown { first_contact }) => {
            assert_eq!(first_contact.host, "example");
        }
        other => panic!("expected HostKeyUnknown, got {other:?}"),
    }
}

#[tokio::test]
async fn mismatch_and_revoked_are_terminal_typed() {
    let mut h = handler_with(Ok(VerifyOutcome::Mismatch {
        expected: vec!["SHA256:a".into()],
        got: "SHA256:b".into(),
        source: crate::hostkey::TrustSource::Tailnet,
    }));
    assert!(matches!(
        russh::client::Handler::check_server_key(&mut h, &test_key().into()).await,
        Err(TransportError::HostKeyMismatch {
            source: crate::hostkey::TrustSource::Tailnet,
            ..
        })
    ));
    let mut h = handler_with(Ok(VerifyOutcome::Revoked {
        source: crate::hostkey::TrustSource::KnownHosts,
    }));
    assert!(matches!(
        russh::client::Handler::check_server_key(&mut h, &test_key().into()).await,
        Err(TransportError::HostKeyRevoked {
            source: crate::hostkey::TrustSource::KnownHosts,
            ..
        })
    ));
}

#[tokio::test]
async fn verifier_error_fails_closed() {
    let mut h = handler_with(Err(HostKeyError::Source("no tailscale binary".into())));
    assert!(matches!(
        russh::client::Handler::check_server_key(&mut h, &test_key().into()).await,
        Err(TransportError::HostKeySource(_))
    ));
}

#[tokio::test]
async fn handler_records_ssh_events_and_keeps_default_disconnect_results() {
    use russh::client::{DisconnectReason, Handler, RemoteDisconnectInfo};
    let io_reset = || std::io::Error::from(std::io::ErrorKind::ConnectionReset);
    for (reason, cause, detail) in [
        (
            DisconnectReason::ReceivedDisconnect(RemoteDisconnectInfo {
                reason_code: russh::Disconnect::ByApplication,
                message: "bye".into(),
                lang_tag: String::new(),
            }),
            EndCause::RemoteDisconnect,
            "ByApplication",
        ),
        (
            DisconnectReason::Error(TransportError::from(russh::Error::Disconnect)),
            EndCause::LocalClose,
            "session",
        ),
        (
            DisconnectReason::Error(TransportError::from(russh::Error::IO(
                std::io::Error::from(std::io::ErrorKind::UnexpectedEof),
            ))),
            EndCause::RemoteEof,
            "",
        ),
        (
            DisconnectReason::Error(TransportError::from(russh::Error::IO(io_reset()))),
            EndCause::ReadError,
            "ConnectionReset",
        ),
        (
            DisconnectReason::Error(TransportError::NoUser),
            EndCause::Unknown,
            "session",
        ),
    ] {
        assert_eq!(disconnect_cause(&reason), (cause, detail.to_string()));
    }

    let (energy, stats) = energy_connection();
    let mut handler = handler_with(Ok(VerifyOutcome::Trusted));
    handler.activity = Arc::new(ActivityDemand::with_stats(stats));
    let received = handler
        .disconnected(DisconnectReason::ReceivedDisconnect(RemoteDisconnectInfo {
            reason_code: russh::Disconnect::ByApplication,
            message: String::new(),
            lang_tag: String::new(),
        }))
        .await;
    assert!(received.is_ok());
    let banners = Arc::clone(&handler.banners);
    drop(handler);
    // A DISCONNECT is the server's end; its drop keeps that.
    assert_eq!(banners.session_end(), Some(SessionEnd::ByServer));
    let snapshot = energy.snapshot(b"s");
    assert_eq!(snapshot.ends.len(), 1, "the drop fallback never overrides");
    assert_eq!(snapshot.ends[0].cause, "remote-disconnect");

    let (energy, stats) = energy_connection();
    let mut handler = handler_with(Ok(VerifyOutcome::Trusted));
    handler.activity = Arc::new(ActivityDemand::with_stats(stats));
    let failed = handler
        .disconnected(DisconnectReason::Error(TransportError::NoUser))
        .await;
    assert!(matches!(failed, Err(TransportError::NoUser)));
    assert_eq!(handler.banners.session_end(), Some(SessionEnd::Lost));
    let (energy2, stats2) = energy_connection();
    let mut silent = handler_with(Ok(VerifyOutcome::Trusted));
    silent.activity = Arc::new(ActivityDemand::with_stats(stats2));
    let silent_banners = Arc::clone(&silent.banners);
    drop(silent);
    // A session that ends with neither is a lost connection.
    assert_eq!(silent_banners.session_end(), Some(SessionEnd::Lost));
    // A failure reply listing no method left is the server's refusal.
    assert_eq!(
        session_end(&DisconnectReason::Error(TransportError::from(
            russh::Error::NoAuthMethod
        ))),
        SessionEnd::ByServer
    );
    assert_eq!(
        session_end(&DisconnectReason::Error(TransportError::from(
            russh::Error::IO(io_reset())
        ))),
        SessionEnd::Lost
    );
    assert_eq!(energy.snapshot(b"s").ends[0].cause, "unknown");
    assert_eq!(energy2.snapshot(b"s").ends[0].cause, "unknown");
    assert_eq!(energy2.snapshot(b"s").ends[0].detail, "");
}
