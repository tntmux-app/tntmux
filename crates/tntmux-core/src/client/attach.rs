//! Attaches to tmux and seeds a session model from the control stream.

use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};

use crate::control::frame::{Event, FrameParser, SessionId};
use crate::control::model::{DEFAULT_SEED_DEPTH, ModelChange, SessionClient};
use crate::failure::{Deadline, ProtocolFailure, classify_failure};
use crate::ops;
use crate::transport::{Connection, ExecStream};

use super::SessionKey;
use super::error::CoreError;
use super::output::SessionActivity;
use super::pool::ConnectionPool;

const ATTACH_TIMEOUT: Duration = Duration::from_secs(30);

pub(super) struct StartedSession {
    pub(super) stream: ExecStream,
    pub(super) parser: FrameParser,
    pub(super) client: SessionClient,
}

pub(super) async fn prepare_session(
    key: &SessionKey,
    connection: Arc<dyn Connection>,
    pool: Arc<ConnectionPool>,
) -> Result<StartedSession, CoreError> {
    let started = tokio::time::timeout(
        ATTACH_TIMEOUT,
        attach_and_seed(key, Arc::clone(&connection)),
    )
    .await;
    let started = match started {
        Ok(Ok(started)) => started,
        Ok(Err(error)) => {
            // A failed long-lived channel is not safe to leave as the pool's
            // canonical connection. Existing Arc users may finish; the next
            // operation reconnects through the ordinary pool path.
            pool.invalidate_if_same(&key.host, &connection).await;
            return Err(error);
        }
        Err(_) => {
            pool.invalidate_if_same(&key.host, &connection).await;
            return Err(CoreError::Timeout(Deadline::Attach));
        }
    };
    Ok(started)
}

/// `ignore-size`: tmux sizes windows by their other clients and the leases' window sizes,
/// never by this one.
pub(super) fn attach_argv(key: &SessionKey) -> Vec<String> {
    let mut argv = vec!["tmux".to_string(), "-u".to_string()];
    if let Some(socket) = &key.socket_name {
        argv.extend(["-L".to_string(), socket.clone()]);
    }
    argv.extend([
        "-C".to_string(),
        "attach-session".to_string(),
        "-t".to_string(),
        format!("${}", key.session.0),
        "-f".to_string(),
        "ignore-size".to_string(),
    ]);
    argv
}

async fn attach_and_seed(
    key: &SessionKey,
    connection: Arc<dyn Connection>,
) -> Result<StartedSession, CoreError> {
    let _activity = SessionActivity::new(connection.as_ref());
    let mut stream = connection.open_managed_stream(&attach_argv(key)).await?;
    let mut parser = FrameParser::new();
    let mut pending = Vec::new();
    let mut stderr = Vec::new();
    let mut stderr_open = true;
    let mut stdout_buf = [0u8; 16_384];
    let mut stderr_buf = [0u8; 4096];
    let ack = loop {
        tokio::select! {
            read = stream.stdout.read(&mut stdout_buf) => {
                let read = read.map_err(|error| CoreError::TransportLost(Some(error)))?;
                if read == 0 {
                    let code = stream.wait().await.map_err(|source| CoreError::TransportLost(Some(source)))?;
                    if code.is_none() && stderr.is_empty() { return Err(CoreError::TransportLost(None)); }
                    return Err(remote_failure(code, stderr));
                }
                let mut found = None;
                for event in parser.feed(&stdout_buf[..read]) {
                    if found.is_none()
                        && let Event::Reply(reply) = event
                    {
                        found = Some(reply);
                        continue;
                    }
                    pending.push(event);
                }
                if found.is_some() {
                    break found;
                }
            }
            read = stream.stderr.read(&mut stderr_buf), if stderr_open => {
                match read {
                    Ok(0) | Err(_) => stderr_open = false,
                    Ok(read) => stderr.extend_from_slice(&stderr_buf[..read]),
                }
            }
        }
    };
    let ack = ack.ok_or_else(|| CoreError::Protocol(ProtocolFailure::MissingAttachReply))?;
    if ack.error {
        let body = ack.body.join(&b'\n');
        let failure = classify_failure(None, &body);
        crate::diagnostics::remote_exit("attach-reply", Some(&failure), None, !stderr.is_empty());
        return Err(CoreError::Remote {
            failure,
            exit_code: None,
            stderr: body,
        });
    }

    let mut client = SessionClient::new(DEFAULT_SEED_DEPTH);
    write_commands(&mut stream, client.start_seed()).await?;
    for event in pending {
        let (commands, _) = apply_event(&mut client, event);
        write_commands(&mut stream, commands).await?;
    }
    while !client.seed_complete() {
        tokio::select! {
            read = stream.stdout.read(&mut stdout_buf) => {
                let read = read
                    .map_err(|error| CoreError::TransportLost(Some(error)))?;
                if read == 0 {
                    let code = stream.wait().await.map_err(|source| CoreError::TransportLost(Some(source)))?;
                    return Err(if code.is_none() && stderr.is_empty() {
                        CoreError::TransportLost(None)
                    } else { remote_failure(code, stderr) });
                }
                for event in parser.feed(&stdout_buf[..read]) {
                    if matches!(event, Event::Exit { .. }) {
                        return Err(CoreError::TransportLost(None));
                    }
                    let (commands, _) = apply_event(&mut client, event);
                    write_commands(&mut stream, commands).await?;
                }
            }
            read = stream.stderr.read(&mut stderr_buf), if stderr_open => {
                match read {
                    Ok(0) | Err(_) => stderr_open = false,
                    Ok(read) => stderr.extend_from_slice(&stderr_buf[..read]),
                }
            }
        }
    }
    Ok(StartedSession {
        stream,
        parser,
        client,
    })
}

fn remote_failure(exit_code: Option<i32>, stderr: Vec<u8>) -> CoreError {
    let failure = classify_failure(exit_code, &stderr);
    crate::diagnostics::remote_exit("attach", Some(&failure), exit_code, !stderr.is_empty());
    CoreError::Remote {
        failure,
        exit_code,
        stderr,
    }
}

pub(super) async fn write_commands(
    stream: &mut ExecStream,
    commands: Vec<String>,
) -> Result<(), CoreError> {
    if commands.is_empty() {
        return Ok(());
    }
    for command in commands {
        stream
            .stdin()
            .write_all(command.as_bytes())
            .await
            .map_err(|error| CoreError::TransportLost(Some(error)))?;
        if !command.ends_with('\n') {
            stream
                .stdin()
                .write_all(b"\n")
                .await
                .map_err(|error| CoreError::TransportLost(Some(error)))?;
        }
    }
    stream
        .stdin()
        .flush()
        .await
        .map_err(|error| CoreError::TransportLost(Some(error)))
}

pub(super) fn apply_event(
    client: &mut SessionClient,
    event: Event,
) -> (Vec<String>, Vec<ModelChange>) {
    let applied = client.handle_event_with_changes(event);
    for issue in client.drain_issues() {
        crate::diagnostics::protocol_issue(&issue);
    }
    applied
}

pub(super) fn validate_target(
    expected: Option<ops::SessionIdentity>,
    session: SessionId,
    actual_session: SessionId,
    actual: Option<ops::SessionIdentity>,
) -> Result<(), CoreError> {
    if expected.is_some_and(|identity| actual != Some(identity) || session != actual_session) {
        Err(CoreError::TargetChanged)
    } else {
        Ok(())
    }
}
