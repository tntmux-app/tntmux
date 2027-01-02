//! Read-only OpenSSH `~/.ssh/config` host-alias lookup for desktop host discovery.
//!
//! TNTmux never writes to `~/.ssh/config` and never reads private key files directly. This module
//! parses `Host`, `HostName`, `User`, `Port`, `IdentityFile`, `IdentityAgent`, and `Include`
//! directives using OpenSSH's first-value-wins semantics so the desktop app can populate host
//! suggestions and resolve explicit agent sockets (for example, 1Password or Secretive).

use std::collections::HashSet;
use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};

const MAX_INCLUDE_DEPTH: usize = 4;
const MAX_INCLUDE_FILES: usize = 64;
const MAX_TOTAL_BYTES: usize = 1024 * 1024;

/// One concrete host alias entry parsed from an OpenSSH client configuration file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SshConfigHost {
    /// Concrete `Host` alias (wildcard-only patterns are skipped from the catalog).
    pub alias: String,
    /// Resolved `HostName` directive, if present.
    pub hostname: Option<String>,
    /// Resolved `User` directive, if present.
    pub user: Option<String>,
    /// Resolved `Port` directive, if present and valid.
    pub port: Option<u16>,
    /// First `IdentityFile` path (with `~/` expanded when `home_dir` is provided).
    pub identity_file: Option<String>,
    /// Resolved `IdentityAgent` socket path (`~/` expanded when `home_dir` is provided).
    pub identity_agent: Option<String>,
}

/// Shared file-count and aggregate byte budget across recursive `Include` expansions.
struct ReadBudget {
    remaining_files: usize,
    remaining_bytes: usize,
}

impl Default for ReadBudget {
    fn default() -> Self {
        Self {
            remaining_files: MAX_INCLUDE_FILES,
            remaining_bytes: MAX_TOTAL_BYTES,
        }
    }
}

#[derive(Debug, Clone)]
struct Stanza {
    /// Conjunction of pattern groups (outer `Host` predicates when included inside a `Host` block,
    /// plus this stanza's own `Host` patterns). Every group must match an alias.
    predicates: Vec<Vec<String>>,
    /// This stanza's own `Host` patterns (used to enumerate concrete host aliases).
    own_patterns: Vec<String>,
    hostname: Option<String>,
    user: Option<String>,
    port: Option<u16>,
    identity_file: Option<String>,
    identity_agent: Option<String>,
}

impl Stanza {
    fn new(enclosing: &[Vec<String>], own_patterns: Vec<String>) -> Self {
        let mut predicates = enclosing.to_vec();
        predicates.push(own_patterns.clone());
        Self {
            predicates,
            own_patterns,
            hostname: None,
            user: None,
            port: None,
            identity_file: None,
            identity_agent: None,
        }
    }

    fn matches(&self, alias: &str) -> bool {
        self.predicates
            .iter()
            .all(|patterns| patterns_match(patterns, alias))
    }
}

fn patterns_match(patterns: &[String], alias: &str) -> bool {
    let mut positive = false;
    for pattern in patterns {
        let (negated, pat) = match pattern.strip_prefix('!') {
            Some(rest) => (true, rest),
            None => (false, pattern.as_str()),
        };
        if glob_match_ci(pat, alias) {
            if negated {
                return false;
            }
            positive = true;
        }
    }
    positive
}

/// Parses an OpenSSH client config file (and its `Include` targets, up to depth 4) read-only.
///
/// A missing root file returns an empty vector; an unreadable existing root file returns the I/O
/// error. Unreadable, non-regular, or binary included files are skipped safely so dotfiles or
/// stray files under `Include config.d/*` never break discovery.
pub fn parse_ssh_config_file(
    path: &Path,
    home_dir: Option<&Path>,
) -> Result<Vec<SshConfigHost>, std::io::Error> {
    let mut stanzas = Vec::new();
    let mut visited = HashSet::new();
    let mut budget = ReadBudget::default();
    load_file_recursive(
        path,
        home_dir,
        0,
        true,
        &[],
        &mut visited,
        &mut budget,
        &mut stanzas,
    )?;
    Ok(resolve_stanzas(&stanzas))
}

