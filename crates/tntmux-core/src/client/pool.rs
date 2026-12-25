//! Shared SSH connections keyed by host.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use tokio::sync::Mutex as AsyncMutex;

use crate::diagnostics;
use crate::energy::EnergyStats;
use crate::failure::{RemoteFailure, classify_failure, parse_tmux_version, version_supported};
use crate::transport::{Connection, Host, Transport, TransportError};

use super::error::CoreError;
use super::lifecycle::OperationPermit;
use super::lock;

pub(super) struct PooledConnection {
    connection: Arc<dyn Connection>,
    tmux_checked: bool,
}

#[cfg(test)]
impl PooledConnection {
    pub(super) fn checked(connection: Arc<dyn Connection>) -> Self {
        Self {
            connection,
            tmux_checked: true,
        }
    }
}

type ConnectionSlot = Arc<AsyncMutex<Option<PooledConnection>>>;

pub(super) struct ConnectionPool {
    transport: Arc<dyn Transport>,
    pub(super) entries: Mutex<HashMap<Host, ConnectionSlot>>,
    pub(super) energy: Arc<EnergyStats>,
}

impl ConnectionPool {
    pub(super) fn new(transport: Arc<dyn Transport>, energy: Arc<EnergyStats>) -> Self {
        Self {
            transport,
            entries: Mutex::new(HashMap::new()),
            energy,
        }
    }

    async fn slot(
        &self,
        host: &Host,
        permit: &OperationPermit,
    ) -> Result<ConnectionSlot, CoreError> {
        permit
            .commit(|| {
                let mut entries = lock(&self.entries);
                Ok(entries
                    .entry(host.clone())
                    .or_insert_with(|| Arc::new(AsyncMutex::new(None)))
                    .clone())
            })
            .await
    }

    pub(super) async fn get(
        &self,
        host: &Host,
        permit: &OperationPermit,
    ) -> Result<Arc<dyn Connection>, CoreError> {
        let slot = self.slot(host, permit).await?;
        let mut entry = slot.lock().await;
        if let Some(pooled) = entry.as_ref() {
            permit.ensure_current()?;
            return Ok(pooled.connection.clone());
        }
        let connection = self
            .transport
            .connect(host)
            .await
            .inspect_err(|error| self.energy.connect_failed(host, error))?;
        permit
            .commit(|| {
                *entry = Some(PooledConnection {
                    connection: connection.clone(),
                    tmux_checked: false,
                });
                Ok(())
            })
            .await?;
        Ok(connection)
    }

    /// Returns a pooled connection after verifying once per connection that the remote host runs
    /// tmux at or above [`crate::failure::MIN_TMUX_VERSION`]. Failures are never cached so retrying
    /// after installing or upgrading tmux succeeds immediately.
    pub(super) async fn get_for_tmux(
        &self,
        host: &Host,
        permit: &OperationPermit,
    ) -> Result<Arc<dyn Connection>, CoreError> {
        let slot = self.slot(host, permit).await?;
        let mut entry = slot.lock().await;
        let connection = if let Some(pooled) = entry.as_ref() {
            permit.ensure_current()?;
            if pooled.tmux_checked {
                return Ok(pooled.connection.clone());
            }
            pooled.connection.clone()
        } else {
            let connection = self
                .transport
                .connect(host)
                .await
                .inspect_err(|error| self.energy.connect_failed(host, error))?;
            permit
                .commit(|| {
                    *entry = Some(PooledConnection {
                        connection: connection.clone(),
                        tmux_checked: false,
                    });
                    Ok(())
                })
                .await?;
            connection
        };
        let argv = ["tmux".to_string(), "-V".to_string()];
        let output = match connection.exec(&argv).await {
            Ok(output) => output,
            Err(error) => {
                if matches!(error, TransportError::ConnectionDead) {
                    *entry = None;
                }
                return Err(CoreError::Transport(error));
            }
        };
        if !output.success() {
            let failure = classify_failure(output.exit_code, &output.stderr);
            diagnostics::remote_exit(
                "tmux-version",
                Some(&failure),
                output.exit_code,
                !output.stderr.is_empty(),
            );
            return Err(CoreError::Remote {
                failure,
                exit_code: output.exit_code,
                stderr: output.stderr,
            });
        }
        let stdout = String::from_utf8_lossy(&output.stdout);
        match parse_tmux_version(&stdout) {
            Some(version) if version_supported(version) => {
                permit
                    .commit(|| {
                        if let Some(pooled) = entry.as_mut() {
                            pooled.tmux_checked = true;
                        }
                        Ok(())
                    })
                    .await?;
                Ok(connection)
            }
            other => {
                let found = other.map(|(major, minor)| format!("{major}.{minor}"));
                let failure = RemoteFailure::TmuxTooOld { found };
                diagnostics::remote_exit(
                    "tmux-version",
                    Some(&failure),
                    output.exit_code,
                    !output.stderr.is_empty(),
                );
                Err(CoreError::Remote {
                    failure,
                    exit_code: output.exit_code,
                    stderr: output.stderr,
                })
            }
        }
    }

    pub(super) async fn invalidate_if_same(&self, host: &Host, connection: &Arc<dyn Connection>) {
        let slot = lock(&self.entries).get(host).cloned();
        if let Some(slot) = slot {
            let mut entry = slot.lock().await;
            if entry
                .as_ref()
                .is_some_and(|current| Arc::ptr_eq(&current.connection, connection))
            {
                *entry = None;
            }
        }
    }

    pub(super) fn clear(&self) {
        lock(&self.entries).clear();
    }
}
