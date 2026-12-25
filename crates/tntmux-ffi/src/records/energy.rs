use tntmux_core::energy;

/// Energy counters (`docs/energy.md`: the sections "Notifications while dormant," "Connection
/// ends," and "Keepalive probes").
/// Hosts are salted hashes; nothing here names a host, user, or session.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergySnapshot {
    /// Differs per process: ring entries fold once per `(instance, seq)`.
    pub instance: u64,
    /// When the core took this snapshot, in Unix milliseconds.
    pub taken_unix_ms: u64,
    /// Counters grouped by host hash.
    pub hosts: Vec<EnergyHost>,
    /// Dormant notification lines (replies excluded) by UTC hour.
    pub dormant_hours: Vec<u64>,
    /// Recent notification drains while a connection was dormant.
    pub notifications: Vec<EnergyNotification>,
    /// Recent connection ends and failed connection attempts.
    pub ends: Vec<EnergyConnectionEnd>,
}

/// One host's energy counters, under its salted hash.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergyHost {
    /// The salted host hash, or `other` for the overflow group.
    pub host: String,
    /// Established connections since the core started.
    pub connections_opened: u64,
    /// Currently open connections, including dormant ones.
    pub live_connections: u32,
    /// Currently open connections without an active owner.
    pub dormant_connections: u32,
    /// Total time spent dormant across connections, including ongoing periods.
    pub dormant_ms: u64,
    /// Line and byte totals for each kind of notification seen.
    pub kinds: Vec<EnergyKindCounts>,
    /// SSH socket bytes received while active.
    pub wire_in_active: u64,
    /// SSH socket bytes received while dormant.
    pub wire_in_dormant: u64,
    /// SSH socket bytes sent while active.
    pub wire_out_active: u64,
    /// SSH socket bytes sent while dormant.
    pub wire_out_dormant: u64,
    /// Socket reads that returned bytes while active.
    pub reads_active: u64,
    /// Socket reads that returned bytes while dormant.
    pub reads_dormant: u64,
    /// Incoming SSH channel payload bytes while active.
    pub payload_in_active: u64,
    /// Incoming SSH channel payload bytes while dormant.
    pub payload_in_dormant: u64,
    /// SSH channel window adjustments received.
    pub window_adjust_in: u64,
    /// SSH channel window adjustments sent.
    pub window_adjust_out: u64,
    /// Initial SSH key exchanges and rekeys.
    pub key_exchanges: u64,
    /// Key exchanges that negotiated compression in either direction.
    #[uniffi(default = 0)]
    pub compressed_key_exchanges: u64,
    /// Keepalive probes sent after quiet time on an active connection.
    pub quiet_probes: u64,
    /// Keepalive probes started or rearmed when a connection leaves dormancy.
    pub resume_probes: u64,
    /// Probes started while dormant. A healthy run records zero.
    pub probes_while_inactive: u64,
    /// Quiet probes that failed with an error before the deadline.
    pub quiet_probe_errors: u64,
    /// Resume probes that failed with an error before the deadline.
    pub resume_probe_errors: u64,
    /// Quiet probes whose reply deadline expired.
    pub quiet_probe_timeouts: u64,
    /// Resume probes whose reply deadline expired.
    pub resume_probe_timeouts: u64,
    /// Answered probes by round trip: <50, <100, <200, <500, <1000, <5000 ms, longer.
    pub probe_rtt_buckets: Vec<u64>,
    /// Failed connection attempts grouped by cause.
    pub connect_failures: Vec<EnergyFailureCount>,
}

/// One kind of notification's lines and bytes, while dormant and while active.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergyKindCounts {
    /// The tmux control-mode notification kind.
    pub kind: String,
    /// Lines of this kind delivered while dormant.
    pub dormant_lines: u64,
    /// Bytes of this kind delivered while dormant.
    pub dormant_bytes: u64,
    /// Lines of this kind delivered while active.
    pub active_lines: u64,
    /// Bytes of this kind delivered while active.
    pub active_bytes: u64,
}

/// The number of a host's connects that failed with one failure class.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergyFailureCount {
    /// The connection failure class, such as `auth` or `timeout`.
    pub kind: String,
    /// The failed attempts in that class.
    pub count: u64,
}