/// Parses an in-memory OpenSSH config string (without filesystem `Include` resolution).
pub fn parse_ssh_config_str(content: &str, home_dir: Option<&Path>) -> Vec<SshConfigHost> {
    let mut stanzas = Vec::new();
    parse_lines(content, home_dir, &[], &mut stanzas, &mut |_, _, _| Ok(()))
        .expect("infallible include hook");
    resolve_stanzas(&stanzas)
}

#[allow(
    clippy::too_many_arguments,
    reason = "recursive parser threads shared visited set, enclosing predicates, and byte/file budgets"
)]
fn load_file_recursive(
    path: &Path,
    home_dir: Option<&Path>,
    depth: usize,
    is_root: bool,
    enclosing: &[Vec<String>],
    visited: &mut HashSet<PathBuf>,
    budget: &mut ReadBudget,
    stanzas: &mut Vec<Stanza>,
) -> Result<(), std::io::Error> {
    if depth > MAX_INCLUDE_DEPTH || budget.remaining_files == 0 || budget.remaining_bytes == 0 {
        return Ok(());
    }
    let file = match File::open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return if is_root { Err(e) } else { Ok(()) },
    };
    let metadata = match file.metadata() {
        Ok(m) => m,
        Err(e) => return if is_root { Err(e) } else { Ok(()) },
    };
    if !metadata.is_file() {
        return if is_root {
            Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "ssh config path is not a regular file",
            ))
        } else {
            Ok(())
        };
    }
    if metadata.len() > budget.remaining_bytes as u64 {
        return Ok(());
    }
    let canonical = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    if !visited.insert(canonical.clone()) {
        return Ok(());
    }
    budget.remaining_files -= 1;

    let mut raw = Vec::new();
    let limit = (budget.remaining_bytes as u64).saturating_add(1);
    if let Err(e) = file.take(limit).read_to_end(&mut raw) {
        visited.remove(&canonical);
        return if is_root { Err(e) } else { Ok(()) };
    }
    if raw.len() > budget.remaining_bytes {
        visited.remove(&canonical);
        return Ok(());
    }
    budget.remaining_bytes -= raw.len();

    let content = match String::from_utf8(raw) {
        Ok(text) => text,
        Err(e) => {
            visited.remove(&canonical);
            return if is_root {
                Err(std::io::Error::new(std::io::ErrorKind::InvalidData, e))
            } else {
                Ok(())
            };
        }
    };

    let base_dir = path
        .parent()
        .map(Path::to_path_buf)
        .unwrap_or_else(|| PathBuf::from("."));
    let result = parse_lines(
        &content,
        home_dir,
        enclosing,
        stanzas,
        &mut |pattern, child_enclosing, out| {
            for include_path in expand_include_paths(pattern, &base_dir, home_dir) {
                load_file_recursive(
                    &include_path,
                    home_dir,
                    depth + 1,
                    false,
                    child_enclosing,
                    visited,
                    budget,
                    out,
                )?;
            }
            Ok(())
        },
    );
    visited.remove(&canonical);
    result
}

