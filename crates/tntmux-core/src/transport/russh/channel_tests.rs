use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;

use russh::ChannelMsg;
use tokio::io::AsyncWrite;
use tokio::sync::oneshot;

use super::RusshTransport;
use super::channel::{ExecAccumulator, Feed, STREAM_BUF, classify_dead};
use super::fixtures_tests::{FixedVerifier, local_host, serve_once};
use super::russh_error;
use crate::hostkey::VerifyOutcome;
use crate::transport::{ExecStream, StreamCancel, Transport, TransportError};

#[test]
fn classify_dead_maps_only_when_the_session_is_gone() {
    let original = TransportError::from(russh::Error::SendError);
    assert!(matches!(
        classify_dead(true, original),
        TransportError::ConnectionDead
    ));
    let original = TransportError::from(russh::Error::RequestDenied);
    assert!(matches!(
        russh_error(&classify_dead(false, original)),
        Some(russh::Error::RequestDenied)
    ));
}

#[test]
fn connection_dead_display_points_at_reconnect() {
    let msg = TransportError::ConnectionDead.to_string();
    assert!(msg.contains("new connection"), "{msg}");
}

// --- ExecAccumulator (the exec driver state machine) ---

fn data(payload: &'static [u8]) -> ChannelMsg {
    // `.into()` infers the field's `Bytes` type, so tests need no
    // direct `bytes` dependency.
    ChannelMsg::Data {
        data: payload.into(),
    }
}

#[test]
fn accumulator_collects_output_and_status_before_close() {
    let mut acc = ExecAccumulator::default();
    assert!(matches!(acc.feed(data(b"part")), Feed::Continue));
    assert!(matches!(
        acc.feed(ChannelMsg::ExitStatus { exit_status: 3 }),
        Feed::Continue
    ));
    assert!(matches!(acc.feed(ChannelMsg::Close), Feed::Stop));
    let out = acc.finish(true).expect("finished");
    assert_eq!(out.stdout, b"part");
    assert_eq!(out.exit_code, Some(3));
}

#[test]
fn accumulator_rejects_mid_stream() {
    let mut acc = ExecAccumulator::default();
    assert!(matches!(acc.feed(ChannelMsg::Failure), Feed::Rejected));
}

#[test]
fn accumulator_partial_output_plus_dead_session_is_connection_dead() {
    // THE dead-session classification (deterministic):
    // consumed output followed by a session death (channel ends
    // without Close) is never a bogus partial `Ok`.
    let mut acc = ExecAccumulator::default();
    assert!(matches!(acc.feed(data(b"part")), Feed::Continue));
    match acc.finish(true) {
        Err(TransportError::ConnectionDead) => {}
        other => panic!("expected ConnectionDead, got {other:?}"),
    }
}

#[test]
fn accumulator_signal_death_via_close_is_not_connection_dead() {
    // A command killed by a signal reports `exit_code: None`
    // through a CLEAN channel close, which is a legitimate `Ok`, even if
    // the session happens to be gone by `finish`.
    let mut acc = ExecAccumulator::default();
    assert!(matches!(
        acc.feed(ChannelMsg::ExitSignal {
            signal_name: russh::Sig::KILL,
            core_dumped: false,
            error_message: String::new(),
            lang_tag: String::new(),
        }),
        Feed::Continue
    ));
    assert!(matches!(acc.feed(ChannelMsg::Close), Feed::Stop));
    let out = acc.finish(true).expect("signal death is a legit Ok");
    assert_eq!(out.exit_code, None);
}

#[test]
fn accumulator_no_close_live_session_keeps_partial_output() {
    // Channel ended without Close but the session is ALIVE
    // (shouldn't happen; if it does, the original partial-output
    // behavior is preserved: only a dead session reclassifies).
    let mut acc = ExecAccumulator::default();
    assert!(matches!(acc.feed(data(b"part")), Feed::Continue));
    let out = acc.finish(false).expect("live session keeps partial");
    assert_eq!(out.stdout, b"part");
    assert_eq!(out.exit_code, None);
}

// --- The stream's tasks ---

