//! Text projections for comparisons with tmux captures.

/// Seed + deltas as text lines: deltas continue the last
/// NON-BLANK seed line (a control-mode `capture-pane -S` reply
/// pads with the blank screen rows below the cursor, which itself
/// sits at the end of the last content line), `\r\n` collapses to a
/// line end, trailing blank lines are trimmed (matching
/// `capture-pane -p` from the command line). Only meaningful for
/// append-only output: cursor movement and in-line rewrites are
/// renderer territory.
pub fn text_lines(seed: &[Vec<u8>], deltas: &[u8]) -> Vec<Vec<u8>> {
    let mut content = seed;
    while content.last().is_some_and(|l| l.is_empty()) {
        content = &content[..content.len() - 1];
    }
    let mut buf: Vec<u8> = Vec::new();
    for (i, line) in content.iter().enumerate() {
        if i > 0 {
            buf.push(b'\n');
        }
        buf.extend_from_slice(line);
    }
    buf.extend_from_slice(deltas);
    let mut lines: Vec<Vec<u8>> = buf
        .split(|&b| b == b'\n')
        .map(|l| l.strip_suffix(b"\r").unwrap_or(l).to_vec())
        .collect();
    while lines.last().is_some_and(|l| l.is_empty()) {
        lines.pop();
    }
    lines
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_lines_semantics() {
        // The capture pads to the screen bottom. Deltas continue the last nonblank line.
        let seed = vec![
            b"first".to_vec(),
            b"PROMPT> ".to_vec(),
            b"".to_vec(),
            b"".to_vec(),
        ];
        let deltas = b"typed\r\nout1\r\nout2\r\n";
        assert_eq!(
            text_lines(&seed, deltas),
            vec![
                b"first".to_vec(),
                b"PROMPT> typed".to_vec(),
                b"out1".to_vec(),
                b"out2".to_vec(),
            ]
        );
        assert!(text_lines(&[], &[]).is_empty());
    }
}
