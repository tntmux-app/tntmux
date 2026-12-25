//! Waits for tests that drive a real tmux, a real process, or a real socket. These run on their own clocks, which
//! tokio's paused clock can't drive, so a test checks on them in real time, as briefly as it can.

use std::time::{Duration, Instant};

/// How often [`poll`] checks.
const STEP: Duration = Duration::from_millis(50);

/// Checks `probe` every 50 ms until it gives a value, for at most `limit`.
pub fn poll<T>(limit: Duration, mut probe: impl FnMut() -> Option<T>) -> Option<T> {
    let deadline = Instant::now() + limit;
    loop {
        if let Some(value) = probe() {
            return Some(value);
        }
        let now = Instant::now();
        if now >= deadline {
            return None;
        }
        #[expect(
            clippy::disallowed_methods,
            reason = "what the probe checks runs on its own clock, which tokio's paused clock can't drive"
        )]
        std::thread::sleep(STEP.min(deadline - now));
    }
}

/// The first value `probe` gives, which fails the test if `limit` passes first.
pub fn eventually<T>(what: &str, limit: Duration, probe: impl FnMut() -> Option<T>) -> T {
    poll(limit, probe).unwrap_or_else(|| panic!("timed out after {limit:?} waiting for {what}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn poll_gives_the_first_value() {
        let mut checks = 0;
        let value = poll(Duration::from_secs(5), || {
            checks += 1;
            (checks == 3).then_some(checks)
        });
        assert_eq!(Some(3), value);
    }

    #[test]
    fn poll_gives_up_at_its_limit() {
        let started = Instant::now();
        assert_eq!(None::<()>, poll(Duration::from_millis(120), || None));
        assert!(started.elapsed() >= Duration::from_millis(120));
    }

    #[test]
    #[should_panic(expected = "waiting for the condition")]
    fn eventually_fails_at_its_limit() {
        eventually::<()>("the condition", Duration::ZERO, || None);
    }
}
