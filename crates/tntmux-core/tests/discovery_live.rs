//! Live-tailnet smoke for discovery: `parse_status` must
//! understand what the real `tailscale status --json` on this box
//! prints, since fixtures can drift and the actual `tailscale` command is
//! the contract.
//!
//! `#[ignore]`d like the other live tests: it runs with `--include-ignored`
//! and `TNTMUX_TEST_HOST`, which says this machine is on the tailnet and
//! that host is a peer, and fails without it.

use tntmux_core::discovery::parse_status;

#[test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
fn real_tailscale_status_parses_and_contains_the_test_host() {
    let host = std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host");

    let out = match std::process::Command::new("tailscale")
        .args(["status", "--json"])
        .output()
    {
        Ok(out) if out.status.success() => out,
        Ok(out) => panic!(
            "tailscale status --json failed: {}",
            String::from_utf8_lossy(&out.stderr)
        ),
        Err(e) => {
            // Gate host set but no `tailscale` command here (for example, a
            // container reaching the tailnet via subnet routing): nothing to
            // smoke.
            eprintln!("SKIPPED: tailscale binary not runnable: {e}");
            return;
        }
    };

    let json = String::from_utf8(out.stdout).expect("tailscale JSON must be UTF-8");
    let peers = parse_status(&json).expect("real tailscale JSON must parse");
    assert!(
        peers.iter().any(|p| p.online),
        "no online peers parsed from a live tailnet"
    );
    let peer = peers
        .iter()
        .find(|p| p.name == host)
        .unwrap_or_else(|| panic!("test host {host:?} not among parsed peers"));
    assert!(
        peer.dns_name.starts_with(&format!("{host}.")),
        "dns_name {:?} does not extend the short label",
        peer.dns_name
    );
    assert!(
        !peer.dns_name.ends_with('.'),
        "trailing dot not stripped: {:?}",
        peer.dns_name
    );
}
