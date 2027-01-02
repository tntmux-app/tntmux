//! Core construction, host and session requests, and shutdown.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tntmux_core::client::{CoreClient, CoreError};
use tntmux_core::hostkey::{HostKeyVerifier, HostPinStore, KnownHostsVerifier};
use tntmux_core::transport::{Host, RusshTransport};
use tntmux_core::{energy, ops};

use crate::credentials::CredentialRelay;
use crate::errors::{map_error, map_pin_store};
use crate::events::{SignInRelay, dispatch_events};
use crate::runtime::RuntimeOwner;
use crate::{
    ClientSize, CoreConfig, CreatedTarget, CredentialSource, EnergySnapshot, EventListener,
    ExecResult, HostConfig, HostKeyFirstContact, HostPin, RetryClass, SessionHandle,
    SessionIdentity, SessionInfo, SessionWindows, SignInListener, TntmuxError, raw_output,
};

const RUNTIME_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(1);

/// The transport and the client record into the same energy counters.
pub(super) fn energy_wired(
    transport: RusshTransport,
    energy: &Arc<energy::EnergyStats>,
) -> (Arc<RusshTransport>, CoreClient) {
    let transport = Arc::new(transport.with_energy(Arc::clone(energy)));
    let client = CoreClient::with_energy(transport.clone(), Arc::clone(energy));
    (transport, client)
}

/// The entry object: a core with its own runtime, connection pool, and host-key verifier.
///
/// Create one with [`TntmuxCore::new`], then set its credential source and sign-in listener.
/// [`TntmuxCore::suspend`] closes its sessions and connections and keeps it usable;
/// [`TntmuxCore::shutdown`] disposes of it for good. Its methods block until the work is done,
/// so call the ones that can wait off the UI thread.
#[derive(uniffi::Object)]
pub struct TntmuxCore {
    pub(super) runtime: Arc<RuntimeOwner>,
    pub(super) client: CoreClient,
    pub(super) dispatchers: Mutex<Vec<tokio::task::JoinHandle<()>>>,
    shutdown_lock: Mutex<()>,
    pin_store: Option<Arc<HostPinStore>>,
    pub(super) energy: Arc<energy::EnergyStats>,
    pub(super) sign_in: Arc<SignInRelay>,
    credentials: Arc<CredentialRelay>,
    raw_output: Arc<raw_output::RawOutput>,
    #[cfg(feature = "desktop")]
    pub(super) discovery: Arc<tntmux_core::discovery::TailscaleDiscovery>,
}

#[uniffi::export]
impl TntmuxCore {
    /// Creates a core from `config`, with its own runtime of two worker threads.
    ///
    /// The core verifies host keys against `config`'s `known_hosts` files and its writable pin
    /// store. Fails with [`TntmuxError::PinStore`] when the pin store's path names no file, and with
    /// [`TntmuxError::Internal`] when the runtime can't start.
    #[uniffi::constructor]
    pub fn new(config: CoreConfig) -> Result<Arc<Self>, TntmuxError> {
        let pin_store = config
            .host_pins_file
            .as_ref()
            .map(|path| HostPinStore::new(PathBuf::from(path)).map(Arc::new))
            .transpose()
            .map_err(map_pin_store)?;
        let mut known_hosts_files = config.known_hosts_files;
        if let Some(path) = config.host_pins_file
            && !known_hosts_files.contains(&path)
        {
            known_hosts_files.push(path);
        }
        let known_hosts =
            KnownHostsVerifier::new(known_hosts_files.into_iter().map(PathBuf::from).collect());
        Self::from_verifier(Arc::new(known_hosts), pin_store)
    }

