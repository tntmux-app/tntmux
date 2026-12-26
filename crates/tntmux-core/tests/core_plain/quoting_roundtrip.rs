//! Quoting fuzz: round-trip adversarial strings through a real local
//! shell (no network, runs in CI). If `quote()` is wrong, the shell
//! (the actual adversary) says so; the test doesn't grade its own homework.
//!
//! Deterministic xorshift instead of a property-testing crate: the
//! generator is ten lines, and `AGENTS.md` avoids adding a dependency
//! for something written in a few lines.

use std::process::Command;

use tntmux_core::failure::{RemoteFailure, classify_failure};
use tntmux_core::transport::{quote, quote_argv, remote_command};

struct XorShift(u64);

impl XorShift {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x
    }
}

const ALPHABET: &[&str] = &[
    "a", "b", "Z", "0", " ", "\t", "\n", "'", "\"", "$", "`", "\\", ";", "|", "&", "*", "?", "~",
    "!", "#", "(", ")", "<", ">", "-", "=", "%", "{", "}", "[", "]", "^", "é", "🦀", "$HOME",
    "$(id)", "'\\''",
];

fn gen_string(rng: &mut XorShift) -> String {
    let len = (rng.next() % 20) as usize;
    (0..len)
        .map(|_| ALPHABET[(rng.next() % ALPHABET.len() as u64) as usize])
        .collect()
}

