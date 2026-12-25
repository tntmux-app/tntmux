//! Always-on energy counters (docs/energy.md: the sections "Notifications
//! while dormant," "Connection ends," and "Keepalive probes").
//!
//! Recording happens only inside code that already runs: a chunk was
//! parsed, a socket read returned, a probe finished, a connection ended.
//! Nothing here schedules work or wakes anything. Memory is fixed: a
//! bounded host table, fixed counter arrays, and preallocated rings.
//!
//! Hosts are keyed by `(user, name, port)` and leave only as salted
//! hashes from [`EnergyStats::snapshot`]; no name, address, user or
//! terminal content is ever part of a snapshot. Connection lifetime, idle
//! age and dormant time use wall-clock time, because a monotonic clock
//! stops while the phone is suspended; only probe round trips use a
//! monotonic clock.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use hmac::{Hmac, KeyInit, Mac};
use sha1::Sha1;

use crate::control::frame::{LineTally, NotificationKind};
use crate::transport::{Host, TransportError, UnreachableKind};

/// Distinct hosts tracked by name; later hosts share the "other" slot.
pub const HOST_SLOTS: usize = 32;
/// Dormant notification events retained.
pub const EVENT_RING: usize = 500;
/// Connection ends (and connect failures) retained.
pub const END_RING: usize = 100;
/// Probe round-trip histogram edges; the last bucket is unbounded.
pub const RTT_EDGES_MS: [u64; 6] = [50, 100, 200, 500, 1000, 5000];
/// The readout name of hosts past [`HOST_SLOTS`].
pub const OTHER_HOST: &str = "other";

const OTHER: usize = HOST_SLOTS;
const ACTIVE: usize = 0;
const DORMANT: usize = 1;
const KINDS: usize = NotificationKind::COUNT;
const RTT_BUCKETS: usize = RTT_EDGES_MS.len() + 1;

/// Why an established connection ended. The first recorded cause wins:
/// local causes are recorded before the socket is closed, so a remote
/// end observed afterwards never overrides them.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndCause {
    /// An active-time probe went unanswered past its deadline.
    ProbeTimeout { resume: bool },
    /// The probe itself failed (the session could not send it).
    ProbeError { resume: bool },
    /// The server sent SSH_MSG_DISCONNECT.
    RemoteDisconnect,
    /// The socket ended without a disconnect message (EOF, reset by peer
    /// after a clean read).
    RemoteEof,
    /// The session loop failed with an I/O error.
    ReadError,
    /// The client closed it: pool invalidation, suspend, Exit.
    LocalClose,
    /// Never established: connect, key exchange, trust, or auth failed.
    ConnectFailed,
    /// Writing to the socket failed (a reset seen on write).
    WriteError,
    /// The session ended without any of the other reasons being observed.
    Unknown,
}

impl EndCause {
    pub fn name(self) -> &'static str {
        match self {
            Self::ProbeTimeout { resume: false } => "probe-timeout-active",
            Self::ProbeTimeout { resume: true } => "probe-timeout-resume",
            Self::ProbeError { resume: false } => "probe-error-active",
            Self::ProbeError { resume: true } => "probe-error-resume",
            Self::RemoteDisconnect => "remote-disconnect",
            Self::RemoteEof => "remote-eof",
            Self::ReadError => "read-error",
            Self::WriteError => "write-error",
            Self::LocalClose => "local-close",
            Self::ConnectFailed => "connect-failed",
            Self::Unknown => "unknown",
        }
    }
}

/// Connect failure classes, counted per host.
const CONNECT_CLASSES: [&str; 11] = [
    "auth",
    "trust",
    "dns",
    "refused",
    "timeout",
    "reset",
    "network-unreachable",
    "unreachable",
    "io",
    "ssh",
    "other",
];

fn connect_class(error: &TransportError) -> usize {
    match error {
        TransportError::AuthFailed { .. }
        | TransportError::CredentialUnavailable { .. }
        | TransportError::CheckReauth { .. }
        | TransportError::NoUser => 0,
        TransportError::HostKeyUnknown { .. }
        | TransportError::HostKeyMismatch { .. }
        | TransportError::HostKeyRevoked { .. }
        | TransportError::HostKeySource(_) => 1,
        TransportError::Unreachable { kind, .. } => match kind {
            UnreachableKind::Dns => 2,
            UnreachableKind::Refused => 3,
            UnreachableKind::Timeout => 4,
            UnreachableKind::Reset => 5,
            UnreachableKind::NetworkUnreachable => 6,
            UnreachableKind::Other => 7,
        },
        TransportError::Io(_) => 8,
        TransportError::Backend(_) => 9,
        TransportError::ConnectionDead => 10,
    }
}

/// Which heartbeat probe: the active quiet-time probe, or the immediate
/// check on reactivation (also an in-flight probe re-armed by one).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProbeKind {
    Quiet = 0,
    Resume = 1,
}