    /// Registers `address`, the app's C-ABI callback, to receive the pane output of sessions
    /// opened with an output lease, in place of their listeners' `on_pane_delta`.
    ///
    /// Call it once per core, before opening any such session. `address` must be a function
    /// with the callback's exact C signature that lives for the whole process, so only the app's
    /// `RawPaneOutput` may call this; `scripts/ci/unsafe_policy.py` enforces that. The callback
    /// gets the lease token, the pane id, the sequence, the previous sequence, and a pointer to
    /// the bytes with their length. It runs on the session's dispatch task, in sequence with the
    /// other events, and the bytes are valid only during the call, so it must copy them before
    /// returning. Fails with [`TntmuxError::Internal`] when `address` is 0 or a callback is
    /// already registered.
    pub fn register_raw_output(&self, address: u64) -> Result<(), TntmuxError> {
        self.raw_output
            .register(address)
            .map_err(|_| TntmuxError::Internal {
                retry: RetryClass::Transient,
            })
    }

    /// Sets the listener for Tailscale check-mode sign-in links, replacing any earlier one.
    pub fn set_sign_in_listener(&self, listener: Arc<dyn SignInListener>) {
        if let Ok(mut slot) = self.sign_in.listener.write() {
            *slot = Some(listener);
        }
    }

    /// Sets where the auth chain gets saved passwords, a host's own imported key, and the device
    /// key, replacing any earlier source. Until one is set, the core has no saved secrets.
    pub fn set_credential_source(&self, source: Arc<dyn CredentialSource>) {
        if let Ok(mut slot) = self.credentials.source.write() {
            *slot = Some(source);
        }
    }

    /// Returns the energy counters, with hosts hashed under the app's installation `salt`. It
    /// reads in-memory counters only, with no I/O and no runtime, so it works after shutdown too.
    pub fn energy_snapshot(&self, salt: Vec<u8>) -> EnergySnapshot {
        self.energy.snapshot(&salt).into()
    }

    /// Pins the key that a first-contact prompt showed, in the writable pin store.
    ///
    /// The core reparses `contact`'s canonical key and checks that its algorithm and fingerprint
    /// equal the ones shown, then appends the pin atomically. `pinned_on` is the date, as
    /// `YYYY-MM-DD`. Returns `true` when it wrote a new pin, and `false` when the same pin was
    /// already there. Fails with [`TntmuxError::PinStore`] when there's no writable store, the
    /// contact doesn't match its key, `pinned_on` isn't a real date, the host has a different
    /// key pinned for that algorithm, or the store can't take the pin.
    pub fn accept_host_key(
        &self,
        contact: HostKeyFirstContact,
        pinned_on: String,
    ) -> Result<bool, TntmuxError> {
        self.pin_store()?
            .accept(&contact.into(), &pinned_on)
            .map_err(map_pin_store)
    }

    /// Returns the writable store's pins for `host` and `port`, sorted by algorithm, then by
    /// fingerprint. Fails with [`TntmuxError::PinStore`] when there's no writable store or it
    /// can't be read.
    pub fn list_host_pins(&self, host: String, port: u16) -> Result<Vec<HostPin>, TntmuxError> {
        self.pin_store()?
            .list(&host, port)
            .map(|pins| pins.into_iter().map(Into::into).collect())
            .map_err(map_pin_store)
    }

    /// Removes exactly `pin`, as [`TntmuxCore::list_host_pins`] listed it, atomically. Fails
    /// with [`TntmuxError::PinStore`] when that pin changed or is gone, rather than remove more.
    pub fn remove_host_pin(&self, pin: HostPin) -> Result<(), TntmuxError> {
        self.pin_store()?.remove(&pin.into()).map_err(map_pin_store)
    }

    /// Lists the sessions of `host`'s tmux server at `socket_name`, which is empty for the
    /// default socket. Returns an empty list when no server runs there.
    pub fn list_sessions(
        &self,
        host: HostConfig,
        socket_name: String,
    ) -> Result<Vec<SessionInfo>, TntmuxError> {
        let sessions = self
            .runtime
            .block_on(
                self.client
                    .list_sessions(&Host::from(&host), nonempty(&socket_name)),
            )?
            .map_err(map_error)?;
        Ok(sessions.into_iter().map(SessionInfo::from).collect())
    }

