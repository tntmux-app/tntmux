//! Android's writable TOFU pin store.
//!
//! Parsing and mutation live beside [`KnownHostsVerifier`] so foreign callers
//! never need to interpret or construct `known_hosts` data themselves.

use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
#[cfg(unix)]
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use super::{FirstContact, HostKey};

const MAX_STORE_BYTES: usize = 1024 * 1024;
const MAX_HOST_BYTES: usize = 512;
const MAX_KEY_BYTES: usize = 16 * 1024;
static NEXT_TEMP: AtomicU64 = AtomicU64::new(1);
// The app deliberately shares one store instance, but the core/FFI contract
// also permits multiple facades to name the same file. Serialize all process-
// local mutations so those callers cannot lose each other's atomic updates.
static MUTATION: Mutex<()> = Mutex::new(());

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostPin {
    pub host: String,
    pub port: u16,
    pub algorithm: String,
    pub fingerprint_sha256: String,
    pub pinned_on: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PinStoreError {
    Unavailable(String),
    Invalid(String),
    TooLarge,
    Changed,
}

impl std::fmt::Display for PinStoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Unavailable(message) => write!(f, "pin store unavailable: {message}"),
            Self::Invalid(message) => write!(f, "invalid pin: {message}"),
            Self::TooLarge => write!(f, "pin store exceeds {MAX_STORE_BYTES} bytes"),
            Self::Changed => write!(f, "pin changed before it could be removed"),
        }
    }
}

impl std::error::Error for PinStoreError {}

/// One explicitly writable `known_hosts` file. Mutations are serialized and
/// replace the file atomically; unrelated/malformed lines are preserved.
pub struct HostPinStore {
    path: PathBuf,
}

impl HostPinStore {
    pub fn new(path: PathBuf) -> Result<Self, PinStoreError> {
        if path.as_os_str().is_empty() || path.file_name().is_none() {
            return Err(PinStoreError::Invalid("store path must name a file".into()));
        }
        Ok(Self { path })
    }

    /// Append an Unknown verifier result after rebinding its key material to
    /// every displayed value. Returns `true` only when a new line was written.
    pub fn accept(&self, contact: &FirstContact, pinned_on: &str) -> Result<bool, PinStoreError> {
        validate_host(&contact.host)?;
        validate_date(pinned_on)?;
        if contact.port == 0 {
            return Err(PinStoreError::Invalid("port must be non-zero".into()));
        }
        if contact.public_key_openssh.len() > MAX_KEY_BYTES
            || contact.public_key_openssh.contains(['\r', '\n', '\0'])
        {
            return Err(PinStoreError::Invalid("public key is not one line".into()));
        }
        let key = HostKey::from_openssh(&contact.public_key_openssh)
            .map_err(|error| PinStoreError::Invalid(error.to_string()))?;
        if key.algorithm() != contact.algorithm {
            return Err(PinStoreError::Invalid(
                "algorithm does not match public key".into(),
            ));
        }
        if key.fingerprint_sha256() != contact.fingerprint_sha256 {
            return Err(PinStoreError::Invalid(
                "fingerprint does not match public key".into(),
            ));
        }
        let canonical_key = key
            .to_openssh()
            .map_err(|error| PinStoreError::Invalid(error.to_string()))?;
        let host_token = canonical_host(&contact.host, contact.port);
        let line = format!("{host_token} {canonical_key} {pinned_on}");

        let _guard = MUTATION
            .lock()
            .map_err(|_| PinStoreError::Unavailable("mutation lock poisoned".into()))?;
        let mut bytes = self.read_bytes()?;
        let text = utf8_store(&bytes)?;
        if parsed_lines(text).any(|parsed| {
            parsed.host_token == host_token
                && parsed.algorithm == contact.algorithm
                && parsed.fingerprint_sha256 == contact.fingerprint_sha256
        }) {
            return Ok(false);
        }
        if parsed_lines(text)
            .any(|parsed| parsed.host_token == host_token && parsed.algorithm == contact.algorithm)
        {
            return Err(PinStoreError::Invalid(
                "a different key is already pinned for this host and algorithm".into(),
            ));
        }
        let added = line.len() + usize::from(!bytes.is_empty()) + 1;
        if bytes.len().saturating_add(added) > MAX_STORE_BYTES {
            return Err(PinStoreError::TooLarge);
        }
        if !bytes.is_empty() && !bytes.ends_with(b"\n") {
            bytes.push(b'\n');
        }
        bytes.extend_from_slice(line.as_bytes());
        bytes.push(b'\n');
        self.atomic_replace(&bytes)?;
        Ok(true)
    }

