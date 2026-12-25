use std::sync::{Arc, Mutex};

use super::SignInPrompts;
use super::fixtures_tests::{CHECK_BANNER, RecordedPrompts};
use super::handler::{AuthBanners, SignInWait, offerable_sign_in};

/// Records wait ids instead of text.
#[derive(Default)]
struct WaitIds(Mutex<Vec<(&'static str, u64)>>);

impl SignInPrompts for WaitIds {
    fn required(&self, wait: u64, _host: &str, _port: u16, _user: &str, _url: &str) {
        self.0.lock().unwrap().push(("required", wait));
    }
    fn finished(&self, wait: u64) {
        self.0.lock().unwrap().push(("finished", wait));
    }
}

#[test]
fn sign_in_link_is_reported_on_arrival_and_kept_past_the_failure_notice() {
    let prompts = Arc::new(RecordedPrompts::default());
    let banners = AuthBanners::new(Some(prompts.clone()), ("devbox".into(), 22, "dev".into()));
    {
        let _wait = SignInWait(&banners);
        banners.received("Welcome\n");
        assert!(prompts.events().is_empty());
        banners.received(CHECK_BANNER);
        assert_eq!(
            prompts.events(),
            vec!["required dev@devbox:22 https://login.tailscale.com/a/abc123def"]
        );
        // tailssh's notice when the hold fails must not erase the link.
        banners.received("failed to fetch next SSH action: context deadline exceeded\n");
    }
    assert_eq!(
        banners.sign_in().as_deref(),
        Some("https://login.tailscale.com/a/abc123def")
    );
    assert_eq!(
        banners.last().as_deref(),
        Some("failed to fetch next SSH action: context deadline exceeded\n")
    );
    assert_eq!(prompts.events().len(), 2);
    assert_eq!(prompts.events()[1], "finished");
    // The end is reported once, and a banner after it is not offered.
    drop(SignInWait(&banners));
    banners.received(CHECK_BANNER);
    assert_eq!(prompts.events().len(), 2);
    assert_eq!(
        banners.sign_in().as_deref(),
        Some("https://login.tailscale.com/a/abc123def")
    );
}

#[test]
fn each_connect_reports_its_own_wait_so_ends_cannot_cross() {
    let prompts = Arc::new(WaitIds::default());
    let first = AuthBanners::new(Some(prompts.clone()), ("devbox".into(), 22, "dev".into()));
    let second = AuthBanners::new(Some(prompts.clone()), ("devbox".into(), 22, "dev".into()));
    first.received(CHECK_BANNER);
    second.received(CHECK_BANNER);
    first.end();
    second.end();
    let (a, b) = (first.wait, second.wait);
    assert!(b > a);
    assert_eq!(
        *prompts.0.lock().unwrap(),
        vec![
            ("required", a),
            ("required", b),
            ("finished", a),
            ("finished", b)
        ]
    );
}

#[test]
fn only_a_plain_https_tailscale_link_is_offered() {
    let offered = |banner: &str| {
        let prompts = Arc::new(RecordedPrompts::default());
        let banners = AuthBanners::new(Some(prompts.clone()), ("h".into(), 22, "u".into()));
        banners.received(banner);
        assert!(banners.sign_in().is_some(), "{banner}");
        !prompts.events().is_empty()
    };
    assert!(offered(CHECK_BANNER));
    assert!(offered(
        "# Tailscale SSH requires an additional check.\n# To authenticate, visit: https://ctl.example:8443/a/1\n"
    ));
    for (link, expected) in [
        ("https://login.tailscale.com@evil.example/a/1", false),
        ("https://login.tailscale.com%40evil.example/a/1", false),
        ("https://login.tailscale.com\\@evil.example/a/1", false),
        // A non-ASCII look-alike, raw: refused. Its punycode form names itself.
        ("https://l\u{043e}gin.example/a/1", false),
        ("https://xn--lgin-ue2a.example/a/1", true),
    ] {
        let banner = format!("# Tailscale SSH: to authenticate, visit: {link}\n");
        assert_eq!(offered(&banner), expected, "{link}");
    }
    // A non-Tailscale prompt is kept for the error but never offered.
    assert!(!offered("To authenticate, visit https://sso.example/a/1\n"));
    assert!(!offerable_sign_in("Tailscale", "https://"));
}

#[test]
fn plain_http_link_is_kept_for_the_error_but_never_offered() {
    let prompts = Arc::new(RecordedPrompts::default());
    let banners = AuthBanners::new(Some(prompts.clone()), ("devbox".into(), 22, "dev".into()));
    {
        let _wait = SignInWait(&banners);
        banners.received("# Tailscale SSH check: visit http://login.example/a/1\n");
    }
    assert_eq!(
        banners.sign_in().as_deref(),
        Some("http://login.example/a/1")
    );
    assert!(prompts.events().is_empty());
}
