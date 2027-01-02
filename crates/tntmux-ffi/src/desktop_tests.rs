use std::path::PathBuf;

use tntmux_core::discovery::{DiscoveryError, Peer, TailscaleDiscovery};
use tntmux_core::hostkey::{HostKey, TrustSource, VerifyOutcome};
use tntmux_core::transport::{Host, TransportError};

use crate::desktop::{build_desktop_verifier, map_discovery_error};
use crate::{
    DesktopCoreConfig, HostConfig, HostKeyTrustSource, RetryClass, TailscalePeer, TntmuxCore,
    TntmuxError, parse_ssh_config,
};

const KEY_A: &str =
    "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIB3faJVLBInJmVX5wFSJDVwCPdb0h5rq/hUZKPvOu5DK key-a";
const KEY_B: &str =
    "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJl0dPYnPk0aAf+ln1t4YePLdSvufE4CQrTgFAMPS4X key-b";

#[test]
fn desktop_core_construction_verifier_precedence_and_ssh_config_export() {
    let dir = std::env::temp_dir().join(format!(
        "tntmux-ffi-desktop-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    let user_kh = dir.join("known_hosts");
    let app_pins = dir.join("host_pins");
    let ssh_cfg = dir.join("config");
    std::fs::write(&user_kh, format!("@revoked rev.example {KEY_A}\n")).unwrap();
    std::fs::write(
        &app_pins,
        format!("rev.example {KEY_A}\npin.example {KEY_A}\n"),
    )
    .unwrap();
    std::fs::write(
        &ssh_cfg,
        "Host macbox\n  HostName mac.internal\n  User tim\n  Port 2222\n  IdentityAgent ~/agent.sock\n",
    )
    .unwrap();

    // ChainVerifier + unified KnownHostsVerifier preserves @revoked precedence and trust sources.
    let verifier = build_desktop_verifier(
        vec![user_kh.display().to_string()],
        Some(app_pins.display().to_string()),
        false,
    );
    let key_a = HostKey::from_openssh(KEY_A).unwrap();
    let key_b = HostKey::from_openssh(KEY_B).unwrap();
    assert_eq!(
        verifier.verify("rev.example", 22, &key_a).unwrap(),
        VerifyOutcome::Revoked {
            source: TrustSource::KnownHosts,
        }
    );
    assert!(matches!(
        verifier.verify("pin.example", 22, &key_b).unwrap(),
        VerifyOutcome::Mismatch {
            source: TrustSource::AppPinStore,
            ..
        }
    ));
    // Enabling tailnet verifier constructs ChainVerifier cleanly.
    let _chain = build_desktop_verifier(
        vec![user_kh.display().to_string()],
        Some(app_pins.display().to_string()),
        true,
    );

    let core = TntmuxCore::new_desktop(DesktopCoreConfig {
        known_hosts_files: vec![user_kh.display().to_string()],
        host_pins_file: Some(app_pins.display().to_string()),
        enable_tailnet_verifier: true,
    })
    .unwrap();
    assert_eq!(
        core.list_host_pins("pin.example".into(), 22).unwrap().len(),
        1
    );

    // Discovery via custom stub proves caching & error mapping through core's runtime.
    let missing = TailscaleDiscovery::with_binary("tntmux-nonexistent-tailscale");
    assert!(matches!(
        core.discover_peers_with(&missing),
        Err(TntmuxError::Connect {
            retry: RetryClass::Transient
        })
    ));
    // Calling the public method either succeeds (if tailscale runs) or returns Connect/Protocol.
    let _ = core.discover_tailscale_peers();
    core.shutdown();
    assert!(matches!(
        core.discover_tailscale_peers(),
        Err(TntmuxError::Closed { .. })
    ));

    // SSH config parser FFI export maps fields, expands ~, and rejects unreadable root paths.
    let hosts = parse_ssh_config(
        ssh_cfg.display().to_string(),
        Some(dir.display().to_string()),
    )
    .unwrap();
    assert_eq!(hosts.len(), 1);
    assert_eq!(hosts[0].alias, "macbox");
    assert_eq!(hosts[0].hostname.as_deref(), Some("mac.internal"));
    assert_eq!(hosts[0].user.as_deref(), Some("tim"));
    assert_eq!(hosts[0].port, Some(2222));
    assert_eq!(
        hosts[0].identity_agent.as_deref(),
        Some(
            PathBuf::from(&dir)
                .join("agent.sock")
                .to_string_lossy()
                .as_ref()
        )
    );
    assert!(matches!(
        parse_ssh_config(dir.display().to_string(), None),
        Err(TntmuxError::Internal {
            retry: RetryClass::NeedsUser
        })
    ));

    // HostConfig propagates identity_agent into Core Host on desktop builds.
    let cfg = HostConfig {
        name: "mac.internal".into(),
        identity_agent: Some("/tmp/1p.sock".into()),
        ..HostConfig::default()
    };
    assert_eq!(
        Host::from(&cfg).identity_agent.as_deref(),
        Some("/tmp/1p.sock")
    );

    // Trust-source mapping covers all three sources.
    assert_eq!(
        HostKeyTrustSource::from(TrustSource::Tailnet),
        HostKeyTrustSource::Tailnet
    );
    assert_eq!(
        HostKeyTrustSource::from(TrustSource::KnownHosts),
        HostKeyTrustSource::KnownHosts
    );
    assert_eq!(
        HostKeyTrustSource::from(TrustSource::AppPinStore),
        HostKeyTrustSource::AppPinStore
    );

    // Discovery mapping and Peer conversion.
    let peer = TailscalePeer::from(Peer {
        name: "devbox".into(),
        dns_name: "devbox.tail.ts.net".into(),
        online: true,
        os: "linux".into(),
        tags: vec!["tag:dev".into()],
        shared: false,
    });
    assert_eq!(peer.name, "devbox");
    assert!(matches!(
        map_discovery_error(DiscoveryError::Unavailable("missing".into())),
        TntmuxError::Connect {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        map_discovery_error(DiscoveryError::Malformed("bad".into())),
        TntmuxError::Protocol {
            retry: RetryClass::Transient
        }
    ));

    // Error mapping carries trust source on desktop builds.
    let mapped = crate::errors::map_error(tntmux_core::client::CoreError::Transport(
        TransportError::HostKeyMismatch {
            host: "devbox".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            expected: vec!["SHA256:a".into()],
            got: "SHA256:b".into(),
            source: TrustSource::Tailnet,
        },
    ));
    assert!(matches!(
        mapped,
        TntmuxError::HostKeyMismatch {
            source: HostKeyTrustSource::Tailnet,
            ..
        }
    ));

    std::fs::remove_dir_all(dir).ok();
}
