//! Records exchanged between the native core and the app.

pub(super) mod energy;
pub(super) mod hosts;
pub(super) mod sessions;
pub(super) mod snapshots;

#[cfg(test)]
mod hosts_tests;
#[cfg(test)]
mod sessions_tests;
#[cfg(test)]
mod snapshots_tests;