    pub fn list(&self, host: &str, port: u16) -> Result<Vec<HostPin>, PinStoreError> {
        validate_host(host)?;
        if port == 0 {
            return Err(PinStoreError::Invalid("port must be non-zero".into()));
        }
        let token = canonical_host(host, port);
        let bytes = self.read_bytes()?;
        let mut pins = parsed_lines(utf8_store(&bytes)?)
            .filter(|parsed| parsed.host_token == token && parsed.marker.is_none())
            .map(|parsed| HostPin {
                host: host.to_string(),
                port,
                algorithm: parsed.algorithm,
                fingerprint_sha256: parsed.fingerprint_sha256,
                pinned_on: parsed.comment,
            })
            .collect::<Vec<_>>();
        pins.sort_by(|a, b| {
            a.algorithm
                .cmp(&b.algorithm)
                .then(a.fingerprint_sha256.cmp(&b.fingerprint_sha256))
        });
        pins.dedup();
        Ok(pins)
    }

    /// Remove exactly the pin the settings confirmation displayed. A changed
    /// or missing line is reported rather than broadening the deletion.
    pub fn remove(&self, pin: &HostPin) -> Result<(), PinStoreError> {
        validate_host(&pin.host)?;
        if pin.port == 0 {
            return Err(PinStoreError::Invalid("port must be non-zero".into()));
        }
        let token = canonical_host(&pin.host, pin.port);
        let _guard = MUTATION
            .lock()
            .map_err(|_| PinStoreError::Unavailable("mutation lock poisoned".into()))?;
        let bytes = self.read_bytes()?;
        let text = std::str::from_utf8(&bytes)
            .map_err(|_| PinStoreError::Unavailable("store is not UTF-8".into()))?;
        let mut removed = false;
        let mut output = Vec::with_capacity(bytes.len());
        for raw in text.split_inclusive('\n') {
            let line = raw.strip_suffix('\n').unwrap_or(raw);
            let line = line.strip_suffix('\r').unwrap_or(line);
            let parsed = parse_line(line);
            let matches = parsed.as_ref().is_some_and(|parsed| {
                parsed.marker.is_none()
                    && parsed.host_token == token
                    && parsed.algorithm == pin.algorithm
                    && parsed.fingerprint_sha256 == pin.fingerprint_sha256
                    && parsed.comment == pin.pinned_on
            });
            if matches {
                removed = true;
            } else {
                output.extend_from_slice(raw.as_bytes());
            }
        }
        if !removed {
            return Err(PinStoreError::Changed);
        }
        self.atomic_replace(&output)
    }

    fn read_bytes(&self) -> Result<Vec<u8>, PinStoreError> {
        let metadata = match fs::symlink_metadata(&self.path) {
            Ok(metadata) => Some(metadata),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(error) => return Err(io_error("inspect", &self.path, error)),
        };
        if let Some(metadata) = &metadata {
            if metadata.file_type().is_symlink() || !metadata.is_file() {
                return Err(PinStoreError::Unavailable(
                    "destination is not a regular file".into(),
                ));
            }
            if metadata.len() > MAX_STORE_BYTES as u64 {
                return Err(PinStoreError::TooLarge);
            }
        } else {
            return Ok(Vec::new());
        }
        let file = File::open(&self.path).map_err(|e| io_error("open", &self.path, e))?;
        let opened = file
            .metadata()
            .map_err(|e| io_error("inspect open file", &self.path, e))?;
        if !opened.is_file() {
            return Err(PinStoreError::Unavailable(
                "destination changed while it was opened".into(),
            ));
        }
        #[cfg(unix)]
        if metadata.as_ref().is_some_and(|inspected| {
            inspected.dev() != opened.dev() || inspected.ino() != opened.ino()
        }) {
            return Err(PinStoreError::Unavailable(
                "destination changed while it was opened".into(),
            ));
        }
        if opened.len() > MAX_STORE_BYTES as u64 {
            return Err(PinStoreError::TooLarge);
        }
        let mut bytes = Vec::new();
        file.take((MAX_STORE_BYTES + 1) as u64)
            .read_to_end(&mut bytes)
            .map_err(|e| io_error("read", &self.path, e))?;
        if bytes.len() > MAX_STORE_BYTES {
            return Err(PinStoreError::TooLarge);
        }
        Ok(bytes)
    }

