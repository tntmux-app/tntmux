//! Contracts that a transport can use without an SSH backend.

use std::error::Error;
use std::future::{pending, poll_fn, ready};
use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::task::{Context, Poll};
use std::time::Duration;

use tntmux_core::transport::{ExecStream, TransportError};
use tokio::io::{AsyncReadExt, AsyncWrite, AsyncWriteExt, duplex, empty, sink, split};

#[tokio::test]
async fn custom_stream_delivers_stdio_eof_and_exit_result() {
    let (stdin, mut input) = duplex(16);
    let (mut output, stdout) = duplex(16);
    let (mut errors, stderr) = duplex(16);
    let mut stream = ExecStream::new(
        Box::new(stdin),
        Box::new(stdout),
        Box::new(stderr),
        async move {
            let mut payload = Vec::new();
            input.read_to_end(&mut payload).await?;
            assert_eq!(payload, b"command");
            Ok(Some(7))
        },
    );

    stream.stdin().write_all(b"command").await.unwrap();
    output.write_all(b"output").await.unwrap();
    errors.write_all(b"error").await.unwrap();
    drop((output, errors));

    let mut stdout = Vec::new();
    let mut stderr = Vec::new();
    stream.stdout.read_to_end(&mut stdout).await.unwrap();
    stream.stderr.read_to_end(&mut stderr).await.unwrap();
    assert_eq!(stdout, b"output");
    assert_eq!(stderr, b"error");
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), stream.wait())
            .await
            .expect("stdin EOF must release the exit future")
            .unwrap(),
        Some(7)
    );

    let stream = ExecStream::new(
        Box::new(sink()),
        Box::new(empty()),
        Box::new(empty()),
        ready(Err(io::Error::from(io::ErrorKind::BrokenPipe))),
    );
    assert_eq!(
        stream.wait().await.unwrap_err().kind(),
        io::ErrorKind::BrokenPipe
    );
}

#[tokio::test(start_paused = true)]
async fn split_writer_is_shut_down_once_while_stdout_remains_alive() {
    let (client, mut remote) = duplex(16);
    let (stdout, stdin) = split(client);
    let mut stream = ExecStream::new(
        Box::new(stdin),
        Box::new(stdout),
        Box::new(empty()),
        async move {
            let mut input = Vec::new();
            remote.read_to_end(&mut input).await?;
            assert_eq!(input, b"command");
            Ok(Some(0))
        },
    )
    .with_stdin_shutdown();

    stream.stdin().write_all(b"command").await.unwrap();
    stream.close_stdin();
    stream.close_stdin();
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), stream.wait())
            .await
            .expect("shutdown must send EOF with the read half still open")
            .unwrap(),
        Some(0)
    );
}

struct DropSignal(Arc<AtomicBool>);

impl Drop for DropSignal {
    fn drop(&mut self) {
        self.0.store(true, Ordering::SeqCst);
    }
}

#[tokio::test]
async fn abandoning_a_custom_stream_drops_its_exit_future() {
    for poll_wait in [false, true] {
        let dropped = Arc::new(AtomicBool::new(false));
        let guard = DropSignal(Arc::clone(&dropped));
        let stream = ExecStream::new(
            Box::new(sink()),
            Box::new(empty()),
            Box::new(empty()),
            async move {
                let _guard = guard;
                pending().await
            },
        );

        if poll_wait {
            let mut wait = Box::pin(stream.wait());
            poll_fn(|cx| {
                assert!(wait.as_mut().poll(cx).is_pending());
                Poll::Ready(())
            })
            .await;
            assert!(!dropped.load(Ordering::SeqCst));
            drop(wait);
        } else {
            drop(stream);
        }
        assert!(dropped.load(Ordering::SeqCst));
    }
}

struct PendingShutdown {
    started: Option<tokio::sync::oneshot::Sender<()>>,
    _dropped: tokio::sync::oneshot::Sender<()>,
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
            started.send(()).unwrap();
        }
        Poll::Pending
    }
}

#[tokio::test(start_paused = true)]
async fn abandoning_a_wait_cancels_the_custom_stdin_shutdown() {
    let (started, shutdown_started) = tokio::sync::oneshot::channel();
    let (dropped, writer_dropped) = tokio::sync::oneshot::channel();
    let stream = ExecStream::new(
        Box::new(PendingShutdown {
            started: Some(started),
            _dropped: dropped,
        }),
        Box::new(empty()),
        Box::new(empty()),
        pending(),
    )
    .with_stdin_shutdown();
    let mut wait = Box::pin(stream.wait());
    tokio::time::timeout(Duration::from_secs(1), async {
        tokio::select! {
            () = async { shutdown_started.await.unwrap() } => {}
            status = wait.as_mut() => panic!("wait unexpectedly ended: {status:?}"),
        }
    })
    .await
    .unwrap();
    drop(wait);
    assert!(
        tokio::time::timeout(Duration::from_secs(1), writer_dropped)
            .await
            .expect("the shutdown task must release the writer")
            .is_err()
    );
}

#[test]
fn backend_failure_retains_the_typed_source() {
    let error = TransportError::Backend(Box::new(io::Error::other("backend detail")));
    let source = error.source().unwrap().downcast_ref::<io::Error>().unwrap();
    assert_eq!(source.to_string(), "backend detail");
    assert_eq!(error.to_string(), "transport backend error: backend detail");
}