#[derive(Clone, Default, PartialEq, Eq)]
struct HostCounters {
    lines: [[u64; KINDS]; 2],
    line_bytes: [[u64; KINDS]; 2],
    wire_in: [u64; 2],
    wire_out: [u64; 2],
    reads: [u64; 2],
    payload_in: [u64; 2],
    window_adjust_in: u64,
    window_adjust_out: u64,
    kex: u64,
    kex_compressed: u64,
    opened: u64,
    dormant_ms: u64,
    probes: [u64; 2],
    probes_inactive: u64,
    probe_errors: [u64; 2],
    probe_timeouts: [u64; 2],
    rtt: [u64; RTT_BUCKETS],
    connect_failures: [u64; CONNECT_CLASSES.len()],
}

/// One dormant drain of one notification kind.
#[derive(Debug, Clone, PartialEq, Eq)]
struct EventEntry {
    unix_ms: u64,
    seq: u64,
    slot: usize,
    kind: NotificationKind,
    lines: u32,
    bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct EndEntry {
    unix_ms: u64,
    seq: u64,
    slot: usize,
    lived_ms: u64,
    idle_ms: u64,
    dormant: bool,
    resumed_ms: Option<u64>,
    prior_dormant_ms: u64,
    cause: EndCause,
    detail: String,
}

struct Inner {
    /// Slot keys: `(user, name, port)`. Never leaves this module.
    hosts: Vec<(Option<String>, String, u16)>,
    counters: Vec<HostCounters>,
    dormant_hours: [u64; 24],
    events: VecDeque<EventEntry>,
    ends: VecDeque<EndEntry>,
    live: Vec<Weak<ConnectionStats>>,
}

type Clock = Arc<dyn Fn() -> u64 + Send + Sync>;

/// Process-wide counters for one core instance.
pub struct EnergyStats {
    instance: u64,
    seq: AtomicU64,
    clock: Clock,
    inner: Mutex<Inner>,
}

impl Default for EnergyStats {
    fn default() -> Self {
        Self::with_clock(Arc::new(unix_ms))
    }
}

impl EnergyStats {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// Counters reading wall-clock Unix milliseconds from `clock` (tests).
    pub fn with_clock(clock: Clock) -> Self {
        let now = clock();
        Self {
            // Distinguishes processes, so Kotlin never folds one twice.
            instance: now ^ (u64::from(std::process::id()) << 40) ^ unix_nanos(),
            seq: AtomicU64::new(0),
            clock,
            inner: Mutex::new(Inner {
                hosts: Vec::with_capacity(HOST_SLOTS),
                counters: vec![HostCounters::default(); HOST_SLOTS + 1],
                dormant_hours: [0; 24],
                events: VecDeque::with_capacity(EVENT_RING),
                ends: VecDeque::with_capacity(END_RING),
                live: Vec::new(),
            }),
        }
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
    }

    fn now(&self) -> u64 {
        (self.clock)()
    }

    fn next_seq(&self) -> u64 {
        self.seq.fetch_add(1, Ordering::Relaxed) + 1
    }

    /// The host's counter slot; hosts past [`HOST_SLOTS`] share the [`OTHER_HOST`] slot.
    pub fn slot(&self, host: &Host) -> usize {
        let port = host.port.unwrap_or(22);
        let mut inner = self.lock();
        if let Some(slot) = inner
            .hosts
            .iter()
            .position(|(user, name, p)| *p == port && *name == host.name && *user == host.user)
        {
            return slot;
        }
        if inner.hosts.len() == HOST_SLOTS {
            return OTHER;
        }
        inner
            .hosts
            .push((host.user.clone(), host.name.clone(), port));
        inner.hosts.len() - 1
    }

    /// Fold one parser tally. Dormant lines also feed the hour histogram
    /// (replies excluded) and the event ring, one entry per kind.
    pub fn lines(&self, slot: usize, dormant: bool, tally: &LineTally) {
        if tally.is_empty() {
            return;
        }
        let now = self.now();
        let mut inner = self.lock();
        let state = usize::from(dormant);
        for kind in NotificationKind::ALL {
            let index = kind as usize;
            let (lines, bytes) = (tally.lines[index], tally.bytes[index]);
            if bytes == 0 {
                continue;
            }
            let counters = &mut inner.counters[slot];
            counters.lines[state][index] += u64::from(lines);
            counters.line_bytes[state][index] += bytes;
            if !dormant {
                continue;
            }
            if kind != NotificationKind::Reply {
                inner.dormant_hours[((now / 3_600_000) % 24) as usize] += u64::from(lines);
            }
            let entry = EventEntry {
                unix_ms: now,
                seq: self.next_seq(),
                slot,
                kind,
                lines,
                bytes,
            };
            push_bounded(&mut inner.events, entry, EVENT_RING);
        }
    }

    /// Count a failed connect for `host` (any transport).
    pub fn connect_failed(&self, host: &Host, error: &TransportError) {
        let slot = self.slot(host);
        let class = connect_class(error);
        let now = self.now();
        let mut inner = self.lock();
        inner.counters[slot].connect_failures[class] += 1;
        let entry = EndEntry {
            unix_ms: now,
            seq: self.next_seq(),
            slot,
            lived_ms: 0,
            idle_ms: 0,
            dormant: false,
            resumed_ms: None,
            prior_dormant_ms: 0,
            cause: EndCause::ConnectFailed,
            detail: CONNECT_CLASSES[class].to_string(),
        };
        push_bounded(&mut inner.ends, entry, END_RING);
    }

