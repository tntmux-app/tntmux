use std::sync::Arc;
use std::time::Duration;

use tokio::sync::{oneshot, watch};
use tokio::time::Instant;

use super::channel::STREAM_STALL_TIMEOUT;
use super::fixtures_tests::energy_connection;
use super::heartbeat::{ActivityDemand, KEEPALIVE_INTERVAL, KEEPALIVE_TIMEOUT, heartbeat};

#[test]
fn keepalive_bound_is_under_the_plan_bar() {
    let bound = KEEPALIVE_INTERVAL + KEEPALIVE_TIMEOUT;
    assert!(
        bound < Duration::from_secs(60),
        "PLAN 7.2 bar: worst-case detection {bound:?} must be < 60 s"
    );
    // The 15 s interval: if this drifts, update the docs that
    // quote the 45 s bound with the constant.
    assert_eq!(KEEPALIVE_INTERVAL, Duration::from_secs(15));
    assert_eq!(bound, Duration::from_secs(45));
    assert!(bound + STREAM_STALL_TIMEOUT < Duration::from_secs(60));
}

#[test]
fn heartbeat_demand_aggregates_owners_and_temporary_work() {
    let demand = Arc::new(ActivityDemand::new());
    assert!(
        !demand.state.borrow().active,
        "browsing-only pools start idle"
    );
    demand.set(1, false);
    assert!(!demand.state.borrow().active);
    demand.set(2, true);
    demand.set(1, false);
    assert!(
        demand.state.borrow().active,
        "hidden actor cannot silence another actor"
    );
    demand.remove(2);
    assert!(!demand.state.borrow().active);
    let one = demand.temporary();
    let two = demand.temporary();
    assert!(demand.state.borrow().active);
    drop(one);
    assert!(demand.state.borrow().active);
    drop(two);
    assert!(!demand.state.borrow().active);
    demand.remove(1);
    assert!(
        !demand.state.borrow().active,
        "the last actor's exit must not leave probing on"
    );
}

fn start_heartbeat(
    demand: &Arc<ActivityDemand>,
) -> (
    tntmux_testkit::TestTask<bool>,
    tokio::sync::mpsc::Receiver<oneshot::Sender<bool>>,
    watch::Sender<bool>,
) {
    // The heartbeat waits on each probe's reply before it sends the next.
    let (requests, replies) = tokio::sync::mpsc::channel(1);
    let (disconnected, closed_rx) = watch::channel(false);
    let activity = Arc::clone(demand);
    let worker = tntmux_testkit::spawn(heartbeat(
        move || {
            let (reply, result) = oneshot::channel();
            requests.try_send(reply).unwrap();
            async { result.await.unwrap_or(false) }
        },
        activity,
        closed_rx,
    ));
    (worker, replies, disconnected)
}

async fn advance(seconds: u64) {
    tokio::time::advance(Duration::from_secs(seconds)).await;
    tokio::task::yield_now().await;
}

#[tokio::test(start_paused = true)]
async fn heartbeat_active_cadence_and_45_second_loss_bound() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, true);
    let (worker, mut probes, _closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    advance(14).await;
    assert!(probes.try_recv().is_err());
    advance(1).await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    let lost_at = Instant::now();
    advance(15).await;
    let _unanswered = probes.try_recv().unwrap();
    advance(29).await;
    assert!(!worker.is_finished());
    assert!(
        probes.try_recv().is_err(),
        "only one unanswered ping may be queued"
    );
    advance(1).await;
    assert!(worker.await);
    assert_eq!(lost_at.elapsed(), Duration::from_secs(45));
}

#[tokio::test(start_paused = true)]
async fn heartbeat_hidden_has_no_probes_and_resume_checks_immediately() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, false);
    let (worker, mut probes, closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    advance(3600).await;
    assert!(probes.try_recv().is_err(), "zero idle probes per hour");
    assert!(!worker.is_finished());
    demand.set(1, true);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    demand.set(1, false);
    tokio::task::yield_now().await;
    advance(3600).await;
    assert!(probes.try_recv().is_err());
    closed.send_replace(true);
    assert!(
        !worker.await,
        "idle disconnect stops the worker without a timer"
    );
}

#[tokio::test(start_paused = true)]
async fn heartbeat_reuses_inflight_ping_across_hide_resume_with_bounded_failure() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, true);
    let (worker, mut probes, _closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    let _unanswered = probes.try_recv().unwrap();
    demand.set(1, false);
    tokio::task::yield_now().await;
    advance(3600).await;
    assert!(!worker.is_finished(), "idle time does not expire the probe");
    demand.set(1, true);
    tokio::task::yield_now().await;
    assert!(
        probes.try_recv().is_err(),
        "resume reuses the one pending ping"
    );
    advance(29).await;
    assert!(!worker.is_finished());
    advance(1).await;
    assert!(worker.await, "resume retains the 30s failure deadline");
}