    fn atomic_replace(&self, bytes: &[u8]) -> Result<(), PinStoreError> {
        self.atomic_replace_with(
            bytes,
            || Ok(()),
            |parent| {
                File::open(parent)
                    .and_then(|directory| directory.sync_all())
                    .map_err(|error| io_error("sync directory", parent, error))
            },
        )
    }

    fn atomic_replace_with<BeforeRename, SyncDirectory>(
        &self,
        bytes: &[u8],
        before_rename: BeforeRename,
        sync_directory: SyncDirectory,
    ) -> Result<(), PinStoreError>
    where
        BeforeRename: FnOnce() -> Result<(), PinStoreError>,
        SyncDirectory: FnOnce(&Path) -> Result<(), PinStoreError>,
    {
        if bytes.len() > MAX_STORE_BYTES {
            return Err(PinStoreError::TooLarge);
        }
        let parent = self.path.parent().ok_or_else(|| {
            PinStoreError::Invalid("store path must have a parent directory".into())
        })?;
        let metadata = fs::metadata(parent).map_err(|e| io_error("inspect", parent, e))?;
        if !metadata.is_dir() {
            return Err(PinStoreError::Unavailable(
                "store parent is not a directory".into(),
            ));
        }
        let mut temp = None;
        for _ in 0..32 {
            let suffix = NEXT_TEMP.fetch_add(1, Ordering::Relaxed);
            let path = parent.join(format!(
                ".{}.{}.{}.tmp",
                self.path
                    .file_name()
                    .and_then(|name| name.to_str())
                    .unwrap_or("host_pins"),
                std::process::id(),
                suffix
            ));
            let mut options = OpenOptions::new();
            options.write(true).create_new(true);
            #[cfg(unix)]
            options.mode(0o600);
            match options.open(&path) {
                Ok(file) => {
                    temp = Some((path, file));
                    break;
                }
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(error) => return Err(io_error("create temporary", &path, error)),
            }
        }
        let (temp_path, mut file) = temp.ok_or_else(|| {
            PinStoreError::Unavailable("could not allocate temporary file".into())
        })?;
        let result = (|| {
            file.write_all(bytes)
                .map_err(|e| io_error("write", &temp_path, e))?;
            #[cfg(unix)]
            file.set_permissions(fs::Permissions::from_mode(0o600))
                .map_err(|e| io_error("set permissions", &temp_path, e))?;
            file.sync_all()
                .map_err(|e| io_error("sync", &temp_path, e))?;
            drop(file);
            before_rename()?;
            fs::rename(&temp_path, &self.path).map_err(|e| io_error("replace", &self.path, e))?;
            // Rename is the commit point: the requested trust state is now
            // visible to verifiers. A directory fsync failure after that point
            // must not be reported as an unchanged store. The file itself was
            // fully synced and mode-0600 before commit; directory durability
            // is best-effort because rollback cannot be made atomic here.
            let _ = sync_directory(parent);
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temp_path);
        }
        result
    }
}

#[derive(Debug)]
struct ParsedLine {
    marker: Option<String>,
    host_token: String,
    algorithm: String,
    fingerprint_sha256: String,
    comment: String,
}

fn parsed_lines(text: &str) -> impl Iterator<Item = ParsedLine> + '_ {
    text.lines().filter_map(parse_line)
}

fn utf8_store(bytes: &[u8]) -> Result<&str, PinStoreError> {
    std::str::from_utf8(bytes).map_err(|_| PinStoreError::Unavailable("store is not UTF-8".into()))
}

