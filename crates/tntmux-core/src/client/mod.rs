//! The client's async service, which mobile and FFI callers use.
//!
//! It needs a Tokio runtime with timers enabled, since it runs each session
//! actor as a spawned task and keeps its deadlines with Tokio's timers.
//!
//! `pool` shares SSH connections, and `lifecycle` admits and drains operations.
//! `attach` seeds each session. `task` owns the `actor` that drives it, and
//! `watchdog` detects overdue control replies. A `lease` requests snapshots
//! and chooses the output its listener receives. `output` combines those
//! requests, and `delivery` queues events in order for each listener.
//! Foreign-language adapters supply the runtime and translate these domain types.

mod actor;
mod attach;
mod delivery;
mod error;
mod events;
mod lease;
mod lifecycle;
mod output;
mod pool;
mod snapshots;
mod task;
mod watchdog;

#[cfg(test)]
mod actor_tests;
#[cfg(test)]
mod attach_tests;
#[cfg(test)]
mod client_tests;
#[cfg(test)]
mod delivery_tests;
#[cfg(test)]
mod fixtures_tests;
#[cfg(test)]
mod lease_tests;
#[cfg(test)]
mod lifecycle_tests;
#[cfg(test)]
mod output_tests;
#[cfg(test)]
mod pool_tests;
#[cfg(test)]
mod snapshots_tests;
#[cfg(test)]
mod watchdog_tests;

pub use delivery::{Delivery, EventReceiver};
pub use error::CoreError;
pub use events::{CloseReason, SequencedEvent, SessionEvent, StructureChange};
pub use lease::SessionLease;
pub use snapshots::{PaneSnapshot, SessionSnapshot, WindowSnapshot};

use std::collections::{HashMap, HashSet};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex, Weak};
use std::time::Duration;

use tokio::sync::Mutex as AsyncMutex;
#[cfg(test)]
use tokio::sync::Notify;

use crate::control::frame::SessionId;
use crate::energy::EnergyStats;
use crate::failure::{ProtocolFailure, RemoteFailure};
use crate::ops::{self, ListSessionsError};
use crate::transport::{Connection, ExecOutput, Host, Transport, TransportError};

use attach::{prepare_session, validate_target};
use lifecycle::{LifecycleState, OperationPermit};
use pool::ConnectionPool;
use snapshots::snapshot;
use task::{SessionControl, start_session_actor};

#[cfg(test)]
struct TestPause {
    reached: Arc<Notify>,
    resume: Arc<Notify>,
}

#[cfg(test)]
impl TestPause {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            reached: Arc::new(Notify::new()),
            resume: Arc::new(Notify::new()),
        })
    }

    async fn wait(&self) {
        self.reached.notify_one();
        self.resume.notified().await;
    }
}

const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct SessionKey {
    host: Host,
    socket_name: Option<String>,
    session: SessionId,
}

struct CoreInner {
    connections: Arc<ConnectionPool>,
    sessions: Mutex<HashMap<SessionKey, Weak<SessionControl>>>,
    actors: Mutex<Vec<Arc<SessionControl>>>,
    session_locks: Mutex<HashMap<SessionKey, Arc<AsyncMutex<()>>>>,
    lifecycle: Arc<LifecycleState>,
}

/// The client's async service, which runs on the caller's Tokio runtime.
#[derive(Clone)]
pub struct CoreClient {
    inner: Arc<CoreInner>,
}

impl CoreClient {
    pub fn new(transport: Arc<dyn Transport>) -> Self {
        Self::with_energy(transport, EnergyStats::new())
    }

    /// A client recording into shared energy counters (the app passes the
    /// same counters to its transport).
    pub fn with_energy(transport: Arc<dyn Transport>, energy: Arc<EnergyStats>) -> Self {
        Self {
            inner: Arc::new(CoreInner {
                connections: Arc::new(ConnectionPool::new(transport, energy)),
                sessions: Mutex::new(HashMap::new()),
                actors: Mutex::new(Vec::new()),
                session_locks: Mutex::new(HashMap::new()),
                lifecycle: LifecycleState::new(),
            }),
        }
    }

    /// The counters connect failures and session lines are recorded into.
    pub fn energy(&self) -> &Arc<EnergyStats> {
        &self.inner.connections.energy
    }