    /// Runs `argv` on `host`, quoting each argument, and returns its exit status, stdout, and
    /// stderr. A nonzero exit is a result, not an error.
    pub fn exec(&self, host: HostConfig, argv: Vec<String>) -> Result<ExecResult, TntmuxError> {
        let output = self
            .runtime
            .block_on(self.client.exec(&Host::from(&host), &argv))?
            .map_err(map_error)?;
        tntmux_core::diagnostics::report_exec_failure(&output);
        Ok(ExecResult {
            exit_code: output.exit_code,
            stdout: output.stdout,
            stderr: output.stderr,
        })
    }

    /// Lists the sessions of `host`'s tmux server at `socket_name`, with their windows, in one
    /// command, so all of them come from one server generation. Returns an empty list when no
    /// server runs there.
    pub fn list_session_windows(
        &self,
        host: HostConfig,
        socket_name: String,
    ) -> Result<Vec<SessionWindows>, TntmuxError> {
        let host = Host::from(&host);
        let exec = async |argv: Vec<String>| self.client.exec_tmux(&host, &argv).await;
        let listed = self
            .runtime
            .block_on(ops::list_session_windows(&exec, nonempty(&socket_name)))?
            .map_err(map_error)?;
        Ok(listed.into_iter().map(SessionWindows::from).collect())
    }

    /// Returns the window areas of the other clients attached to `host`'s tmux server at
    /// `socket_name`, most recently active first.
    ///
    /// TNTmux's own control clients, suspended clients, and clients without a size don't count.
    /// Fails with [`TntmuxError::TargetChanged`] when the server isn't `expected`'s, because it
    /// was replaced or stopped.
    pub fn list_client_sizes(
        &self,
        host: HostConfig,
        socket_name: String,
        expected: SessionIdentity,
    ) -> Result<Vec<ClientSize>, TntmuxError> {
        let host = Host::from(&host);
        let exec = async |argv: Vec<String>| self.client.exec_tmux(&host, &argv).await;
        let sizes = self
            .runtime
            .block_on(ops::list_other_client_sizes(
                &exec,
                nonempty(&socket_name),
                expected.server_pid,
                expected.server_started,
            ))?
            .map_err(map_error)?;
        Ok(sizes.into_iter().map(ClientSize::from).collect())
    }

    /// Creates a detached session named `name` on `host`'s tmux server at `socket_name`, and
    /// starts the server if it isn't running.
    ///
    /// Call it only for an explicit request, never to recover a session. Fails with
    /// `InvalidArgument` (`InvalidName`) for a name that tmux can't take literally.
    pub fn new_session(
        &self,
        host: HostConfig,
        socket_name: String,
        name: String,
    ) -> Result<CreatedTarget, TntmuxError> {
        let host = Host::from(&host);
        let exec = async |argv: Vec<String>| self.client.exec_tmux(&host, &argv).await;
        Ok(self
            .runtime
            .block_on(ops::new_session(&exec, nonempty(&socket_name), &name))?
            .map_err(map_error)?
            .into())
    }

    /// Creates a detached window in session `session_id`, named `name` when given, as long as
    /// the session is still `expected`'s.
    ///
    /// tmux targets carry no generation, so the core checks the reply afterward and removes a
    /// window created in a replacement session. That fails with [`TntmuxError::TargetChanged`],
    /// or with `Rejected` (`ReplacementWindowNotRemoved`) when the removal fails. Call it only
    /// for an explicit request.
    pub fn new_window(
        &self,
        host: HostConfig,
        socket_name: String,
        session_id: u64,
        expected: SessionIdentity,
        name: Option<String>,
    ) -> Result<CreatedTarget, TntmuxError> {
        let host = Host::from(&host);
        let exec = async |argv: Vec<String>| self.client.exec_tmux(&host, &argv).await;
        Ok(self
            .runtime
            .block_on(ops::new_window(
                &exec,
                nonempty(&socket_name),
                tntmux_core::control::frame::SessionId(session_id),
                expected.into(),
                name.as_deref(),
            ))?
            .map_err(map_error)?
            .into())
    }

