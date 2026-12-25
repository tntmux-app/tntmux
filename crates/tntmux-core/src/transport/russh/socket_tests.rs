use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncWriteExt, duplex};

use super::fixtures_tests::energy_connection;
use super::handshake::{CountingStream, HandshakeClock, connect_socket};
use crate::energy::{EndCause, ProbeKind};

#[tokio::test]
async fn heartbeat_socket_shutdown_closes_both_live_descriptors() {
    use tokio::io::AsyncReadExt;
    // An in-process TCP fixture, not an SSH/docker/live-host test.
    for explicit_close in [true, false] {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (mut socket, shutdown) =
            connect_socket("127.0.0.1", listener.local_addr().unwrap().port())
                .await
                .unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        peer.write_all(b"live").await.unwrap();
        let mut buf = [0; 4];
        socket.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"live");
        let _retained_guard = if explicit_close {
            shutdown.close();
            Some(shutdown)
        } else {
            drop(shutdown);
            None
        };
        let read = tokio::time::timeout(Duration::from_secs(1), peer.read(&mut buf))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(
            read, 0,
            "shutdown and final guard drop both close the physical socket"
        );
        assert_eq!(socket.read(&mut buf).await.unwrap(), 0);
    }
}

#[tokio::test]
async fn counting_stream_attributes_wire_bytes_to_the_dormant_state() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (energy, stats) = energy_connection();
    let (inner, mut peer) = duplex(64);
    let vectored = tokio::io::AsyncWrite::is_write_vectored(&inner);
    let mut counted = CountingStream {
        inner,
        stats: Arc::clone(&stats),
        clock: HandshakeClock::new(),
    };
    peer.write_all(b"hello").await.unwrap();
    let mut buf = [0u8; 16];
    assert_eq!(counted.read(&mut buf).await.unwrap(), 5);
    stats.set_dormant(false);
    counted.write_all(b"abc").await.unwrap();
    counted.flush().await.unwrap();
    assert_eq!(tokio::io::AsyncWrite::is_write_vectored(&counted), vectored);
    let wrote = counted
        .write_vectored(&[std::io::IoSlice::new(b"de")])
        .await
        .unwrap();
    assert_eq!(wrote, 2);
    peer.write_all(b"xy").await.unwrap();
    assert_eq!(counted.read(&mut buf).await.unwrap(), 2);
    counted.shutdown().await.unwrap();
    // The peer going away is the first recorded end.
    drop(peer);
    assert_eq!(counted.read(&mut buf).await.unwrap(), 0);
    stats.end(EndCause::LocalClose, String::new());
    let snapshot = energy.snapshot(b"s");
    assert_eq!(snapshot.ends.len(), 1);
    assert_eq!(snapshot.ends[0].cause, "remote-eof");
    let wire = &energy.snapshot(b"s").hosts[0].wire;
    assert_eq!((wire.in_dormant, wire.reads_dormant), (5, 1));
    assert_eq!(
        (wire.in_active, wire.reads_active, wire.out_active),
        (2, 1, 5)
    );
    assert_eq!(wire.out_dormant, 0);
}

#[tokio::test]
async fn counting_stream_records_a_reset_seen_on_write() {
    use tokio::io::AsyncWriteExt;
    struct Broken;
    impl tokio::io::AsyncWrite for Broken {
        fn poll_write(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
            _data: &[u8],
        ) -> std::task::Poll<std::io::Result<usize>> {
            std::task::Poll::Ready(Err(std::io::ErrorKind::BrokenPipe.into()))
        }
        fn poll_flush(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            std::task::Poll::Ready(Err(std::io::ErrorKind::ConnectionReset.into()))
        }
        fn poll_shutdown(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            std::task::Poll::Ready(Ok(()))
        }
    }
    let (energy, stats) = energy_connection();
    let mut counted = CountingStream {
        inner: Broken,
        stats: Arc::clone(&stats),
        clock: HandshakeClock::new(),
    };
    assert!(counted.flush().await.is_err());
    assert!(counted.write_all(b"x").await.is_err());
    let ends = energy.snapshot(b"s").ends;
    assert_eq!(ends.len(), 1);
    assert_eq!(
        (ends[0].cause, ends[0].detail.as_str()),
        ("write-error", "ConnectionReset")
    );
}

#[tokio::test]
async fn counting_stream_records_a_read_error_as_the_end_and_resets_after_resume() {
    use tokio::io::AsyncReadExt;
    struct Reset;
    impl tokio::io::AsyncRead for Reset {
        fn poll_read(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
            _buf: &mut tokio::io::ReadBuf<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            std::task::Poll::Ready(Err(std::io::ErrorKind::ConnectionReset.into()))
        }
    }
    let (energy, stats) = energy_connection();
    // Dormant, then found dead right after the app returned.
    stats.set_dormant(false);
    let mut counted = CountingStream {
        inner: Reset,
        stats: Arc::clone(&stats),
        clock: HandshakeClock::new(),
    };
    let mut buf = [0u8; 4];
    assert!(counted.read(&mut buf).await.is_err());
    stats.probe_interrupted(ProbeKind::Resume);
    let snapshot = energy.snapshot(b"s");
    let end = &snapshot.ends[0];
    assert_eq!(
        (end.cause, end.detail.as_str(), end.dormant),
        ("read-error", "ConnectionReset", false)
    );
    assert!(end.resumed_ms.is_some());
    assert_eq!(
        snapshot.hosts[0].probes.resume_errors, 1,
        "the interrupted resume check failed"
    );
}
