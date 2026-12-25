use russh::keys::HashAlg;

use super::signing::{CredentialSignError, ecdsa_blob, held_signature, signature_algorithm};

#[test]
fn a_keystore_signature_is_checked_before_it_goes_out() {
    // A keystore's Ed25519 signature is exactly 64 bytes, an RSA one signs
    // with SHA-2 only, and an ECDSA one is a well-formed DER pair. An RSA
    // key signs with the server's hash.
    assert!(held_signature(ssh_key::Algorithm::Ed25519, vec![7; 64]).is_ok());
    assert_eq!(
        held_signature(ssh_key::Algorithm::Ed25519, vec![7; 63]),
        Err(CredentialSignError::Key)
    );
    let rsa = |hash| ssh_key::Algorithm::Rsa { hash };
    assert!(held_signature(rsa(Some(HashAlg::Sha512)), vec![7; 256]).is_ok());
    assert_eq!(
        held_signature(rsa(None), vec![7; 256]),
        Err(CredentialSignError::Key)
    );
    let p256 = ssh_key::Algorithm::Ecdsa {
        curve: ssh_key::EcdsaCurve::NistP256,
    };
    // r = 0x01ff (DER keeps a high bit's sign byte), s = 0x80…: both come
    // out as SSH mpints.
    let der = [
        0x30, 0x0a, 0x02, 0x02, 0x01, 0xff, 0x02, 0x04, 0x00, 0x80, 0x00, 0x01,
    ];
    assert_eq!(
        ecdsa_blob(&der),
        Some(vec![
            0, 0, 0, 2, 0x01, 0xff, 0, 0, 0, 4, 0x00, 0x80, 0x00, 0x01
        ])
    );
    assert_eq!(
        held_signature(p256.clone(), der.to_vec()).map(|_| ()),
        Ok(())
    );
    let mut long = vec![0x30, 0x81, 0x88, 0x02, 0x42];
    long.extend([0x5a; 0x42]);
    long.extend([0x02, 0x42]);
    long.extend([0x5b; 0x42]);
    assert_eq!(
        ecdsa_blob(&long).map(|blob| blob.len()),
        Some(2 * (4 + 0x42))
    );
    let mut wider = vec![0x30, 0x82, 0x00, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02];
    assert!(ecdsa_blob(&wider).is_some());
    for broken in [
        &der[..der.len() - 1],
        &[0x31, 0x00][..],
        &[0x30, 0x83, 0, 0, 0][..],
        &[0x30, 0x03, 0x02, 0x01, 0x01][..],
        &[][..],
    ] {
        assert_eq!(ecdsa_blob(broken), None, "{broken:02x?}");
    }
    wider.push(0);
    assert_eq!(ecdsa_blob(&wider), None);
    let mut trailing = der.to_vec();
    trailing[1] += 1;
    trailing.push(0);
    assert_eq!(ecdsa_blob(&trailing), None);
    assert_eq!(
        held_signature(p256, vec![1, 2, 3]),
        Err(CredentialSignError::Key)
    );
    assert_eq!(
        signature_algorithm(rsa(None), Some(HashAlg::Sha256)),
        rsa(Some(HashAlg::Sha256))
    );
    assert_eq!(
        signature_algorithm(ssh_key::Algorithm::Ed25519, Some(HashAlg::Sha256)),
        ssh_key::Algorithm::Ed25519
    );
    assert_eq!(
        CredentialSignError::from(russh::SendError {}),
        CredentialSignError::Session
    );
}