fn parse_line(line: &str) -> Option<ParsedLine> {
    let mut fields = line.split_ascii_whitespace();
    let first = fields.next()?;
    if first.starts_with('#') {
        return None;
    }
    let (marker, host_token) = if first.starts_with('@') {
        (Some(first.to_string()), fields.next()?.to_string())
    } else {
        (None, first.to_string())
    };
    if host_token.contains(',') || host_token.starts_with("|1|") {
        return None;
    }
    let algorithm = fields.next()?.to_string();
    let blob = fields.next()?;
    let key = HostKey::from_openssh(&format!("{algorithm} {blob}")).ok()?;
    let comment = fields.collect::<Vec<_>>().join(" ");
    Some(ParsedLine {
        marker,
        host_token,
        algorithm: key.algorithm(),
        fingerprint_sha256: key.fingerprint_sha256(),
        comment,
    })
}

pub(crate) fn canonical_host(host: &str, port: u16) -> String {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    if port == 22 {
        host
    } else {
        format!("[{host}]:{port}")
    }
}

fn validate_host(host: &str) -> Result<(), PinStoreError> {
    if host.is_empty()
        || host.len() > MAX_HOST_BYTES
        || host.trim() != host
        || host
            .bytes()
            .any(|byte| byte.is_ascii_control() || byte.is_ascii_whitespace())
        || host.contains([',', '[', ']'])
    {
        return Err(PinStoreError::Invalid("invalid host".into()));
    }
    let literal = host.strip_suffix('.').unwrap_or(host);
    if literal.is_empty() {
        return Err(PinStoreError::Invalid("invalid host".into()));
    }
    if literal.parse::<std::net::IpAddr>().is_ok() {
        return Ok(());
    }
    if literal.len() > 253
        || literal.contains(':')
        || !literal.split('.').all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && label
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
                && label
                    .as_bytes()
                    .first()
                    .is_some_and(u8::is_ascii_alphanumeric)
                && label
                    .as_bytes()
                    .last()
                    .is_some_and(u8::is_ascii_alphanumeric)
        })
    {
        return Err(PinStoreError::Invalid(
            "host must be a literal DNS name or IP address".into(),
        ));
    }
    Ok(())
}

fn validate_date(date: &str) -> Result<(), PinStoreError> {
    let bytes = date.as_bytes();
    let digits = |range: std::ops::Range<usize>| {
        bytes
            .get(range)
            .is_some_and(|part| part.iter().all(u8::is_ascii_digit))
    };
    if bytes.len() != 10
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || !digits(0..4)
        || !digits(5..7)
        || !digits(8..10)
    {
        return Err(PinStoreError::Invalid("pin date must be YYYY-MM-DD".into()));
    }
    let year: u32 = date[0..4].parse().unwrap_or(0);
    let month: u32 = date[5..7].parse().unwrap_or(0);
    let day: u32 = date[8..10].parse().unwrap_or(0);
    let leap = year.is_multiple_of(4) && (!year.is_multiple_of(100) || year.is_multiple_of(400));
    let max_day = match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 if leap => 29,
        2 => 28,
        _ => 0,
    };
    if year == 0 || day == 0 || day > max_day {
        return Err(PinStoreError::Invalid("pin date is not a real date".into()));
    }
    Ok(())
}