    /// Stats for one new connection to `host`, initially dormant: a pooled
    /// connection has no demand until a stream or exec claims it.
    pub fn connection(self: &Arc<Self>, host: &Host) -> Arc<ConnectionStats> {
        let slot = self.slot(host);
        let now = self.now();
        let stats = Arc::new(ConnectionStats::new(Some(Arc::clone(self)), slot, now));
        let mut inner = self.lock();
        inner.live.retain(|live| live.strong_count() > 0);
        inner.live.push(Arc::downgrade(&stats));
        stats
    }

    /// Everything recorded so far, with hosts as salted hashes.
    pub fn snapshot(&self, salt: &[u8]) -> EnergySnapshot {
        let now = self.now();
        let inner = self.lock();
        let mut ongoing = vec![(0u64, 0u32, 0u32); HOST_SLOTS + 1];
        for live in inner.live.iter().filter_map(Weak::upgrade) {
            if live.ended.load(Ordering::Acquire) || !live.established.load(Ordering::Acquire) {
                continue;
            }
            let entry = &mut ongoing[live.slot];
            entry.1 += 1;
            if live.dormant.load(Ordering::Acquire) {
                entry.0 += now.saturating_sub(live.dormant_since.load(Ordering::Acquire));
                entry.2 += 1;
            }
        }
        let name = |slot: usize| -> String {
            match inner.hosts.get(slot) {
                Some((user, host, port)) => {
                    host_hash(salt, &canonical_host(user.as_deref(), host, *port))
                }
                None => OTHER_HOST.to_string(),
            }
        };
        let hosts = (0..=HOST_SLOTS)
            .filter(|slot| *slot < inner.hosts.len() || *slot == OTHER)
            .filter(|slot| *slot != OTHER || has_any(&inner.counters[OTHER]))
            .map(|slot| {
                let c = &inner.counters[slot];
                let (dormant_ongoing, live, dormant_now) = ongoing[slot];
                HostEnergy {
                    host: name(slot),
                    connections_opened: c.opened,
                    live_connections: live,
                    dormant_connections: dormant_now,
                    dormant_ms: c.dormant_ms + dormant_ongoing,
                    notifications: NotificationKind::ALL
                        .iter()
                        .filter_map(|kind| {
                            let i = *kind as usize;
                            let counts = KindCounts {
                                kind: kind.name(),
                                dormant_lines: c.lines[DORMANT][i],
                                dormant_bytes: c.line_bytes[DORMANT][i],
                                active_lines: c.lines[ACTIVE][i],
                                active_bytes: c.line_bytes[ACTIVE][i],
                            };
                            (counts.dormant_bytes + counts.active_bytes > 0).then_some(counts)
                        })
                        .collect(),
                    wire: WireEnergy {
                        in_active: c.wire_in[ACTIVE],
                        in_dormant: c.wire_in[DORMANT],
                        out_active: c.wire_out[ACTIVE],
                        out_dormant: c.wire_out[DORMANT],
                        reads_active: c.reads[ACTIVE],
                        reads_dormant: c.reads[DORMANT],
                        payload_in_active: c.payload_in[ACTIVE],
                        payload_in_dormant: c.payload_in[DORMANT],
                        window_adjust_in: c.window_adjust_in,
                        window_adjust_out: c.window_adjust_out,
                        key_exchanges: c.kex,
                        compressed_key_exchanges: c.kex_compressed,
                    },
                    probes: ProbeEnergy {
                        quiet: c.probes[ProbeKind::Quiet as usize],
                        resume: c.probes[ProbeKind::Resume as usize],
                        while_inactive: c.probes_inactive,
                        quiet_errors: c.probe_errors[ProbeKind::Quiet as usize],
                        resume_errors: c.probe_errors[ProbeKind::Resume as usize],
                        quiet_timeouts: c.probe_timeouts[ProbeKind::Quiet as usize],
                        resume_timeouts: c.probe_timeouts[ProbeKind::Resume as usize],
                        rtt_buckets: c.rtt.to_vec(),
                    },
                    connect_failures: CONNECT_CLASSES
                        .iter()
                        .zip(c.connect_failures)
                        .filter(|(_, count)| *count > 0)
                        .map(|(class, count)| (*class, count))
                        .collect(),
                }
            })
            .collect();
        EnergySnapshot {
            instance: self.instance,
            taken_unix_ms: now,
            hosts,
            dormant_hours: inner.dormant_hours.to_vec(),
            events: inner
                .events
                .iter()
                .map(|event| NotificationEvent {
                    unix_ms: event.unix_ms,
                    seq: event.seq,
                    host: name(event.slot),
                    kind: event.kind.name(),
                    lines: event.lines,
                    bytes: event.bytes,
                })
                .collect(),
            ends: inner
                .ends
                .iter()
                .map(|end| ConnectionEnd {
                    unix_ms: end.unix_ms,
                    seq: end.seq,
                    host: name(end.slot),
                    lived_ms: end.lived_ms,
                    idle_ms: end.idle_ms,
                    dormant: end.dormant,
                    resumed_ms: end.resumed_ms,
                    prior_dormant_ms: end.prior_dormant_ms,
                    cause: end.cause.name(),
                    detail: end.detail.clone(),
                })
                .collect(),
        }
    }
}

fn has_any(counters: &HostCounters) -> bool {
    *counters != HostCounters::default()
}

fn push_bounded<T>(ring: &mut VecDeque<T>, entry: T, bound: usize) {
    if ring.len() == bound {
        ring.pop_front();
    }
    ring.push_back(entry);
}

/// Per-connection state. Detached stats (tests, transports built without
/// counters) only keep the flags.
pub struct ConnectionStats {
    energy: Option<Arc<EnergyStats>>,
    slot: usize,
    /// Serializes dormancy edges, establishment and the end record, so a
    /// dormant interval is folded exactly once.
    edges: Mutex<()>,
    dormant: AtomicBool,
    dormant_since: AtomicU64,
    /// When the connection last left dormancy (0: never dormant once established).
    active_since: AtomicU64,
    /// Length of the dormant interval that ended at `active_since`.
    prior_dormant_ms: AtomicU64,
    opened_ms: AtomicU64,
    last_read_ms: AtomicU64,
    established: AtomicBool,
    ended: AtomicBool,
    closed_locally: AtomicBool,
}

impl ConnectionStats {
    fn new(energy: Option<Arc<EnergyStats>>, slot: usize, now: u64) -> Self {
        Self {
            energy,
            slot,
            edges: Mutex::new(()),
            dormant: AtomicBool::new(true),
            dormant_since: AtomicU64::new(now),
            active_since: AtomicU64::new(0),
            prior_dormant_ms: AtomicU64::new(0),
            opened_ms: AtomicU64::new(now),
            last_read_ms: AtomicU64::new(now),
            established: AtomicBool::new(false),
            ended: AtomicBool::new(false),
            closed_locally: AtomicBool::new(false),
        }
    }

