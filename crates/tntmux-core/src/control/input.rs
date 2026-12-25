//! Input encoding for `send-keys -H` command strings.
//!
//! Everything goes to panes as hex octets (`send-keys -H 1b 5b ...`),
//! so arbitrary user bytes never meet tmux command-line quoting
//! (docs/control-mode.md, "Input"). All functions are pure
//! byte→string encoders; the caller sends the returned commands through
//! the control client.

use crate::control::frame::PaneId;

/// Octets per `send-keys` command. tmux accepts far longer command
/// lines; this keeps every line under ~1 KiB (3 bytes of text per
/// octet plus the fixed prefix) so no single command monopolizes the
/// stream. Large pastes become `len / 256` commands: tmux feeds the
/// pty in command order, so splits (even mid-UTF-8-sequence or inside
/// a bracketed-paste marker) are invisible to the program.
pub const MAX_KEYS_PER_COMMAND: usize = 256;

/// Bracketed-paste markers (xterm): sent through the same hex path,
/// wrapped around the payload when the target program has
/// bracketed paste enabled.
pub const PASTE_BEGIN: &[u8] = b"\x1b[200~";
pub const PASTE_END: &[u8] = b"\x1b[201~";

fn hex_commands(pane: PaneId, bytes: &[u8]) -> Vec<String> {
    bytes
        .chunks(MAX_KEYS_PER_COMMAND)
        .map(|chunk| {
            // 3 chars per octet + prefix; pre-size to skip reallocs.
            let mut cmd = String::with_capacity(24 + 3 * chunk.len());
            cmd.push_str(&format!("send-keys -t %{} -H", pane.0));
            for b in chunk {
                cmd.push_str(&format!(" {b:02x}"));
            }
            cmd
        })
        .collect()
}

/// Encode raw key bytes for `pane`. Empty input encodes to no
/// commands. Byte-exact for ALL octets 0x00–0xff: `-H` bypasses key
/// name lookup entirely (proven by the live round-trip test).
pub fn encode_keys(pane: PaneId, bytes: &[u8]) -> Vec<String> {
    hex_commands(pane, bytes)
}

/// Encode a paste. With `bracketed`, the payload is wrapped in
/// [`PASTE_BEGIN`]/[`PASTE_END`] before chunking. The markers ride
/// the same hex path, so a marker split across two commands is fine.
pub fn encode_paste(pane: PaneId, bytes: &[u8], bracketed: bool) -> Vec<String> {
    if bytes.is_empty() {
        return Vec::new();
    }
    if !bracketed {
        return hex_commands(pane, bytes);
    }
    let mut payload = Vec::with_capacity(bytes.len() + PASTE_BEGIN.len() + PASTE_END.len());
    payload.extend_from_slice(PASTE_BEGIN);
    payload.extend_from_slice(bytes);
    payload.extend_from_slice(PASTE_END);
    hex_commands(pane, &payload)
}

#[cfg(test)]
mod tests {
    use super::*;

    const PANE: PaneId = PaneId(3);

    fn decode(cmds: &[String]) -> Vec<u8> {
        let mut out = Vec::new();
        for cmd in cmds {
            let hex = cmd
                .strip_prefix("send-keys -t %3 -H ")
                .unwrap_or_else(|| panic!("bad prefix: {cmd}"));
            for octet in hex.split(' ') {
                assert_eq!(octet.len(), 2, "octet {octet:?} in {cmd}");
                out.push(u8::from_str_radix(octet, 16).unwrap());
            }
        }
        out
    }

    #[test]
    fn keys_exact_command_string() {
        let cmds = encode_keys(PANE, b"hi\n");
        assert_eq!(cmds, vec!["send-keys -t %3 -H 68 69 0a".to_string()]);
    }

    #[test]
    fn keys_empty_is_no_commands() {
        assert!(encode_keys(PANE, b"").is_empty());
    }

    #[test]
    fn chunk_boundaries() {
        for len in [1, MAX_KEYS_PER_COMMAND, MAX_KEYS_PER_COMMAND + 1, 4097] {
            let bytes: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();
            let cmds = encode_keys(PANE, &bytes);
            assert_eq!(cmds.len(), len.div_ceil(MAX_KEYS_PER_COMMAND), "len {len}");
            assert_eq!(decode(&cmds), bytes, "len {len}");
            for cmd in &cmds {
                assert!(cmd.len() < 1024, "command over 1 KiB: {} bytes", cmd.len());
            }
        }
    }

    #[test]
    fn every_octet_encodes() {
        let bytes: Vec<u8> = (0..=255u8).collect();
        assert_eq!(decode(&encode_keys(PANE, &bytes)), bytes);
    }

    #[test]
    fn utf8_split_across_chunks_stays_byte_exact() {
        // 4-byte scorpion straddling the 256-octet boundary.
        let mut bytes = vec![b'a'; MAX_KEYS_PER_COMMAND - 2];
        bytes.extend_from_slice("🦂".as_bytes());
        let cmds = encode_keys(PANE, &bytes);
        assert_eq!(cmds.len(), 2);
        assert_eq!(decode(&cmds), bytes);
    }

    #[test]
    fn bracketed_paste_wraps_exactly_once_outermost() {
        let cmds = encode_paste(PANE, b"data", true);
        let all = decode(&cmds);
        assert!(all.starts_with(PASTE_BEGIN));
        assert!(all.ends_with(PASTE_END));
        assert_eq!(
            &all[PASTE_BEGIN.len()..all.len() - PASTE_END.len()],
            b"data"
        );
        // Payload containing the markers themselves must not gain more.
        let tricky = [PASTE_BEGIN, b"x", PASTE_END].concat();
        let all = decode(&encode_paste(PANE, &tricky, true));
        assert_eq!(
            all.len(),
            tricky.len() + PASTE_BEGIN.len() + PASTE_END.len()
        );
    }

    #[test]
    fn unbracketed_paste_has_no_markers() {
        let all = decode(&encode_paste(PANE, b"plain", false));
        assert_eq!(all, b"plain");
    }

    #[test]
    fn empty_paste_is_no_commands() {
        assert!(encode_paste(PANE, b"", true).is_empty());
        assert!(encode_paste(PANE, b"", false).is_empty());
    }
}
