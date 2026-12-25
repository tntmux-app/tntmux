use std::collections::VecDeque;
use std::io;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use tntmux_core::transport::{Connection, ExecOutput, ExecStream, Host, Transport, TransportError};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncWriteExt, BufReader, duplex, empty};
use tokio::sync::oneshot;
use tokio::task::JoinHandle;
use tokio::time::timeout;

const PIPE_BYTES: usize = 4096;
const FINISH_TIMEOUT: Duration = Duration::from_secs(2);

/// One command or channel open expected on a connection, in call order.
pub enum Call {
    Exec {
        argv: Vec<String>,
        result: Result<ExecOutput, TransportError>,
    },
    PendingExec {
        argv: Vec<String>,
        reached: oneshot::Sender<()>,
        cancelled: oneshot::Sender<()>,
    },
    Open {
        argv: Vec<String>,
        steps: Vec<Step>,
        status: Option<i32>,
    },
}

impl Call {
    /// One successful command with the supplied stdout.
    pub fn output(argv: Vec<String>, stdout: impl Into<Vec<u8>>) -> Self {
        Self::Exec {
            argv,
            result: Ok(ExecOutput {
                exit_code: Some(0),
                stdout: stdout.into(),
                stderr: Vec::new(),
            }),
        }
    }

    /// A command that cannot complete, plus receivers that report its entry and its cancellation.
    pub fn pending_exec(argv: Vec<String>) -> (Self, oneshot::Receiver<()>, oneshot::Receiver<()>) {
        let (reached, entered) = oneshot::channel();
        let (cancelled, stopped) = oneshot::channel();
        (
            Self::PendingExec {
                argv,
                reached,
                cancelled,
            },
            entered,
            stopped,
        )
    }

    fn argv(&self) -> &[String] {
        match self {
            Self::Exec { argv, .. } | Self::PendingExec { argv, .. } | Self::Open { argv, .. } => {
                argv
            }
        }
    }
}

/// A connection attempt with an exact expected host.
pub struct Connect {
    pub host: Host,
    pub result: Result<Vec<Call>, TransportError>,
}

/// Commands and server actions for one control stream. Exhausting the script
/// closes stdout and reports the supplied exit status.
pub enum Step {
    /// Read one command line and match it byte for byte, excluding its newline.
    Expect(String),
    /// Read one command line and match its prefix.
    ExpectPrefix(String),
    /// Write raw bytes to stdout, including replies and asynchronous notifications.
    Send(Vec<u8>),
    /// Wait until the test releases this point in the script.
    Pause(Pause),
    /// Wait for the client to close stdin, rejecting extra command lines.
    Eof,
}

/// The script end of a rendezvous.
pub struct Pause {
    reached: oneshot::Sender<()>,
    resume: oneshot::Receiver<()>,
}

/// The test end of a rendezvous.
pub struct Gate {
    reached: oneshot::Receiver<()>,
    resume: oneshot::Sender<()>,
}

pub fn gate() -> (Pause, Gate) {
    let (signal, reached) = oneshot::channel();
    let (resume, released) = oneshot::channel();
    (
        Pause {
            reached: signal,
            resume: released,
        },
        Gate { reached, resume },
    )
}

impl Gate {
    /// Wait for the script to reach this point before allowing it to proceed.
    pub async fn reached(&mut self) {
        timeout(FINISH_TIMEOUT, &mut self.reached)
            .await
            .expect("script did not reach its gate")
            .expect("script ended before reaching its gate");
    }

    /// Release the script.
    pub fn release(self) {
        self.resume.send(()).expect("script dropped its gate");
    }
}

/// A transport with ordered connection attempts and independently scripted connections.
pub struct ScriptedTransport {
    attempts: Mutex<VecDeque<Connect>>,
    connected: Mutex<Vec<Arc<ScriptedConnection>>>,
}

impl ScriptedTransport {
    pub fn new(attempts: Vec<Connect>) -> Arc<Self> {
        Arc::new(Self {
            attempts: Mutex::new(attempts.into()),
            connected: Mutex::new(Vec::new()),
        })
    }

    /// Call after closing the client. This surfaces unused steps and failures
    /// in server tasks, including scripts that stall after the test assertions.
    /// A peer checks its remaining steps even when the client drops its stream.
    /// Dropping the transport aborts outstanding peer tasks.
    pub async fn finish(&self) {
        let remaining = self.attempts.lock().unwrap().len();
        assert_eq!(remaining, 0, "unconsumed connection attempts");
        let connections = self.connected.lock().unwrap().clone();
        for connection in connections {
            {
                let calls = connection.calls.lock().unwrap();
                assert!(
                    calls.is_empty(),
                    "unconsumed calls for {}: {:?}",
                    connection.host,
                    calls.iter().map(Call::argv).collect::<Vec<_>>()
                );
            }
            let tasks = std::mem::take(&mut *connection.tasks.lock().unwrap());
            for mut task in tasks {
                timeout(FINISH_TIMEOUT, &mut task.0)
                    .await
                    .unwrap_or_else(|_| {
                        panic!("control script for {} did not finish", connection.host)
                    })
                    .expect("control script failed");
            }
        }
    }
}