/// One dormant drain of one kind of notification.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergyNotification {
    /// When the core recorded the drain, in Unix milliseconds.
    pub unix_ms: u64,
    /// This entry's sequence within the core instance.
    pub seq: u64,
    /// The salted hash of the host that sent the notification.
    pub host: String,
    /// The tmux control-mode notification kind.
    pub kind: String,
    /// Lines of this kind in the drain.
    pub lines: u32,
    /// Bytes of this kind in the drain.
    pub bytes: u64,
}

/// How and when one connection ended, or one connect failed.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct EnergyConnectionEnd {
    /// When the connection ended or the attempt failed, in Unix milliseconds.
    pub unix_ms: u64,
    /// This entry's sequence within the core instance.
    pub seq: u64,
    /// The salted hash of the host.
    pub host: String,
    /// Time since the connection was established, in milliseconds.
    pub lived_ms: u64,
    /// Time since the last read, in milliseconds.
    pub idle_ms: u64,
    /// Whether the connection was dormant when it ended.
    pub dormant: bool,
    /// Ended this long after leaving dormancy; short means found dead on return.
    pub resumed_ms: Option<u64>,
    /// Length of the dormant period that preceded the last resume.
    pub prior_dormant_ms: u64,
    /// The recorded cause, such as `local-close` or `connect-failed`.
    pub cause: String,
    /// The SSH disconnect reason code, I/O error kind, or connection failure class, when known.
    pub detail: String,
}

impl From<energy::EnergySnapshot> for EnergySnapshot {
    fn from(value: energy::EnergySnapshot) -> Self {
        Self {
            instance: value.instance,
            taken_unix_ms: value.taken_unix_ms,
            hosts: value
                .hosts
                .into_iter()
                .map(|host| EnergyHost {
                    host: host.host,
                    connections_opened: host.connections_opened,
                    live_connections: host.live_connections,
                    dormant_connections: host.dormant_connections,
                    dormant_ms: host.dormant_ms,
                    kinds: host
                        .notifications
                        .into_iter()
                        .map(|kind| EnergyKindCounts {
                            kind: kind.kind.into(),
                            dormant_lines: kind.dormant_lines,
                            dormant_bytes: kind.dormant_bytes,
                            active_lines: kind.active_lines,
                            active_bytes: kind.active_bytes,
                        })
                        .collect(),
                    wire_in_active: host.wire.in_active,
                    wire_in_dormant: host.wire.in_dormant,
                    wire_out_active: host.wire.out_active,
                    wire_out_dormant: host.wire.out_dormant,
                    reads_active: host.wire.reads_active,
                    reads_dormant: host.wire.reads_dormant,
                    payload_in_active: host.wire.payload_in_active,
                    payload_in_dormant: host.wire.payload_in_dormant,
                    window_adjust_in: host.wire.window_adjust_in,
                    window_adjust_out: host.wire.window_adjust_out,
                    key_exchanges: host.wire.key_exchanges,
                    compressed_key_exchanges: host.wire.compressed_key_exchanges,
                    quiet_probes: host.probes.quiet,
                    resume_probes: host.probes.resume,
                    probes_while_inactive: host.probes.while_inactive,
                    quiet_probe_errors: host.probes.quiet_errors,
                    resume_probe_errors: host.probes.resume_errors,
                    quiet_probe_timeouts: host.probes.quiet_timeouts,
                    resume_probe_timeouts: host.probes.resume_timeouts,
                    probe_rtt_buckets: host.probes.rtt_buckets,
                    connect_failures: host
                        .connect_failures
                        .into_iter()
                        .map(|(kind, count)| EnergyFailureCount {
                            kind: kind.into(),
                            count,
                        })
                        .collect(),
                })
                .collect(),
            dormant_hours: value.dormant_hours,
            notifications: value
                .events
                .into_iter()
                .map(|event| EnergyNotification {
                    unix_ms: event.unix_ms,
                    seq: event.seq,
                    host: event.host,
                    kind: event.kind.into(),
                    lines: event.lines,
                    bytes: event.bytes,
                })
                .collect(),
            ends: value
                .ends
                .into_iter()
                .map(|end| EnergyConnectionEnd {
                    unix_ms: end.unix_ms,
                    seq: end.seq,
                    host: end.host,
                    lived_ms: end.lived_ms,
                    idle_ms: end.idle_ms,
                    dormant: end.dormant,
                    resumed_ms: end.resumed_ms,
                    prior_dormant_ms: end.prior_dormant_ms,
                    cause: end.cause.into(),
                    detail: end.detail,
                })
                .collect(),
        }
    }
}