    #[cfg(test)]
    pub fn detached() -> Arc<Self> {
        Arc::new(Self::new(None, OTHER, 0))
    }

    fn edges(&self) -> MutexGuard<'_, ()> {
        self.edges
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
    }

    fn record(&self, change: impl FnOnce(&mut HostCounters, usize)) {
        if let Some(energy) = &self.energy {
            // The handshake runs without demand but is connection work, not
            // dormant traffic.
            let state = usize::from(
                self.dormant.load(Ordering::Acquire) && self.established.load(Ordering::Acquire),
            );
            change(&mut energy.lock().counters[self.slot], state);
        }
    }

    fn now(&self) -> u64 {
        self.energy.as_ref().map_or(0, |energy| energy.now())
    }

    pub fn is_dormant(&self) -> bool {
        self.dormant.load(Ordering::Acquire)
    }

    /// Mirror the connection's activity edge.
    pub fn set_dormant(&self, dormant: bool) {
        let _edges = self.edges();
        if self.is_dormant() == dormant {
            return;
        }
        let now = self.now();
        if dormant {
            // Before the flip, so a reader never pairs `dormant` with a stale start.
            self.dormant_since.store(now, Ordering::Release);
            self.dormant.store(true, Ordering::Release);
            return;
        }
        let Some(energy) = self
            .energy
            .as_ref()
            .filter(|_| self.established.load(Ordering::Acquire))
        else {
            self.dormant.store(false, Ordering::Release);
            return;
        };
        // Flip and fold in one section: a snapshot never misses the interval.
        let mut inner = energy.lock();
        self.dormant.store(false, Ordering::Release);
        if !self.ended.load(Ordering::Acquire) {
            let span = now.saturating_sub(self.dormant_since.load(Ordering::Acquire));
            self.active_since.store(now, Ordering::Release);
            self.prior_dormant_ms.store(span, Ordering::Release);
            inner.counters[self.slot].dormant_ms += span;
        }
    }

    /// Authentication succeeded: the connection counts from here.
    pub fn established(&self) {
        let _edges = self.edges();
        let now = self.now();
        self.opened_ms.store(now, Ordering::Release);
        self.last_read_ms.store(now, Ordering::Release);
        self.dormant_since.store(now, Ordering::Release);
        self.established.store(true, Ordering::Release);
        self.record(|c, _| c.opened += 1);
    }

    pub fn wire_read(&self, bytes: usize) {
        if self.energy.is_none() {
            return;
        }
        self.last_read_ms.store(self.now(), Ordering::Release);
        self.record(|c, state| {
            c.wire_in[state] += bytes as u64;
            c.reads[state] += 1;
        });
    }

    pub fn wire_written(&self, bytes: usize) {
        self.record(|c, state| c.wire_out[state] += bytes as u64);
    }

    pub fn payload(&self, bytes: usize) {
        self.record(|c, state| c.payload_in[state] += bytes as u64);
    }

    pub fn window_adjusted(&self) {
        self.record(|c, _| c.window_adjust_in += 1);
    }

    pub fn window_adjust_sent(&self) {
        self.record(|c, _| c.window_adjust_out += 1);
    }

    pub fn key_exchanged(&self, compressed: bool) {
        self.record(|c, _| {
            c.kex += 1;
            c.kex_compressed += u64::from(compressed);
        });
    }

    /// A probe was sent, or an in-flight one re-armed as a resume check
    /// (which then counts as a resume probe as well).
    pub fn probe_started(&self, kind: ProbeKind, active: bool) {
        self.record(|c, _| {
            c.probes[kind as usize] += 1;
            c.probes_inactive += u64::from(!active);
        });
    }

