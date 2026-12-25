use tntmux_core::transport::Host;

use crate::HostConfig;

#[test]
fn host_config_carries_the_permission_and_the_credential_ids() {
    for allowed in [false, true] {
        let config = HostConfig {
            allow_device_key: allowed,
            password_id: Some("host-1".into()),
            key_id: Some("key-1".into()),
            ..Default::default()
        };
        let host = Host::from(&config);
        assert_eq!(host.allow_device_key, allowed);
        assert_eq!(host.password_id.as_deref(), Some("host-1"));
        assert_eq!(host.key_id.as_deref(), Some("key-1"));
    }
    assert!(!HostConfig::default().allow_device_key);
}