    fn prune_session_registry(&self) {
        lock(&self.inner.actors).retain(|control| !control.is_finished());
        let live_keys: HashSet<_> = {
            let mut sessions = lock(&self.inner.sessions);
            sessions.retain(|_, control| {
                control
                    .upgrade()
                    .is_some_and(|control| !control.closed.load(Ordering::SeqCst))
            });
            sessions.keys().cloned().collect()
        };
        let mut gates = lock(&self.inner.session_locks);
        // An opener that has cloned a gate but not published its actor keeps
        // the strong count above one. Active actors are retained by key; only
        // fully idle entries disappear.
        gates.retain(|key, gate| live_keys.contains(key) || Arc::strong_count(gate) > 1);
    }

    pub async fn list_sessions(
        &self,
        host: &Host,
        socket_name: Option<&str>,
    ) -> Result<Vec<ops::SessionInfo>, CoreError> {
        let permit = self.begin_operation().await?;
        tokio::select! {
            biased;
            () = permit.cancelled() => Err(CoreError::Closed),
            result = async {
                let connection = self.inner.connections.get_for_tmux(host, &permit).await?;
                let result = list_sessions_on(&connection, socket_name).await;
                if result.as_ref().is_err_and(is_connection_dead) {
                    self.inner
                        .connections
                        .invalidate_if_same(host, &connection)
                        .await;
                }
                result
            } => {
                permit.ensure_current()?;
                result
            }
        }
    }

    pub async fn exec(&self, host: &Host, argv: &[String]) -> Result<ExecOutput, CoreError> {
        self.exec_inner(host, argv, false).await
    }

    /// Runs a tmux command after verifying that the pooled connection meets the tmux version floor.
    pub async fn exec_tmux(&self, host: &Host, argv: &[String]) -> Result<ExecOutput, CoreError> {
        self.exec_inner(host, argv, true).await
    }

    async fn exec_inner(
        &self,
        host: &Host,
        argv: &[String],
        require_tmux: bool,
    ) -> Result<ExecOutput, CoreError> {
        let permit = self.begin_operation().await?;
        tokio::select! {
            biased;
            () = permit.cancelled() => Err(CoreError::Closed),
            result = async {
                let connection = if require_tmux {
                    self.inner.connections.get_for_tmux(host, &permit).await?
                } else {
                    self.inner.connections.get(host, &permit).await?
                };
                match connection.exec(argv).await {
                    Ok(output) => Ok(output),
                    Err(error) => {
                        if matches!(error, TransportError::ConnectionDead) {
                            self.inner
                                .connections
                                .invalidate_if_same(host, &connection)
                                .await;
                        }
                        Err(CoreError::Transport(error))
                    }
                }
            } => {
                permit.ensure_current()?;
                result
            }
        }
    }

    /// Opens a lease on a session by name or `$<id>`. tmux sizes the session's windows, never
    /// this client; a lease sizes one window at a time ([`SessionLease::size_window`]). With
    /// `expected`, both discovery and the attached seed must match that identity before a
    /// lease is exposed.
    pub async fn open_session(
        &self,
        host: Host,
        session: &str,
        socket_name: Option<String>,
        expected: Option<ops::SessionIdentity>,
    ) -> Result<(SessionLease, EventReceiver), CoreError> {
        let permit = self.begin_operation().await?;
        tokio::select! {
            biased;
            () = permit.cancelled() => Err(CoreError::Closed),
            result = self.open_session_inner(host, session, socket_name, expected, &permit) => {
                permit.ensure_current()?;
                result
            }
        }
    }