    /// Opens a lease on session `session` of `host`'s tmux server at `socket_name`, and returns
    /// its handle.
    ///
    /// `session` is a name or a stable `$<id>`. Prefer `$<id>`, which a non-UTF-8 name needs,
    /// because [`SessionInfo::name`] is lossy. With `expected`, a session that changed is
    /// refused with [`TntmuxError::TargetChanged`]. tmux sizes the session's windows;
    /// [`SessionHandle::size_window`] sizes one.
    ///
    /// `listener` receives the lease's events, and can receive some before this returns. A
    /// nonzero `output_lease`, a token never used before, sends the session's pane output to the
    /// callback registered with [`TntmuxCore::register_raw_output`], with that token; 0 keeps it
    /// on the listener's `on_pane_delta`. A nonzero token without a registered callback fails
    /// with [`TntmuxError::Internal`].
    #[uniffi::method(default(output_lease = 0))]
    pub fn open_session(
        &self,
        host: HostConfig,
        session: String,
        socket_name: String,
        expected: Option<SessionIdentity>,
        listener: Arc<dyn EventListener>,
        output_lease: u64,
    ) -> Result<Arc<SessionHandle>, TntmuxError> {
        // Bound before the session opens, so none of its deltas changes path midway.
        let output_lease =
            self.raw_output
                .bind(output_lease)
                .map_err(|_| TntmuxError::Internal {
                    retry: RetryClass::Transient,
                })?;
        let raw = (output_lease != 0).then(|| (Arc::clone(&self.raw_output), output_lease));
        let (lease, receiver) = self
            .runtime
            .block_on(self.client.open_session(
                Host::from(&host),
                &session,
                nonempty_owned(socket_name),
                expected.map(Into::into),
            ))?
            .map_err(map_error)?;
        let dispatcher = self
            .runtime
            .spawn(dispatch_events(receiver, listener, raw))?;
        let mut dispatchers = self.dispatchers.lock().map_err(|_| TntmuxError::Internal {
            retry: RetryClass::Transient,
        })?;
        dispatchers.retain(|task| !task.is_finished());
        dispatchers.push(dispatcher);
        Ok(Arc::new(SessionHandle {
            runtime: Arc::clone(&self.runtime),
            lease: Arc::new(lease),
            #[cfg(feature = "desktop")]
            vt: None,
        }))
    }
}

#[uniffi::export]
impl TntmuxCore {
    /// Closes every session and pooled SSH connection, and keeps the core usable.
    ///
    /// It cancels the operations in flight and closes every lease at once. Concurrently, it
    /// detaches each session actor gracefully, aborts the actors that miss the deadline, and
    /// evicts every pooled connection. One 5-second deadline covers waiting for its turn and
    /// all of the cleanup. After a successful suspension, sessions open again through the
    /// ordinary connect, attach, and seed path. Concurrent suspensions share one result.
    ///
    /// Fails with `Timeout` (`LifecycleDeadline`) when the cleanup isn't confirmed in time.
    /// Until a later suspension confirms it, other operations fail with [`TntmuxError::Closed`].
    /// Fails with `Closed` once [`TntmuxCore::shutdown`] has begun.
    pub fn suspend(&self) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.client.suspend())?
            .map_err(map_error)
    }

    /// Disposes of the core for good: it closes every session and connection, then stops the
    /// runtime.
    ///
    /// Session actors and event dispatchers share one 5-second deadline, and the runtime then
    /// gets 1 second to stop. The runtime stops even when the graceful cleanup fails. Calls in
    /// flight can end with [`TntmuxError::Closed`], and so does every later call that needs the
    /// runtime. It's never queued behind an attach or connect in flight. A second call does
    /// nothing.
    pub fn shutdown(&self) {
        let Ok(_shutdown) = self.shutdown_lock.lock() else {
            return;
        };
        if self.runtime.is_closed() {
            return;
        }
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        let result = self.runtime.block_on(self.client.shutdown());
        self.finish_shutdown(deadline, result);
    }
}