/// A writer whose shutdown starts and never finishes. Its drop closes `_dropped`.
struct PendingShutdown {
    started: Option<oneshot::Sender<()>>,
    _dropped: oneshot::Sender<()>,
}

impl AsyncWrite for PendingShutdown {
    fn poll_write(
        self: Pin<&mut Self>,
        _cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        Poll::Ready(Ok(bytes.len()))
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if let Some(started) = self.started.take() {
            let _ = started.send(());
        }
        Poll::Pending
    }
}

#[tokio::test]
async fn dropping_a_channel_stream_ends_its_stdin_shutdown() {
    let (started, shutdown_started) = oneshot::channel();
    let (dropped, writer_dropped) = oneshot::channel();
    let (_exit, exit) = oneshot::channel();
    let mut stream = ExecStream::from_channel(
        Box::new(PendingShutdown {
            started: Some(started),
            _dropped: dropped,
        }),
        Box::new(tokio::io::empty()),
        Box::new(tokio::io::empty()),
        exit,
        StreamCancel::new(),
    );
    stream.close_stdin();
    tokio::time::timeout(Duration::from_secs(1), shutdown_started)
        .await
        .expect("closing stdin starts its shutdown")
        .unwrap();
    drop(stream);
    assert!(
        tokio::time::timeout(Duration::from_secs(1), writer_dropped)
            .await
            .expect("the stream's drop must end its stdin shutdown")
            .is_err()
    );
}

/// A server whose first exec answers with one byte more stdout than a stream's stdout half holds, and then goes
/// quiet. Every later exec exits 0 at once.
#[derive(Default)]
struct Flood {
    execs: usize,
    channels: Vec<russh::Channel<russh::server::Msg>>,
}

impl russh::server::Handler for Flood {
    type Error = russh::Error;

    async fn auth_none(&mut self, _user: &str) -> Result<russh::server::Auth, Self::Error> {
        Ok(russh::server::Auth::Accept)
    }

    async fn channel_open_session(
        &mut self,
        channel: russh::Channel<russh::server::Msg>,
        reply: russh::server::ChannelOpenHandle,
        _session: &mut russh::server::Session,
    ) -> Result<(), Self::Error> {
        self.channels.push(channel);
        reply.accept().await;
        Ok(())
    }

    async fn exec_request(
        &mut self,
        channel: russh::ChannelId,
        _command: &[u8],
        session: &mut russh::server::Session,
    ) -> Result<(), Self::Error> {
        session.channel_success(channel)?;
        self.execs += 1;
        if self.execs == 1 {
            session.data(channel, vec![b'x'; STREAM_BUF + 1])?;
        } else {
            session.exit_status_request(channel, 0)?;
            session.eof(channel)?;
            session.close(channel)?;
        }
        Ok(())
    }
}

#[tokio::test]
async fn a_pump_that_the_connection_aborts_before_it_runs_still_reports() {
    let (port, _server) = serve_once(Flood::default()).await;
    let transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))));
    let connection = transport.connect(&local_host(port)).await.unwrap();
    // Nothing yields between the pump's spawn and the drop, so the pump never runs.
    let stream = connection.open_stream(&["flood".into()]).await.unwrap();
    drop(connection);
    let status = tokio::time::timeout(Duration::from_secs(2), stream.wait())
        .await
        .expect("dropping the connection must end its pumps");
    assert_eq!(status.unwrap(), None, "the session ended before any status");
}

#[tokio::test]
async fn dropping_the_connection_ends_a_pump_stalled_on_its_consumer() {
    let (port, _server) = serve_once(Flood::default()).await;
    let transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))));
    let connection = transport.connect(&local_host(port)).await.unwrap();
    let stream = connection.open_stream(&["flood".into()]).await.unwrap();
    // The server sent the flood before it answers this exec, so by its end the pump holds the byte that the unread
    // stdout half has no room for.
    assert!(connection.exec(&["true".into()]).await.unwrap().success());
    drop(connection);
    let status = tokio::time::timeout(Duration::from_secs(2), stream.wait())
        .await
        .expect("dropping the connection must end its pumps, a stalled one included");
    assert_eq!(status.unwrap(), None, "the session ended before any status");
}