/// Run `sh -c <script>` and return raw stdout; panics if the shell
/// itself failed (a syntax error in the quoting IS the bug).
fn sh(script: &str) -> Vec<u8> {
    let out = Command::new("sh")
        .arg("-c")
        .arg(script)
        .output()
        .expect("failed to run sh");
    assert!(
        out.status.success(),
        "shell rejected quoted input\nscript: {script:?}\nstderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    out.stdout
}

#[test]
fn fuzz_single_argument_survives_a_real_shell() {
    let mut rng = XorShift(0x7573746d75783221);
    for i in 0..500 {
        let s = gen_string(&mut rng);
        // NUL terminator disambiguates trailing whitespace/newlines.
        let got = sh(&format!("printf '%s\\000' {}", quote(&s)));
        let want = [s.as_bytes(), &[0]].concat();
        assert_eq!(
            got, want,
            "iteration {i}: {s:?} did not survive the round-trip"
        );
    }
}

#[test]
fn fuzz_argv_word_boundaries_survive_a_real_shell() {
    let mut rng = XorShift(0x6167656e74766d32);
    for i in 0..200 {
        let argc = 1 + (rng.next() % 5) as usize;
        let argv: Vec<String> = (0..argc).map(|_| gen_string(&mut rng)).collect();
        let script = format!(
            r#"set -- {}; for a in "$@"; do printf '%s\000' "$a"; done"#,
            quote_argv(&argv)
        );
        let got = sh(&script);
        let want: Vec<u8> = argv
            .iter()
            .flat_map(|a| [a.as_bytes(), &[0]].concat())
            .collect();
        assert_eq!(got, want, "iteration {i}: {argv:?} lost word boundaries");
    }
}

#[test]
fn canonical_nasty_strings_survive_a_real_shell() {
    for s in [
        "",
        r#"it's "weird" $HOME"#,
        "x'; rm -rf ~; '",
        "`id`",
        "$(id)",
        "a\nb\nc",
        " - -- -n",
        "attaché 🦀",
        "\\'\\'\\",
    ] {
        let got = sh(&format!("printf '%s\\000' {}", quote(s)));
        assert_eq!(got, [s.as_bytes(), &[0]].concat(), "{s:?}");
    }
}

/// A Mac's non-interactive SSH command: a minimal PATH without Homebrew. The
/// command ssh sends still finds tmux in a fallback directory, passes every
/// argument through intact and keeps tmux's exit status; a tmux already on
/// PATH wins; none anywhere is `TmuxMissing`, not a malformed reply.
#[test]
fn remote_tmux_commands_find_tmux_off_a_minimal_path_and_keep_arguments_intact() {
    let root = std::env::temp_dir().join(format!("tntmux-remote-path-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let home = root.join("home");
    let local = home.join(".local/bin");
    let first = root.join("first");
    std::fs::create_dir_all(&local).unwrap();
    std::fs::create_dir_all(&first).unwrap();
    // A minimal PATH like a Mac's for SSH commands: a shell, but no tmux.
    let minimal = root.join("minimal");
    std::fs::create_dir_all(&minimal).unwrap();
    std::os::unix::fs::symlink("/bin/sh", minimal.join("sh")).unwrap();
    let minimal = minimal.display().to_string();
    let fake = |dir: &std::path::Path, tag: &str| {
        let path = dir.join("tmux");
        std::fs::write(&path, format!("#!/bin/sh\nprintf '{tag}\\000'\nfor a in \"$@\"; do printf '%s\\000' \"$a\"; done\nexit 3\n")).unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
    };
    fake(&local, "fallback");
    // The remote login shell's own `sh`, found without the PATH under test.
    let run = |path: &str, argv: &[String]| {
        Command::new("/bin/sh")
            .arg("-c")
            .arg(remote_command(argv))
            .env_clear()
            .env("PATH", path)
            .env("HOME", &home)
            .output()
            .expect("run sh")
    };
    let argv: Vec<String> = [
        "tmux",
        "-u",
        "new-session",
        "-s",
        "it's \"$HOME\" `id`; rm -rf ~",
        "",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    let want = |tag: &str| -> Vec<u8> {
        std::iter::once(tag)
            .chain(argv[1..].iter().map(String::as_str))
            .flat_map(|a| [a.as_bytes(), &[0]].concat())
            .collect()
    };
    // A PATH with no tmux at all (this machine's own may sit in /usr/bin); only the
    // per-user fallback has one, unless an earlier system fallback directory does.
    let system = [
        "/opt/homebrew/bin",
        "/usr/local/bin",
        "/opt/local/bin",
        "/home/linuxbrew/.linuxbrew/bin",
        "/nix/var/nix/profiles/default/bin",
    ]
    .iter()
    .any(|dir| std::path::Path::new(dir).join("tmux").exists());
    if system {
        eprintln!("skipping: a system fallback directory already has tmux");
        let _ = std::fs::remove_dir_all(&root);
        return;
    }
    let found = run(&minimal, &argv);
    assert_eq!(
        found.stdout,
        want("fallback"),
        "{}",
        String::from_utf8_lossy(&found.stderr)
    );
    assert_eq!(found.status.code(), Some(3), "tmux's own exit status");
    fake(&first, "first");
    let preferred = run(&format!("{}:{minimal}", first.display()), &argv);
    assert_eq!(
        preferred.stdout,
        want("first"),
        "a tmux already on PATH wins"
    );
    std::fs::remove_file(local.join("tmux")).unwrap();
    let missing = run(&minimal, &argv);
    assert_eq!(
        missing.status.code(),
        Some(127),
        "{}",
        String::from_utf8_lossy(&missing.stderr)
    );
    assert_eq!(
        classify_failure(missing.status.code(), &missing.stderr),
        RemoteFailure::TmuxMissing
    );

    // Fake tmux reporting 3.1c (even after noisy shell rc output) fails the 3.2 floor; 3.2a passes.
    for (script, expected, supported) in [
        (
            "#!/bin/sh\nprintf 'Welcome to host 9.9\\ntmux 3.1c\\n'\n",
            Some((3, 1)),
            false,
        ),
        ("#!/bin/sh\nprintf 'tmux 3.2a\\n'\n", Some((3, 2)), true),
    ] {
        let path = local.join("tmux");
        std::fs::write(&path, script).unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        let ver_argv = vec!["tmux".to_string(), "-V".to_string()];
        let out = run(&minimal, &ver_argv);
        assert_eq!(out.status.code(), Some(0));
        let parsed =
            tntmux_core::failure::parse_tmux_version(&String::from_utf8_lossy(&out.stdout));
        assert_eq!(parsed, expected);
        assert_eq!(
            parsed.is_some_and(tntmux_core::failure::version_supported),
            supported
        );
    }

    let _ = std::fs::remove_dir_all(&root);
}