impl TntmuxCore {
    pub(super) fn from_verifier(
        verifier: Arc<dyn HostKeyVerifier>,
        pin_store: Option<Arc<HostPinStore>>,
    ) -> Result<Arc<Self>, TntmuxError> {
        let energy = energy::EnergyStats::new();
        let sign_in = Arc::new(SignInRelay::default());
        let credentials = Arc::new(CredentialRelay::default());
        let transport = RusshTransport::new(verifier)
            .with_sign_in_prompts(sign_in.clone())
            .with_credentials(credentials.clone());
        let (_, client) = energy_wired(transport, &energy);
        Ok(Arc::new(Self {
            runtime: RuntimeOwner::new()?,
            client,
            dispatchers: Mutex::new(Vec::new()),
            shutdown_lock: Mutex::new(()),
            pin_store,
            energy,
            sign_in,
            credentials,
            raw_output: Arc::default(),
            #[cfg(feature = "desktop")]
            discovery: Arc::new(tntmux_core::discovery::TailscaleDiscovery::for_desktop()),
        }))
    }

    pub(super) fn finish_shutdown(
        &self,
        deadline: tokio::time::Instant,
        result: Result<Result<(), CoreError>, TntmuxError>,
    ) {
        match &result {
            Ok(Ok(())) => {}
            Ok(Err(_)) => {
                log::warn!(target: tntmux_core::diagnostics::TARGET, "ffi.shutdown_unconfirmed");
            }
            Err(_) => {
                log::warn!(target: tntmux_core::diagnostics::TARGET, "ffi.shutdown_entry_failed");
            }
        }
        // Graceful entry can be rejected by runtime/callback re-entry, and a
        // failed graceful drain can retain retry-owned controls. Terminal FFI
        // shutdown cannot retry after destroying its runtime, so synchronously
        // close and release all remaining core ownership in either case.
        self.client.force_shutdown();
        let mut tasks = self
            .dispatchers
            .lock()
            .map(|mut tasks| std::mem::take(&mut *tasks))
            .unwrap_or_default();
        if matches!(result, Ok(Ok(()))) {
            let _ = self.runtime.block_on(async {
                for task in tasks.drain(..) {
                    let _ = tokio::time::timeout_at(deadline, task).await;
                }
            });
        }
        for task in tasks {
            task.abort();
        }
        if let Some(runtime) = self.runtime.take() {
            // A listener is forbidden from re-entering the facade, but if it
            // does call this void terminal method, everything is still
            // cancelled without attempting to synchronously drop the runtime
            // from one of its own workers.
            if tokio::runtime::Handle::try_current().is_ok() {
                runtime.shutdown_background();
            } else {
                runtime.shutdown_timeout(RUNTIME_SHUTDOWN_TIMEOUT);
            }
        }
        self.client.force_shutdown();
    }

    fn pin_store(&self) -> Result<&HostPinStore, TntmuxError> {
        self.pin_store.as_deref().ok_or(TntmuxError::PinStore {
            retry: RetryClass::NeedsUser,
        })
    }
}

impl Drop for TntmuxCore {
    fn drop(&mut self) {
        if let Some(runtime) = self.runtime.take() {
            runtime.shutdown_background();
        }
    }
}

fn nonempty(value: &str) -> Option<&str> {
    (!value.is_empty()).then_some(value)
}

pub(super) fn nonempty_owned(value: String) -> Option<String> {
    (!value.is_empty()).then_some(value)
}