fn parse_lines(
    content: &str,
    home_dir: Option<&Path>,
    enclosing: &[Vec<String>],
    stanzas: &mut Vec<Stanza>,
    on_include: &mut impl FnMut(&str, &[Vec<String>], &mut Vec<Stanza>) -> Result<(), std::io::Error>,
) -> Result<(), std::io::Error> {
    // OpenSSH allows directives before the first `Host` block (scoped to enclosing predicates).
    let mut current = Stanza::new(enclosing, vec!["*".to_string()]);
    let mut has_global_directives = false;
    let mut in_host_block = false;
    let mut skip_match_block = false;

    for raw_line in content.lines() {
        let line = strip_comment(raw_line).trim();
        if line.is_empty() {
            continue;
        }
        let Some((keyword, rest)) = split_keyword_and_value(line) else {
            continue;
        };
        let key = keyword.to_ascii_lowercase();
        if key == "host" {
            if in_host_block || has_global_directives {
                stanzas.push(current);
            }
            let patterns = split_tokens(rest);
            current = Stanza::new(enclosing, patterns);
            in_host_block = true;
            has_global_directives = false;
            skip_match_block = false;
            continue;
        }
        if key == "match" {
            if in_host_block || has_global_directives {
                stanzas.push(current);
                current = Stanza::new(enclosing, Vec::new());
            }
            in_host_block = false;
            has_global_directives = false;
            skip_match_block = true;
            continue;
        }
        if skip_match_block {
            continue;
        }
        if key == "include" {
            let resume_patterns = in_host_block.then(|| current.own_patterns.clone());
            let mut child_enclosing = enclosing.to_vec();
            if let Some(ref active_patterns) = resume_patterns {
                child_enclosing.push(active_patterns.clone());
            }
            if in_host_block || has_global_directives {
                stanzas.push(current);
            }
            for pattern in split_tokens(rest) {
                on_include(&pattern, &child_enclosing, stanzas)?;
            }
            // Per OpenSSH ssh_config(5), Include inside a Host block does not end that block.
            if let Some(active_patterns) = resume_patterns {
                current = Stanza::new(enclosing, active_patterns);
                in_host_block = true;
            } else {
                current = Stanza::new(enclosing, vec!["*".to_string()]);
                in_host_block = false;
            }
            has_global_directives = false;
            continue;
        }
        let value = unquote_value(rest);
        if value.is_empty() {
            continue;
        }
        if !in_host_block {
            has_global_directives = true;
        }
        match key.as_str() {
            "hostname" if current.hostname.is_none() => {
                current.hostname = Some(value);
            }
            "user" if current.user.is_none() => {
                current.user = Some(value);
            }
            "port" if current.port.is_none() => {
                if let Ok(port) = value.parse::<u16>()
                    && port > 0
                {
                    current.port = Some(port);
                }
            }
            "identityfile" if current.identity_file.is_none() => {
                current.identity_file = Some(expand_tilde(&value, home_dir));
            }
            "identityagent" if current.identity_agent.is_none() => {
                current.identity_agent = Some(expand_tilde(&value, home_dir));
            }
            _ => {}
        }
    }

    if in_host_block || has_global_directives {
        stanzas.push(current);
    }
    Ok(())
}

fn resolve_stanzas(stanzas: &[Stanza]) -> Vec<SshConfigHost> {
    let mut seen_aliases = HashSet::new();
    let mut aliases = Vec::new();
    for stanza in stanzas {
        for pattern in &stanza.own_patterns {
            if is_concrete_alias(pattern)
                && stanza.matches(pattern)
                && seen_aliases.insert(pattern.clone())
            {
                aliases.push(pattern.clone());
            }
        }
    }

    aliases
        .into_iter()
        .map(|alias| {
            let mut host = SshConfigHost {
                alias: alias.clone(),
                hostname: None,
                user: None,
                port: None,
                identity_file: None,
                identity_agent: None,
            };
            for stanza in stanzas {
                if !stanza.matches(&alias) {
                    continue;
                }
                if host.hostname.is_none() {
                    host.hostname.clone_from(&stanza.hostname);
                }
                if host.user.is_none() {
                    host.user.clone_from(&stanza.user);
                }
                if host.port.is_none() {
                    host.port = stanza.port;
                }
                if host.identity_file.is_none() {
                    host.identity_file.clone_from(&stanza.identity_file);
                }
                if host.identity_agent.is_none() {
                    host.identity_agent.clone_from(&stanza.identity_agent);
                }
            }
            host
        })
        .collect()
}

fn is_concrete_alias(pattern: &str) -> bool {
    !pattern.is_empty()
        && !pattern.starts_with('!')
        && !pattern.contains('*')
        && !pattern.contains('?')
}