    async fn open_session_inner(
        &self,
        host: Host,
        session: &str,
        socket_name: Option<String>,
        expected: Option<ops::SessionIdentity>,
        permit: &OperationPermit,
    ) -> Result<(SessionLease, EventReceiver), CoreError> {
        self.prune_session_registry();
        let connection = self.inner.connections.get_for_tmux(&host, permit).await?;
        let sessions = match list_sessions_on(&connection, socket_name.as_deref()).await {
            Ok(sessions) => sessions,
            Err(error) => {
                if is_connection_dead(&error) {
                    self.inner
                        .connections
                        .invalidate_if_same(&host, &connection)
                        .await;
                }
                return Err(error);
            }
        };
        let info = resolve_session(sessions, session)
            .ok_or_else(|| CoreError::SessionNotFound(session.to_string()))?;
        validate_target(expected, info.id, info.id, Some(info.identity))?;
        let key = SessionKey {
            host: host.clone(),
            socket_name: socket_name.clone().filter(|value| !value.is_empty()),
            session: info.id,
        };
        let gate = permit
            .commit(|| {
                let mut gates = lock(&self.inner.session_locks);
                Ok(gates
                    .entry(key.clone())
                    .or_insert_with(|| Arc::new(AsyncMutex::new(())))
                    .clone())
            })
            .await?;
        let _guard = gate.lock().await;
        permit.ensure_current()?;

        let existing = {
            let sessions = lock(&self.inner.sessions);
            sessions.get(&key).and_then(Weak::upgrade)
        };
        if let Some(registration) = register_if_running(existing).await? {
            permit.ensure_current()?;
            if let Some(identity) = expected {
                let seed = registration.0.snapshot().await?;
                if validate_target(Some(identity), info.id, seed.session_id, seed.identity).is_err()
                {
                    registration.0.detach();
                    return Err(CoreError::TargetChanged);
                }
            }
            return Ok(registration);
        }

        let started = prepare_session(
            &key,
            Arc::clone(&connection),
            Arc::clone(&self.inner.connections),
        )
        .await?;
        let seed = snapshot(started.client.model(), 0)?;
        validate_target(expected, info.id, seed.session_id, seed.identity)?;
        let control = permit
            .commit(|| {
                self.ensure_open()?;
                let control = start_session_actor(
                    key.clone(),
                    connection,
                    Arc::clone(&self.inner.connections),
                    started,
                );
                lock(&self.inner.sessions).insert(key, Arc::downgrade(&control));
                lock(&self.inner.actors).push(Arc::clone(&control));
                Ok(control)
            })
            .await?;
        let registration = control.register().await?;
        permit.ensure_current()?;
        Ok(registration)
    }
}

fn is_connection_dead(error: &CoreError) -> bool {
    matches!(error, CoreError::Transport(TransportError::ConnectionDead))
}

fn resolve_session(sessions: Vec<ops::SessionInfo>, requested: &str) -> Option<ops::SessionInfo> {
    if let Some(id) = requested
        .strip_prefix('$')
        .and_then(|value| value.parse::<u64>().ok())
    {
        sessions.into_iter().find(|info| info.id.0 == id)
    } else {
        sessions
            .into_iter()
            .find(|info| info.name.as_slice() == requested.as_bytes())
    }
}

async fn register_if_running(
    control: Option<Arc<SessionControl>>,
) -> Result<Option<(SessionLease, EventReceiver)>, CoreError> {
    let Some(control) = control else {
        return Ok(None);
    };
    if control.closed.load(Ordering::SeqCst) {
        return Ok(None);
    }
    match control.register().await {
        Ok(registration) => Ok(Some(registration)),
        // The actor can stop after the closed check but before it receives
        // Register. The per-session gate is still held, so a fresh attach is
        // the safe continuation rather than exposing a transient Closed.
        Err(CoreError::Closed) => Ok(None),
        Err(error) => Err(error),
    }
}

async fn list_sessions_on(
    connection: &Arc<dyn Connection>,
    socket_name: Option<&str>,
) -> Result<Vec<ops::SessionInfo>, CoreError> {
    match ops::list_sessions(connection, socket_name).await {
        Ok(sessions) => Ok(sessions),
        Err(ListSessionsError::Transport(error)) => Err(CoreError::Transport(error)),
        Err(ListSessionsError::Remote {
            failure,
            exit_code,
            stderr,
        }) => {
            if matches!(failure, RemoteFailure::NoServer) {
                Ok(Vec::new())
            } else {
                Err(CoreError::Remote {
                    failure,
                    exit_code,
                    stderr,
                })
            }
        }
        Err(ListSessionsError::Malformed { line }) => Err(CoreError::Protocol(
            ProtocolFailure::MalformedSessionRow(line),
        )),
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}