    pub fn probe_answered(&self, rtt: Duration) {
        let ms = u64::try_from(rtt.as_millis()).unwrap_or(u64::MAX);
        let bucket = RTT_EDGES_MS
            .iter()
            .position(|edge| ms < *edge)
            .unwrap_or(RTT_EDGES_MS.len());
        self.record(|c, _| c.rtt[bucket] += 1);
    }

    /// A probe ended the connection.
    pub fn probe_failed(&self, kind: ProbeKind, timeout: bool) {
        self.record(|c, _| {
            if timeout {
                c.probe_timeouts[kind as usize] += 1;
            } else {
                c.probe_errors[kind as usize] += 1;
            }
        });
        let resume = kind == ProbeKind::Resume;
        self.end(
            if timeout {
                EndCause::ProbeTimeout { resume }
            } else {
                EndCause::ProbeError { resume }
            },
            String::new(),
        );
    }

    /// The connection died while a probe was in flight: unless the client
    /// closed it itself, that probe failed too.
    pub fn probe_interrupted(&self, kind: ProbeKind) {
        if !self.closed_locally.load(Ordering::Acquire) {
            self.record(|c, _| c.probe_errors[kind as usize] += 1);
        }
    }

    /// The socket read failed: the first remote cause the stream sees.
    pub fn read_failed(&self, error: &std::io::Error) {
        if error.kind() == std::io::ErrorKind::UnexpectedEof {
            self.end(EndCause::RemoteEof, String::new());
        } else {
            self.end(EndCause::ReadError, format!("{:?}", error.kind()));
        }
    }

    /// Writing to the socket failed: a remote end noticed on the way out.
    pub fn write_failed(&self, error: &std::io::Error) {
        self.end(EndCause::WriteError, format!("{:?}", error.kind()));
    }

    /// Record why an established connection ended; the first cause wins.
    pub fn end(&self, cause: EndCause, detail: String) {
        let Some(energy) = &self.energy else {
            return;
        };
        let _edges = self.edges();
        if !self.established.load(Ordering::Acquire) {
            return;
        }
        let now = energy.now();
        // End and fold in one section: a snapshot never misses the interval.
        let mut inner = energy.lock();
        if self.ended.swap(true, Ordering::AcqRel) {
            return;
        }
        if cause == EndCause::LocalClose {
            self.closed_locally.store(true, Ordering::Release);
        }
        let dormant = self.is_dormant();
        let active_since = self.active_since.load(Ordering::Acquire);
        if dormant {
            let since = self.dormant_since.load(Ordering::Acquire);
            inner.counters[self.slot].dormant_ms += now.saturating_sub(since);
        }
        let entry = EndEntry {
            unix_ms: now,
            seq: energy.next_seq(),
            slot: self.slot,
            lived_ms: now.saturating_sub(self.opened_ms.load(Ordering::Acquire)),
            idle_ms: now.saturating_sub(self.last_read_ms.load(Ordering::Acquire)),
            dormant,
            resumed_ms: if dormant || active_since == 0 {
                None
            } else {
                Some(now.saturating_sub(active_since))
            },
            prior_dormant_ms: self.prior_dormant_ms.load(Ordering::Acquire),
            cause,
            detail,
        };
        push_bounded(&mut inner.ends, entry, END_RING);
    }
}

/// `user@name:port`, the string both the core and the app hash for a host.
pub fn canonical_host(user: Option<&str>, name: &str, port: u16) -> String {
    format!("{}@{name}:{port}", user.unwrap_or(""))
}

/// The first 8 hex digits of HMAC-SHA-1(salt, `host:<canonical>`).
pub fn host_hash(salt: &[u8], canonical: &str) -> String {
    salted_hash(salt, "host", canonical)
}

/// The first 8 hex digits of HMAC-SHA-1(salt, `kind:value`), shared with
/// the app so both sides name the same host alike.
pub fn salted_hash(salt: &[u8], kind: &str, value: &str) -> String {
    let mut mac = Hmac::<Sha1>::new_from_slice(salt).expect("HMAC takes keys of any size");
    mac.update(kind.as_bytes());
    mac.update(b":");
    mac.update(value.as_bytes());
    mac.finalize().into_bytes()[..4]
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

fn unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |since| {
            u64::try_from(since.as_millis()).unwrap_or(u64::MAX)
        })
}

fn unix_nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |since| u64::from(since.subsec_nanos()))
}