fn strip_comment(line: &str) -> &str {
    let mut in_quotes = false;
    for (idx, ch) in line.char_indices() {
        match ch {
            '"' => in_quotes = !in_quotes,
            '#' if !in_quotes => return &line[..idx],
            _ => {}
        }
    }
    line
}

fn split_keyword_and_value(line: &str) -> Option<(&str, &str)> {
    let mut split_at = None;
    for (idx, ch) in line.char_indices() {
        if ch.is_whitespace() || ch == '=' {
            split_at = Some(idx);
            break;
        }
    }
    let idx = split_at?;
    let keyword = &line[..idx];
    let rest = line[idx..].trim_start_matches(|c: char| c.is_whitespace() || c == '=');
    (!keyword.is_empty() && !rest.is_empty()).then_some((keyword, rest))
}

fn split_tokens(input: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut in_quotes = false;
    for ch in input.chars() {
        match ch {
            '"' => in_quotes = !in_quotes,
            c if c.is_whitespace() && !in_quotes => {
                if !current.is_empty() {
                    tokens.push(std::mem::take(&mut current));
                }
            }
            _ => current.push(ch),
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

fn unquote_value(rest: &str) -> String {
    let trimmed = rest.trim();
    if trimmed.len() >= 2 && trimmed.starts_with('"') && trimmed.ends_with('"') {
        trimmed[1..trimmed.len() - 1].to_string()
    } else {
        trimmed.to_string()
    }
}

fn expand_tilde(value: &str, home_dir: Option<&Path>) -> String {
    if let Some(home) = home_dir {
        if value == "~" {
            return home.display().to_string();
        }
        if let Some(rest) = value.strip_prefix("~/") {
            return home.join(rest).display().to_string();
        }
    }
    value.to_string()
}

fn expand_include_paths(pattern: &str, base_dir: &Path, home_dir: Option<&Path>) -> Vec<PathBuf> {
    let expanded = expand_tilde(pattern, home_dir);
    let path = PathBuf::from(&expanded);
    let full = if path.is_absolute() {
        path
    } else {
        base_dir.join(path)
    };
    let Some(file_name) = full.file_name().and_then(|s| s.to_str()) else {
        return Vec::new();
    };
    if !file_name.contains('*') && !file_name.contains('?') {
        return vec![full];
    }
    let Some(parent) = full.parent() else {
        return Vec::new();
    };
    let Ok(entries) = std::fs::read_dir(parent) else {
        return Vec::new();
    };
    let match_dotfiles = file_name.starts_with('.');
    let mut matches: Vec<PathBuf> = entries
        .filter_map(Result::ok)
        .map(|entry| entry.path())
        .filter(|candidate| {
            candidate
                .file_name()
                .and_then(|s| s.to_str())
                .is_some_and(|name| {
                    (match_dotfiles || !name.starts_with('.')) && glob_match_ci(file_name, name)
                })
        })
        .collect();
    matches.sort();
    matches
}

fn glob_match_ci(pattern: &str, text: &str) -> bool {
    let p: Vec<char> = pattern.to_ascii_lowercase().chars().collect();
    let t: Vec<char> = text.to_ascii_lowercase().chars().collect();
    let (mut pi, mut ti) = (0usize, 0usize);
    let mut star: Option<(usize, usize)> = None;
    while ti < t.len() {
        if pi < p.len() && (p[pi] == '?' || p[pi] == t[ti]) {
            pi += 1;
            ti += 1;
        } else if pi < p.len() && p[pi] == '*' {
            star = Some((pi, ti));
            pi += 1;
        } else if let Some((sp, st)) = star {
            pi = sp + 1;
            ti = st + 1;
            star = Some((sp, st + 1));
        } else {
            return false;
        }
    }
    while pi < p.len() && p[pi] == '*' {
        pi += 1;
    }
    pi == p.len()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_aliases_first_value_wins_wildcards_quotes_and_tilde() {
        let config = r#"
# Global fallback before first Host block.
IdentityAgent "~/Library/Group Containers/2BUA8C4S2C.com.1password/t/agent.sock"

Host devbox staging
    HostName=10.0.0.5
    User alice
    Port 2222
    IdentityFile ~/.ssh/id_dev

Host devbox
    # First value wins in OpenSSH.
    User ignored
    Port 9999

Host *.internal !skip.internal
    User ops

Host prod.internal
    HostName prod.example.com

Match host special
    User match_ignored

Host *
    User default_user
    Port 22
"#;
        let home = Path::new("/Users/tester");
        let hosts = parse_ssh_config_str(config, Some(home));
        assert_eq!(hosts.len(), 3);

        assert_eq!(hosts[0].alias, "devbox");
        assert_eq!(hosts[0].hostname.as_deref(), Some("10.0.0.5"));
        assert_eq!(hosts[0].user.as_deref(), Some("alice"));
        assert_eq!(hosts[0].port, Some(2222));
        assert_eq!(
            hosts[0].identity_file.as_deref(),
            Some("/Users/tester/.ssh/id_dev")
        );
        assert_eq!(
            hosts[0].identity_agent.as_deref(),
            Some("/Users/tester/Library/Group Containers/2BUA8C4S2C.com.1password/t/agent.sock")
        );

        assert_eq!(hosts[1].alias, "staging");
        assert_eq!(hosts[1].user.as_deref(), Some("alice"));

        assert_eq!(hosts[2].alias, "prod.internal");
        assert_eq!(hosts[2].hostname.as_deref(), Some("prod.example.com"));
        assert_eq!(hosts[2].user.as_deref(), Some("ops"));
        assert_eq!(hosts[2].port, Some(22));
    }

    #[test]
    fn conditional_include_preserves_host_scope_and_skips_dotfiles_and_binary_includes() {
        let dir = std::env::temp_dir().join(format!(
            "tntmux-ssh-config-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let conf_d = dir.join("config.d");
        std::fs::create_dir_all(&conf_d).unwrap();
        let main = dir.join("config");
        let work_inc = conf_d.join("work.conf");
        let scoped_inc = dir.join("scoped.conf");
        // macOS Finder creates binary .DS_Store inside config.d; globs must skip it.
        std::fs::write(conf_d.join(".DS_Store"), [0xff, 0xfe, 0x00, 0x01]).unwrap();
        // A non-UTF-8 regular file matching * must also be skipped cleanly when included.
        std::fs::write(conf_d.join("junk.bin"), [0xff, 0xfe, 0xfa]).unwrap();
        // Self-referencing include tests cycle protection.
        std::fs::write(
            &work_inc,
            format!(
                "Include {}\nHost workbox\n  HostName work.example\n  Port 2200\n",
                main.display()
            ),
        )
        .unwrap();
        // Scoped include inside `Host special` applies only to `special`, never to `other`.
        std::fs::write(&scoped_inc, "User scoped_user\n").unwrap();
        std::fs::write(
            &main,
            "Include config.d/*\nHost special\n  Include scoped.conf\n  IdentityAgent /tmp/special.sock\nHost other\n  HostName other.example\n",
        )
        .unwrap();

        let hosts = parse_ssh_config_file(&main, Some(&dir)).unwrap();
        let by_alias = |name: &str| hosts.iter().find(|h| h.alias == name).unwrap();
        assert_eq!(by_alias("workbox").port, Some(2200));
        assert_eq!(by_alias("special").user.as_deref(), Some("scoped_user"));
        assert_eq!(
            by_alias("special").identity_agent.as_deref(),
            Some("/tmp/special.sock")
        );
        // `other` must NOT inherit `special`'s User or IdentityAgent after Include.
        assert_eq!(by_alias("other").user, None);
        assert_eq!(by_alias("other").identity_agent, None);

        // Missing file returns empty list cleanly; directory as root returns an I/O error.
        assert!(
            parse_ssh_config_file(&dir.join("missing"), Some(&dir))
                .unwrap()
                .is_empty()
        );
        assert!(parse_ssh_config_file(&dir, Some(&dir)).is_err());
        std::fs::remove_dir_all(dir).ok();
    }
}