#[async_trait]
impl Transport for ScriptedTransport {
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        let attempt = self
            .attempts
            .lock()
            .unwrap()
            .pop_front()
            .unwrap_or_else(|| panic!("unexpected connect to {host:?}"));
        assert_eq!(&attempt.host, host, "connect host");
        let connection = Arc::new(ScriptedConnection {
            host: host.name.clone(),
            calls: Mutex::new(attempt.result?.into()),
            tasks: Mutex::new(Vec::new()),
        });
        self.connected.lock().unwrap().push(Arc::clone(&connection));
        Ok(connection)
    }
}

struct ScriptTask(JoinHandle<()>);

impl Drop for ScriptTask {
    fn drop(&mut self) {
        self.0.abort();
    }
}

struct ScriptedConnection {
    host: String,
    calls: Mutex<VecDeque<Call>>,
    tasks: Mutex<Vec<ScriptTask>>,
}

impl ScriptedConnection {
    fn next(&self, argv: &[String]) -> Call {
        let call = self
            .calls
            .lock()
            .unwrap()
            .pop_front()
            .unwrap_or_else(|| panic!("unexpected call to {}: {argv:?}", self.host));
        assert_eq!(call.argv(), argv, "arguments on {}", self.host);
        call
    }
}

struct SignalOnDrop(Option<oneshot::Sender<()>>);

impl Drop for SignalOnDrop {
    fn drop(&mut self) {
        if let Some(signal) = self.0.take() {
            let _ = signal.send(());
        }
    }
}

#[async_trait]
impl Connection for ScriptedConnection {
    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        match self.next(argv) {
            Call::Exec { result, .. } => result,
            Call::PendingExec {
                reached, cancelled, ..
            } => {
                let _signal = SignalOnDrop(Some(cancelled));
                reached.send(()).expect("test dropped the entry observer");
                std::future::pending().await
            }
            Call::Open { .. } => {
                panic!("expected a stream open on {}, got exec {argv:?}", self.host)
            }
        }
    }

    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        let Call::Open { steps, status, .. } = self.next(argv) else {
            panic!("expected exec on {}, got a stream open {argv:?}", self.host);
        };
        let (stdin, input) = duplex(PIPE_BYTES);
        let (output, stdout) = duplex(PIPE_BYTES);
        let (exit, waited) = oneshot::channel();
        #[expect(
            clippy::disallowed_methods,
            reason = "the connection owns its scripts: it keeps each task and awaits it when the test finishes"
        )]
        let task = tokio::spawn(async move {
            let mut input = BufReader::new(input);
            let mut output = output;
            for step in steps {
                match step {
                    Step::Expect(command) => check_command(&mut input, &command, false).await,
                    Step::ExpectPrefix(prefix) => check_command(&mut input, &prefix, true).await,
                    Step::Send(bytes) => output
                        .write_all(&bytes)
                        .await
                        .expect("write control output"),
                    Step::Pause(pause) => {
                        pause.reached.send(()).expect("test dropped its gate");
                        pause.resume.await.expect("test did not release the gate");
                    }
                    Step::Eof => {
                        let mut line = String::new();
                        input.read_line(&mut line).await.expect("read control EOF");
                        assert!(line.is_empty(), "expected control EOF, got {line:?}");
                    }
                }
            }
            drop(output);
            let _ = exit.send(status);
        });
        self.tasks.lock().unwrap().push(ScriptTask(task));
        Ok(ExecStream::new(
            Box::new(stdin),
            Box::new(stdout),
            Box::new(empty()),
            async move { waited.await.map_err(io::Error::other) },
        ))
    }
}

async fn check_command(input: &mut (impl AsyncBufRead + Unpin), expected: &str, prefix: bool) {
    let mut line = String::new();
    input
        .read_line(&mut line)
        .await
        .expect("read control command");
    let command = line
        .strip_suffix('\n')
        .unwrap_or_else(|| panic!("incomplete command {line:?}, expected {expected:?}"));
    if prefix {
        assert!(
            command.starts_with(expected),
            "expected command starting with {expected:?}, got {command:?}"
        );
    } else {
        assert_eq!(command, expected, "control command");
    }
}
