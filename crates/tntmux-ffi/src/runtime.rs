//! Owns the Tokio runtime used by the blocking FFI calls.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, RwLock};

use crate::{RetryClass, TntmuxError};

pub(super) struct RuntimeOwner {
    runtime: RwLock<Option<tokio::runtime::Runtime>>,
}

impl RuntimeOwner {
    pub(super) fn new() -> Result<Arc<Self>, TntmuxError> {
        crate::diagnostics::install_panic_hook();
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("tntmux-core")
            .build()
            .map_err(|_| TntmuxError::Internal {
                retry: RetryClass::Transient,
            })?;
        Ok(Arc::new(Self {
            runtime: RwLock::new(Some(runtime)),
        }))
    }

    fn handle(&self) -> Result<tokio::runtime::Handle, TntmuxError> {
        let guard = self.runtime.read().map_err(|_| TntmuxError::Internal {
            retry: RetryClass::Transient,
        })?;
        guard
            .as_ref()
            .map(tokio::runtime::Runtime::handle)
            .cloned()
            .ok_or(TntmuxError::Closed {
                retry: RetryClass::Fatal,
            })
    }

    pub(super) fn block_on<T>(
        &self,
        future: impl std::future::Future<Output = T>,
    ) -> Result<T, TntmuxError> {
        if tokio::runtime::Handle::try_current().is_ok() {
            return Err(TntmuxError::Internal {
                retry: RetryClass::Transient,
            });
        }
        let handle = self.handle()?;
        catch_unwind(AssertUnwindSafe(|| handle.block_on(future))).map_err(|_| {
            if self.runtime.read().is_ok_and(|runtime| runtime.is_none()) {
                TntmuxError::Closed {
                    retry: RetryClass::Fatal,
                }
            } else {
                TntmuxError::Internal {
                    retry: RetryClass::Transient,
                }
            }
        })
    }

    #[expect(
        clippy::disallowed_methods,
        reason = "the runtime's own spawn, which hands each caller its task's handle"
    )]
    pub(super) fn spawn(
        &self,
        future: impl std::future::Future<Output = ()> + Send + 'static,
    ) -> Result<tokio::task::JoinHandle<()>, TntmuxError> {
        Ok(self.handle()?.spawn(future))
    }

    pub(super) fn take(&self) -> Option<tokio::runtime::Runtime> {
        self.runtime.write().ok()?.take()
    }

    pub(super) fn is_closed(&self) -> bool {
        self.runtime.read().is_ok_and(|runtime| runtime.is_none())
    }
}