#[tokio::test(start_paused = true)]
async fn heartbeat_coalesced_resume_is_not_lost_and_ping_error_is_terminal() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, true);
    let (worker, mut probes, _closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    demand.set(1, false);
    demand.set(1, true);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(false).unwrap();
    assert!(worker.await);
}

#[tokio::test(start_paused = true)]
async fn heartbeat_disconnect_cancels_a_pending_probe() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, true);
    let (worker, mut probes, closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    let reply = probes.try_recv().unwrap();
    closed.send_replace(true);
    assert!(!worker.await);
    assert!(
        reply.send(true).is_err(),
        "inflight probe is dropped on disconnect"
    );
    assert!(probes.try_recv().is_err());
}

#[tokio::test(start_paused = true)]
async fn heartbeat_received_traffic_defers_probes_until_quiet_but_not_on_resume() {
    let demand = Arc::new(ActivityDemand::new());
    demand.set(1, true);
    let (worker, mut probes, closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    // Continuous terminal output (including echoed input) is already
    // proof of life; do not add a probe every 15 s over that traffic.
    for _ in 0..4 {
        advance(10).await;
        demand.received();
        assert!(probes.try_recv().is_err());
    }
    advance(14).await;
    assert!(probes.try_recv().is_err());
    advance(1).await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    demand.received();
    demand.set(1, false);
    demand.set(1, true);
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    closed.send_replace(true);
    assert!(!worker.await);
}

#[tokio::test(start_paused = true)]
async fn heartbeat_browsing_guard_goes_idle_but_live_stream_keeps_loss_detection() {
    let demand = Arc::new(ActivityDemand::new());
    let (worker, mut probes, _closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    let command = demand.temporary();
    tokio::task::yield_now().await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    drop(command);
    tokio::task::yield_now().await;
    advance(3600).await;
    assert!(
        probes.try_recv().is_err(),
        "a listed-only host never keeps idle probing"
    );
    assert!(!demand.state.borrow().active);
    // The same guard moves into an unmanaged stream's pump instead of
    // ending with open_stream. Hidden actors cannot silence that stream.
    let live_stream = demand.temporary();
    demand.set(1, false);
    tokio::task::yield_now().await;
    let _unanswered = probes.try_recv().unwrap();
    advance(29).await;
    assert!(!worker.is_finished());
    advance(1).await;
    assert!(
        worker.await,
        "a silent live unmanaged stream still fails within 30s"
    );
    drop(live_stream);
    assert!(!demand.state.borrow().active);
}

#[tokio::test(start_paused = true)]
async fn heartbeat_records_probe_kinds_round_trips_and_its_failure_cause() {
    let (energy, stats) = energy_connection();
    let demand = Arc::new(ActivityDemand::with_stats(stats));
    demand.set(1, true);
    let (worker, mut probes, _closed) = start_heartbeat(&demand);
    tokio::task::yield_now().await;
    // The first probe is the activation check, answered after 120 ms.
    let resume = probes.try_recv().unwrap();
    tokio::time::advance(Duration::from_millis(120)).await;
    resume.send(true).unwrap();
    tokio::task::yield_now().await;
    advance(15).await;
    probes.try_recv().unwrap().send(true).unwrap();
    tokio::task::yield_now().await;
    // A quiet probe still in flight across hide/resume becomes a resume
    // check; its round trip counts from the resume, not the hour hidden.
    advance(15).await;
    let in_flight = probes.try_recv().unwrap();
    demand.set(1, false);
    tokio::task::yield_now().await;
    advance(3600).await;
    demand.set(1, true);
    tokio::task::yield_now().await;
    tokio::time::advance(Duration::from_millis(70)).await;
    in_flight.send(true).unwrap();
    tokio::task::yield_now().await;
    assert!(
        probes.try_recv().is_err(),
        "the re-armed probe was not repeated"
    );
    demand.set(1, false);
    tokio::task::yield_now().await;
    demand.set(1, true);
    tokio::task::yield_now().await;
    let _unanswered = probes.try_recv().unwrap();
    advance(30).await;
    assert!(worker.await);

    let snapshot = energy.snapshot(b"salt");
    let probes = &snapshot.hosts[0].probes;
    // The re-armed quiet probe also counts as a resume check.
    assert_eq!(
        (probes.quiet, probes.resume, probes.while_inactive),
        (2, 3, 0)
    );
    assert_eq!(probes.rtt_buckets, vec![1, 1, 1, 0, 0, 0, 0]);
    assert_eq!((probes.resume_timeouts, probes.quiet_timeouts), (1, 0));
    assert_eq!(snapshot.ends.len(), 1);
    assert_eq!(snapshot.ends[0].cause, "probe-timeout-resume");
    assert!(!snapshot.ends[0].dormant);
}