/// A point-in-time copy for the app. Hosts are salted hashes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EnergySnapshot {
    /// Differs per process, so the app never folds a ring entry twice.
    pub instance: u64,
    pub taken_unix_ms: u64,
    pub hosts: Vec<HostEnergy>,
    /// Dormant notification lines (replies excluded) by UTC hour.
    pub dormant_hours: Vec<u64>,
    pub events: Vec<NotificationEvent>,
    pub ends: Vec<ConnectionEnd>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostEnergy {
    pub host: String,
    pub connections_opened: u64,
    pub live_connections: u32,
    pub dormant_connections: u32,
    /// Wall time established connections spent dormant, ongoing included.
    pub dormant_ms: u64,
    /// Kinds seen at all, in [`NotificationKind::ALL`] order.
    pub notifications: Vec<KindCounts>,
    pub wire: WireEnergy,
    pub probes: ProbeEnergy,
    pub connect_failures: Vec<(&'static str, u64)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KindCounts {
    pub kind: &'static str,
    pub dormant_lines: u64,
    pub dormant_bytes: u64,
    pub active_lines: u64,
    pub active_bytes: u64,
}

/// Encrypted socket bytes and observable SSH events. Wire minus payload is
/// SSH framing plus traffic the client library answers itself (server
/// keepalives, IGNORE/DEBUG), less what compression saved.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WireEnergy {
    pub in_active: u64,
    pub in_dormant: u64,
    pub out_active: u64,
    pub out_dormant: u64,
    pub reads_active: u64,
    pub reads_dormant: u64,
    pub payload_in_active: u64,
    pub payload_in_dormant: u64,
    pub window_adjust_in: u64,
    pub window_adjust_out: u64,
    /// Initial key exchanges plus rekeys.
    pub key_exchanges: u64,
    /// Of those, the ones that negotiated compression in either direction.
    pub compressed_key_exchanges: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProbeEnergy {
    pub quiet: u64,
    pub resume: u64,
    /// Probes started while the connection was dormant (design: none).
    pub while_inactive: u64,
    pub quiet_errors: u64,
    pub resume_errors: u64,
    pub quiet_timeouts: u64,
    pub resume_timeouts: u64,
    /// Answered probes by [`RTT_EDGES_MS`] bucket.
    pub rtt_buckets: Vec<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NotificationEvent {
    pub unix_ms: u64,
    pub seq: u64,
    pub host: String,
    pub kind: &'static str,
    pub lines: u32,
    pub bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectionEnd {
    pub unix_ms: u64,
    pub seq: u64,
    pub host: String,
    pub lived_ms: u64,
    /// Time since the connection last read anything.
    pub idle_ms: u64,
    pub dormant: bool,
    /// Ended this long after leaving dormancy: found dead on return when short.
    pub resumed_ms: Option<u64>,
    /// How long it had been dormant before that return.
    pub prior_dormant_ms: u64,
    pub cause: &'static str,
    /// Disconnect reason code, I/O error kind or connect failure class.
    pub detail: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clocked() -> (Arc<EnergyStats>, Arc<AtomicU64>) {
        let now = Arc::new(AtomicU64::new(1_000_000));
        let read = Arc::clone(&now);
        let stats = Arc::new(EnergyStats::with_clock(Arc::new(move || {
            read.load(Ordering::SeqCst)
        })));
        (stats, now)
    }

    fn host(name: &str) -> Host {
        Host {
            name: name.into(),
            user: Some("alice-user".into()),
            port: Some(2222),
            allow_device_key: false,
            password_id: Some("pw-hunter2".into()),
            ..Host::default()
        }
    }

    fn tally(kind: NotificationKind, lines: u32, bytes: u64) -> LineTally {
        let mut tally = LineTally::default();
        tally.lines[kind as usize] = lines;
        tally.bytes[kind as usize] = bytes;
        tally
    }

    #[test]
    fn hash_matches_the_shared_vector_and_never_exposes_the_host() {
        // The app's EnergyHash test asserts the same digest.
        assert_eq!(
            canonical_host(Some("tim"), "mac.local", 22),
            "tim@mac.local:22"
        );
        assert_eq!(canonical_host(None, "mac.local", 22), "@mac.local:22");
        assert_eq!(
            host_hash(b"0123456789abcdef", "tim@mac.local:22"),
            salted_hash(b"0123456789abcdef", "host", "tim@mac.local:22")
        );
        assert_eq!(
            host_hash(b"0123456789abcdef", "tim@mac.local:22"),
            "bd1e61e7"
        );
        assert_ne!(
            host_hash(b"another salt....", "tim@mac.local:22"),
            host_hash(b"0123456789abcdef", "tim@mac.local:22")
        );

        let (stats, _) = clocked();
        let slot = stats.slot(&host("secret-host.example"));
        stats.lines(slot, true, &tally(NotificationKind::SessionsChanged, 1, 18));
        stats.connect_failed(&host("secret-host.example"), &TransportError::NoUser);
        let text = format!("{:?}", stats.snapshot(b"salt"));
        for secret in ["secret-host", "alice", "pw-hunter2"] {
            assert!(!text.contains(secret), "{secret} leaked: {text}");
        }
        assert!(text.contains(&host_hash(b"salt", "alice-user@secret-host.example:2222")));
    }

    #[test]
    fn host_table_is_bounded_and_keys_ignore_the_password() {
        let (stats, _) = clocked();
        let a = stats.slot(&host("a"));
        let mut other_password = host("a");
        other_password.password_id = None;
        assert_eq!(stats.slot(&other_password), a);
        let mut other_port = host("a");
        other_port.port = None;
        assert_ne!(stats.slot(&other_port), a);
        for i in 0..HOST_SLOTS * 2 {
            stats.slot(&host(&format!("h{i}")));
        }
        assert_eq!(stats.slot(&host("late")), OTHER);
        stats.lines(OTHER, false, &tally(NotificationKind::Output, 1, 10));
        let snapshot = stats.snapshot(b"s");
        assert_eq!(snapshot.hosts.len(), HOST_SLOTS + 1);
        assert_eq!(snapshot.hosts.last().unwrap().host, OTHER_HOST);
    }

    #[test]
    fn dormant_lines_feed_hours_and_a_bounded_event_ring() {
        let (stats, now) = clocked();
        let slot = stats.slot(&host("a"));
        // 05:00 UTC on day 2.
        now.store(86_400_000 + 5 * 3_600_000 + 7, Ordering::SeqCst);
        let mut mixed = tally(NotificationKind::ClientSessionChanged, 2, 80);
        mixed.lines[NotificationKind::Reply as usize] = 3;
        mixed.bytes[NotificationKind::Reply as usize] = 60;
        stats.lines(slot, true, &mixed);
        stats.lines(slot, false, &tally(NotificationKind::Output, 4, 400));
        stats.lines(slot, true, &LineTally::default());
        let snapshot = stats.snapshot(b"s");
        assert_eq!(
            snapshot.dormant_hours[5], 2,
            "replies are not notifications"
        );
        assert_eq!(snapshot.dormant_hours.iter().sum::<u64>(), 2);
        assert_eq!(snapshot.events.len(), 2, "one entry per dormant kind");
        assert_eq!(snapshot.events[0].kind, "reply");
        assert_eq!(snapshot.events[1].kind, "client-session-changed");
        assert_eq!(
            (snapshot.events[1].lines, snapshot.events[1].bytes),
            (2, 80)
        );
        assert!(snapshot.events[0].seq < snapshot.events[1].seq);
        let kinds = &snapshot.hosts[0].notifications;
        assert_eq!(kinds.len(), 3);
        let output = kinds.iter().find(|k| k.kind == "output").unwrap();
        assert_eq!(
            (
                output.active_lines,
                output.active_bytes,
                output.dormant_lines
            ),
            (4, 400, 0)
        );

        for _ in 0..EVENT_RING + 7 {
            stats.lines(slot, true, &tally(NotificationKind::SessionsChanged, 1, 18));
        }
        let snapshot = stats.snapshot(b"s");
        assert_eq!(snapshot.events.len(), EVENT_RING);
        assert!(snapshot.events.iter().all(|e| e.kind == "sessions-changed"));
    }

    #[test]
    fn connection_counts_dormant_time_wire_and_its_first_end_cause() {
        let (stats, now) = clocked();
        let connection = stats.connection(&host("a"));
        // Before authentication nothing counts as a connection end, and the
        // handshake's bytes are active work.
        connection.end(EndCause::RemoteEof, String::new());
        connection.wire_read(7);
        now.fetch_add(1_000, Ordering::SeqCst);
        connection.established();
        connection.wire_read(100);
        connection.payload(60);
        now.fetch_add(10_000, Ordering::SeqCst);
        connection.set_dormant(false);
        connection.wire_read(50);
        connection.wire_written(30);
        connection.window_adjusted();
        connection.window_adjust_sent();
        connection.key_exchanged(true);
        connection.key_exchanged(false);
        connection.set_dormant(false);
        connection.set_dormant(true);
        now.fetch_add(5_000, Ordering::SeqCst);
        let snapshot = stats.snapshot(b"s");
        let h = &snapshot.hosts[0];
        assert_eq!(
            (
                h.connections_opened,
                h.live_connections,
                h.dormant_connections
            ),
            (1, 1, 1)
        );
        assert_eq!(
            h.dormant_ms,
            10_000 + 5_000,
            "ongoing dormant time included"
        );
        assert_eq!(
            (
                h.wire.in_dormant,
                h.wire.reads_dormant,
                h.wire.payload_in_dormant
            ),
            (100, 1, 60)
        );
        assert_eq!(
            (h.wire.in_active, h.wire.out_active, h.wire.reads_active),
            (57, 30, 2)
        );
        assert_eq!(
            (
                h.wire.window_adjust_in,
                h.wire.window_adjust_out,
                h.wire.key_exchanges,
                h.wire.compressed_key_exchanges
            ),
            (1, 1, 2, 1)
        );
        assert!(snapshot.ends.is_empty());

        connection.end(EndCause::LocalClose, String::new());
        connection.end(EndCause::RemoteEof, String::new());
        now.fetch_add(5_000, Ordering::SeqCst);
        let snapshot = stats.snapshot(b"s");
        assert_eq!(snapshot.ends.len(), 1);
        let end = &snapshot.ends[0];
        assert_eq!(
            (end.cause, end.lived_ms, end.idle_ms, end.dormant),
            ("local-close", 15_000, 5_000, true)
        );
        let h = &snapshot.hosts[0];
        assert_eq!(
            (h.live_connections, h.dormant_ms),
            (0, 15_000),
            "ended connections stop accruing"
        );

        // Detached stats record nothing and never panic.
        let detached = ConnectionStats::detached();
        detached.established();
        detached.wire_read(1);
        detached.set_dormant(false);
        detached.probe_failed(ProbeKind::Quiet, true);
        assert!(!detached.is_dormant());
    }

    #[test]
    fn ends_report_a_return_after_dormancy_and_local_closes_never_fail_probes() {
        let (stats, now) = clocked();
        let connection = stats.connection(&host("a"));
        connection.established();
        now.fetch_add(60_000, Ordering::SeqCst);
        connection.set_dormant(false);
        now.fetch_add(2_000, Ordering::SeqCst);
        connection.read_failed(&std::io::Error::from(std::io::ErrorKind::UnexpectedEof));
        connection.probe_interrupted(ProbeKind::Resume);
        let local = stats.connection(&host("a"));
        local.established();
        local.end(EndCause::LocalClose, String::new());
        local.probe_interrupted(ProbeKind::Quiet);
        local.read_failed(&std::io::Error::from(std::io::ErrorKind::ConnectionReset));
        let snapshot = stats.snapshot(b"s");
        let found = &snapshot.ends[0];
        assert_eq!((found.cause, found.dormant), ("remote-eof", false));
        assert_eq!(
            (found.resumed_ms, found.prior_dormant_ms),
            (Some(2_000), 60_000)
        );
        let closed = &snapshot.ends[1];
        assert_eq!(
            (closed.cause, closed.dormant, closed.resumed_ms),
            ("local-close", true, None)
        );
        assert_eq!(snapshot.ends.len(), 2);
        let probes = &snapshot.hosts[0].probes;
        assert_eq!((probes.resume_errors, probes.quiet_errors), (1, 0));
        assert_eq!(snapshot.hosts[0].dormant_ms, 60_000);
    }

    #[test]
    fn probes_count_by_kind_with_rtt_buckets_and_failures_end_the_connection() {
        let (stats, _) = clocked();
        let connection = stats.connection(&host("a"));
        connection.established();
        connection.probe_started(ProbeKind::Quiet, true);
        connection.probe_answered(Duration::from_millis(49));
        connection.probe_started(ProbeKind::Resume, true);
        connection.probe_answered(Duration::from_millis(300));
        connection.probe_started(ProbeKind::Resume, false);
        connection.probe_answered(Duration::from_secs(60));
        connection.probe_failed(ProbeKind::Resume, true);
        connection.probe_failed(ProbeKind::Quiet, false);
        let snapshot = stats.snapshot(b"s");
        let p = &snapshot.hosts[0].probes;
        assert_eq!((p.quiet, p.resume, p.while_inactive), (1, 2, 1));
        assert_eq!(p.rtt_buckets, vec![1, 0, 0, 1, 0, 0, 1]);
        assert_eq!(
            (
                p.resume_timeouts,
                p.quiet_errors,
                p.quiet_timeouts,
                p.resume_errors
            ),
            (1, 1, 0, 0)
        );
        assert_eq!(snapshot.ends.len(), 1);
        assert_eq!(snapshot.ends[0].cause, "probe-timeout-resume");
        for (cause, name) in [
            (
                EndCause::ProbeTimeout { resume: false },
                "probe-timeout-active",
            ),
            (EndCause::ProbeError { resume: false }, "probe-error-active"),
            (EndCause::ProbeError { resume: true }, "probe-error-resume"),
            (EndCause::RemoteDisconnect, "remote-disconnect"),
            (EndCause::ReadError, "read-error"),
            (EndCause::WriteError, "write-error"),
            (EndCause::Unknown, "unknown"),
        ] {
            assert_eq!(cause.name(), name);
        }
    }

    #[test]
    fn connect_failures_are_classified_counted_and_bounded() {
        let (stats, _) = clocked();
        let io = || std::io::Error::other("x");
        let failures = [
            TransportError::AuthFailed {
                methods_tried: vec![],
                banner: None,
            },
            TransportError::CheckReauth { url: "u".into() },
            TransportError::HostKeySource(crate::hostkey::HostKeyError::Source("s".into())),
            TransportError::Unreachable {
                kind: UnreachableKind::Dns,
                source: io(),
            },
            TransportError::Unreachable {
                kind: UnreachableKind::Refused,
                source: io(),
            },
            TransportError::Unreachable {
                kind: UnreachableKind::Timeout,
                source: io(),
            },
            TransportError::Unreachable {
                kind: UnreachableKind::Reset,
                source: io(),
            },
            TransportError::Unreachable {
                kind: UnreachableKind::NetworkUnreachable,
                source: io(),
            },
            TransportError::Unreachable {
                kind: UnreachableKind::Other,
                source: io(),
            },
            TransportError::Io(io()),
            TransportError::ConnectionDead,
        ];
        for error in &failures {
            stats.connect_failed(&host("a"), error);
        }
        let snapshot = stats.snapshot(b"s");
        let classes: Vec<_> = snapshot.hosts[0]
            .connect_failures
            .iter()
            .map(|(c, n)| (*c, *n))
            .collect();
        assert_eq!(
            classes,
            vec![
                ("auth", 2),
                ("trust", 1),
                ("dns", 1),
                ("refused", 1),
                ("timeout", 1),
                ("reset", 1),
                ("network-unreachable", 1),
                ("unreachable", 1),
                ("io", 1),
                ("other", 1),
            ]
        );
        assert!(
            snapshot
                .ends
                .iter()
                .all(|end| end.cause == "connect-failed")
        );
        assert_eq!(snapshot.ends[0].detail, "auth");
        for _ in 0..END_RING {
            stats.connect_failed(&host("a"), &TransportError::NoUser);
        }
        assert_eq!(stats.snapshot(b"s").ends.len(), END_RING);
    }
}