fn io_error(action: &str, path: &Path, error: std::io::Error) -> PinStoreError {
    PinStoreError::Unavailable(format!("cannot {action} {}: {error}", path.display()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hostkey::{HostKeyVerifier, KnownHostsVerifier, VerifyOutcome};

    const KEY_A: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIK3d1SApUPJJTU5tdwrZVQZtZZbJYxJ57w9zZcU29GZO";
    const KEY_B: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJl0dPYnPk0aAf+ln1t4YePLdSvufE4CQrTgFAMPS4X";

    fn temp_path(label: &str) -> PathBuf {
        let directory = std::env::temp_dir().join(format!(
            "tntmux-pin-store-{label}-{}-{}",
            std::process::id(),
            NEXT_TEMP.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&directory).unwrap();
        directory.join("host_pins")
    }

    fn contact(host: &str, port: u16, key: &str) -> FirstContact {
        let key = HostKey::from_openssh(key).unwrap();
        FirstContact {
            host: host.into(),
            port,
            algorithm: key.algorithm(),
            fingerprint_sha256: key.fingerprint_sha256(),
            public_key_openssh: key.to_openssh().unwrap(),
            known_other_algorithms: Vec::new(),
        }
    }

    #[test]
    fn accept_is_private_idempotent_and_verifier_compatible() {
        let path = temp_path("accept");
        let store = HostPinStore::new(path.clone()).unwrap();
        let first = contact("Example.COM.", 2222, KEY_A);
        assert!(store.accept(&first, "2026-07-20").unwrap());
        assert!(!store.accept(&first, "2026-07-20").unwrap());
        let bytes = fs::read(&path).unwrap();
        assert_eq!(bytes.iter().filter(|&&b| b == b'\n').count(), 1);
        #[cfg(unix)]
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let key = HostKey::from_openssh(KEY_A).unwrap();
        assert_eq!(
            KnownHostsVerifier::new(vec![path.clone()])
                .verify("example.com", 2222, &key)
                .unwrap(),
            VerifyOutcome::Trusted
        );
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn accepted_literal_pins_match_only_the_exact_host_and_port() {
        let path = temp_path("literal-scope");
        let store = HostPinStore::new(path.clone()).unwrap();
        store
            .accept(&contact("exact.example", 22, KEY_A), "2026-07-20")
            .unwrap();
        store
            .accept(&contact("port.example", 2222, KEY_B), "2026-07-20")
            .unwrap();
        let verifier = KnownHostsVerifier::new(vec![path.clone()]);
        let key_a = HostKey::from_openssh(KEY_A).unwrap();
        let key_b = HostKey::from_openssh(KEY_B).unwrap();

        assert_eq!(
            verifier.verify("exact.example", 22, &key_a).unwrap(),
            VerifyOutcome::Trusted,
        );
        assert!(matches!(
            verifier.verify("child.exact.example", 22, &key_a).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
        assert_eq!(
            verifier.verify("port.example", 2222, &key_b).unwrap(),
            VerifyOutcome::Trusted,
        );
        assert!(matches!(
            verifier.verify("port.example", 22, &key_b).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
        assert!(matches!(
            verifier.verify("child.port.example", 2222, &key_b).unwrap(),
            VerifyOutcome::Unknown { .. }
        ));
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn forged_contact_and_same_algorithm_replacement_fail_without_mutation() {
        let path = temp_path("forged");
        let store = HostPinStore::new(path.clone()).unwrap();
        let first = contact("host", 22, KEY_A);
        store.accept(&first, "2026-07-20").unwrap();
        let before = fs::read(&path).unwrap();
        let mut forged = first.clone();
        forged.fingerprint_sha256 = "SHA256:forged".into();
        assert!(matches!(
            store.accept(&forged, "2026-07-20"),
            Err(PinStoreError::Invalid(_))
        ));
        assert!(matches!(
            store.accept(&contact("host", 22, KEY_B), "2026-07-20"),
            Err(PinStoreError::Invalid(_))
        ));
        assert_eq!(fs::read(&path).unwrap(), before);
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn list_and_exact_remove_preserve_every_other_line() {
        let path = temp_path("remove");
        let store = HostPinStore::new(path.clone()).unwrap();
        let first = contact("host", 22, KEY_A);
        store.accept(&first, "2026-07-20").unwrap();
        let duplicate = fs::read(&path).unwrap();
        let unrelated = format!("other {KEY_B} keep\n");
        let mut bytes = duplicate.clone();
        bytes.extend_from_slice(&duplicate);
        bytes.extend_from_slice(unrelated.as_bytes());
        store.atomic_replace(&bytes).unwrap();
        let pins = store.list("host", 22).unwrap();
        assert_eq!(pins.len(), 1);
        store.remove(&pins[0]).unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), unrelated);
        assert_eq!(store.remove(&pins[0]), Err(PinStoreError::Changed));
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn replace_failure_outcome_matches_visible_commit_state() {
        let path = temp_path("commit-outcome");
        let store = HostPinStore::new(path.clone()).unwrap();
        let old_line = format!("old.example {KEY_A}\n");
        let committed_line = format!("committed.example {KEY_B}\n");
        store.atomic_replace(old_line.as_bytes()).unwrap();

        let before_commit = store.atomic_replace_with(
            b"not-committed\n",
            || Err(PinStoreError::Unavailable("injected before rename".into())),
            |_| Ok(()),
        );
        assert!(before_commit.is_err());
        assert_eq!(fs::read(&path).unwrap(), old_line.as_bytes());

        let after_commit = store.atomic_replace_with(
            committed_line.as_bytes(),
            || Ok(()),
            |_| {
                Err(PinStoreError::Unavailable(
                    "injected directory fsync".into(),
                ))
            },
        );
        assert_eq!(after_commit, Ok(()));
        assert_eq!(fs::read(&path).unwrap(), committed_line.as_bytes());
        assert_eq!(
            KnownHostsVerifier::new(vec![path.clone()])
                .verify(
                    "committed.example",
                    22,
                    &HostKey::from_openssh(KEY_B).unwrap()
                )
                .unwrap(),
            VerifyOutcome::Trusted,
        );
        #[cfg(unix)]
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );

        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn concurrent_store_instances_do_not_lose_distinct_or_duplicate_accepts() {
        use std::sync::{Arc, Barrier};

        let path = Arc::new(temp_path("concurrent"));
        let barrier = Arc::new(Barrier::new(16));
        let threads = (0..16)
            .map(|index| {
                let path = Arc::clone(&path);
                let barrier = Arc::clone(&barrier);
                std::thread::spawn(move || {
                    let store = HostPinStore::new((*path).clone()).unwrap();
                    barrier.wait();
                    // Half the callers race an identical append while the
                    // rest append independent hosts through other facades.
                    let host = if index < 8 {
                        "duplicate.example".to_string()
                    } else {
                        format!("host-{index}.example")
                    };
                    store
                        .accept(&contact(&host, 2222, KEY_A), "2026-07-20")
                        .unwrap()
                })
            })
            .collect::<Vec<_>>();
        let results = threads
            .into_iter()
            .map(|thread| thread.join().unwrap())
            .collect::<Vec<_>>();
        assert_eq!(results.iter().filter(|&&added| added).count(), 9);
        assert_eq!(
            fs::read_to_string(&*path).unwrap().lines().count(),
            9,
            "a serialized atomic mutation lost or duplicated a line"
        );
        let store = HostPinStore::new((*path).clone()).unwrap();
        assert_eq!(store.list("duplicate.example", 2222).unwrap().len(), 1);
        for index in 8..16 {
            assert_eq!(
                store
                    .list(&format!("host-{index}.example"), 2222)
                    .unwrap()
                    .len(),
                1
            );
        }
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    #[test]
    fn rejects_bad_date_multiline_host_symlink_and_oversize_store() {
        let path = temp_path("invalid");
        let store = HostPinStore::new(path.clone()).unwrap();
        assert!(
            store
                .accept(&contact("host", 22, KEY_A), "2026-02-29")
                .is_err()
        );
        assert!(
            store
                .accept(&contact("bad\nhost", 22, KEY_A), "2026-07-20")
                .is_err()
        );
        for pattern in [
            "*.example.com",
            "host?.example.com",
            "!negated.example.com",
            "|1|c2FsdA==|aGFzaA==",
            "double..dot.example",
            "-leading.example",
        ] {
            assert!(
                store
                    .accept(&contact(pattern, 22, KEY_A), "2026-07-20")
                    .is_err(),
                "accepted non-literal known_hosts token {pattern:?}",
            );
        }
        assert!(
            store
                .accept(&contact("host", 0, KEY_A), "2026-07-20")
                .is_err()
        );
        let mut wrong_algorithm = contact("host", 22, KEY_A);
        wrong_algorithm.algorithm = "ssh-rsa".into();
        assert!(store.accept(&wrong_algorithm, "2026-07-20").is_err());
        let mut multiline_key = contact("host", 22, KEY_A);
        multiline_key.public_key_openssh.push_str("\nforged");
        assert!(store.accept(&multiline_key, "2026-07-20").is_err());
        fs::write(&path, vec![b'x'; MAX_STORE_BYTES + 1]).unwrap();
        assert_eq!(store.list("host", 22), Err(PinStoreError::TooLarge));
        fs::remove_file(&path).unwrap();
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink("target", &path).unwrap();
            assert!(matches!(
                store.list("host", 22),
                Err(PinStoreError::Unavailable(_))
            ));
        }
        fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }
}
