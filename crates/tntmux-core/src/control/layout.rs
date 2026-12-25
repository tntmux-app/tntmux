//! tmux checksummed layout strings → pane tree.
//!
//! The strings come from `#{window_layout}` and `%layout-change`, for
//! example `b25d,80x24,0,0{40x24,0,0,0,39x24,41,0,1}`: a 4-hex-digit
//! checksum, a comma, then a cell. A cell is `WxH,X,Y` followed by
//! `,pane-number` (leaf; bare number, no `%` sigil), `{…}` (left-right
//! split), or `[…]` (top-bottom split), children comma-separated.
//! Mirrors tmux's `layout_parse.c`, including its quirk that a leaf's
//! `,number` is only a pane id when not followed by `x` (otherwise it's
//! the next sibling's width: tmux emits id-less cells in custom layout
//! specs).

use crate::control::frame::PaneId;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Geom {
    pub x: u16,
    pub y: u16,
    pub w: u16,
    pub h: u16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SplitDir {
    /// `{…}`: children side by side, left to right.
    LeftRight,
    /// `[…]`: children stacked, top to bottom.
    TopBottom,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Node {
    /// `pane` is `None` only in id-less custom layout specs; strings
    /// tmux emits for real windows always carry ids.
    Leaf { geom: Geom, pane: Option<PaneId> },
    Split {
        geom: Geom,
        dir: SplitDir,
        children: Vec<Node>,
    },
}

impl Node {
    pub fn geom(&self) -> Geom {
        match self {
            Node::Leaf { geom, .. } | Node::Split { geom, .. } => *geom,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Layout {
    pub checksum: u16,
    pub root: Node,
}

/// A boundary before the next sibling, in window-cell coordinates.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Divider {
    pub id: u32,
    pub vertical: bool,
    pub x: u16,
    pub y: u16,
    pub length: u16,
    pub target: Option<PaneId>,
    pub forward_capacity: u16,
}

impl Layout {
    pub fn dividers(&self) -> Vec<Divider> {
        fn capacity(node: &Node, axis: SplitDir) -> u16 {
            match node {
                Node::Leaf { geom, .. } => match axis {
                    SplitDir::LeftRight => geom.w.saturating_sub(1),
                    // Reserve a status row even when pane-border-status is off.
                    SplitDir::TopBottom => geom.h.saturating_sub(2),
                },
                Node::Split { dir, children, .. } => {
                    let sizes = children.iter().map(|child| capacity(child, axis));
                    if *dir == axis {
                        sizes.fold(0u16, u16::saturating_add)
                    } else {
                        sizes.min().unwrap_or(0)
                    }
                }
            }
        }
        // resize-pane walks to the nearest ancestor of the requested axis.
        // Do not cross a same-axis split when choosing a representative leaf.
        fn target(node: &Node, axis: SplitDir) -> Option<PaneId> {
            match node {
                Node::Leaf { pane, .. } => *pane,
                Node::Split { dir, children, .. } if *dir != axis => {
                    children.iter().find_map(|child| target(child, axis))
                }
                _ => None,
            }
        }
        fn walk(node: &Node, out: &mut Vec<Divider>) {
            if let Node::Split {
                geom,
                dir,
                children,
            } = node
            {
                for (index, child) in children
                    .iter()
                    .enumerate()
                    .take(children.len().saturating_sub(1))
                {
                    let g = child.geom();
                    let vertical = *dir == SplitDir::LeftRight;
                    out.push(Divider {
                        id: out.len() as u32,
                        vertical,
                        x: if vertical {
                            g.x.saturating_add(g.w)
                        } else {
                            geom.x
                        },
                        y: if vertical {
                            geom.y
                        } else {
                            g.y.saturating_add(g.h)
                        },
                        length: if vertical { geom.h } else { geom.w },
                        target: target(child, *dir),
                        forward_capacity: children[index + 1..]
                            .iter()
                            .map(|n| capacity(n, *dir))
                            .fold(0u16, u16::saturating_add),
                    });
                }
                for child in children {
                    walk(child, out);
                }
            }
        }
        let mut out = Vec::new();
        walk(&self.root, &mut out);
        out
    }
}

impl Layout {
    /// Leaves with pane ids, in layout order (depth-first): the
    /// cross-check surface against `list-panes -F`.
    pub fn panes(&self) -> Vec<(PaneId, Geom)> {
        let mut out = Vec::new();
        fn walk(node: &Node, out: &mut Vec<(PaneId, Geom)>) {
            match node {
                Node::Leaf { geom, pane } => {
                    if let Some(pane) = pane {
                        out.push((*pane, *geom));
                    }
                }
                Node::Split { children, .. } => {
                    for child in children {
                        walk(child, out);
                    }
                }
            }
        }
        walk(&self.root, &mut out);
        out
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LayoutError {
    /// Missing/short checksum prefix or no `,` after it.
    Header,
    /// Declared checksum doesn't match the body.
    Checksum { declared: u16, computed: u16 },
    /// Structural error at byte offset `pos`.
    Syntax { pos: usize, what: &'static str },
    /// A number doesn't fit its type.
    Overflow { pos: usize },
    /// Nesting beyond [`MAX_DEPTH`], which a real layout never reaches.
    TooDeep,
}

impl std::fmt::Display for LayoutError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            LayoutError::Header => write!(f, "bad layout header (want 4 hex digits + comma)"),
            LayoutError::Checksum { declared, computed } => {
                write!(
                    f,
                    "layout checksum {declared:04x} != computed {computed:04x}"
                )
            }
            LayoutError::Syntax { pos, what } => write!(f, "layout syntax at byte {pos}: {what}"),
            LayoutError::Overflow { pos } => write!(f, "layout number overflow at byte {pos}"),
            LayoutError::TooDeep => write!(f, "layout nested deeper than {MAX_DEPTH}"),
        }
    }
}

impl std::error::Error for LayoutError {}

/// Recursion guard; tmux can't split anywhere near this deep.
pub const MAX_DEPTH: usize = 128;

/// tmux's `layout_checksum` over the body (everything after `xxxx,`):
/// rotate right by one, add the byte, in a wrapping u16.
pub fn layout_checksum(body: &str) -> u16 {
    let mut csum: u16 = 0;
    for &b in body.as_bytes() {
        csum = (csum >> 1) + ((csum & 1) << 15);
        csum = csum.wrapping_add(u16::from(b));
    }
    csum
}

pub fn parse_layout(s: &str) -> Result<Layout, LayoutError> {
    let bytes = s.as_bytes();
    if bytes.len() < 5 || bytes[4] != b',' {
        return Err(LayoutError::Header);
    }
    let declared = match u16::from_str_radix(&s[..4], 16) {
        Ok(v) if bytes[..4].iter().all(u8::is_ascii_hexdigit) => v,
        _ => return Err(LayoutError::Header),
    };
    let body = &s[5..];
    let computed = layout_checksum(body);
    if computed != declared {
        return Err(LayoutError::Checksum { declared, computed });
    }

    let mut p = Parser {
        bytes: body.as_bytes(),
        pos: 0,
    };
    let root = p.cell(0)?;
    if p.pos != p.bytes.len() {
        return Err(LayoutError::Syntax {
            pos: 5 + p.pos,
            what: "trailing garbage after layout",
        });
    }
    Ok(Layout {
        checksum: declared,
        root,
    })
}

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Parser<'_> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn eat(&mut self, want: u8, what: &'static str) -> Result<(), LayoutError> {
        if self.peek() == Some(want) {
            self.pos += 1;
            Ok(())
        } else {
            Err(LayoutError::Syntax {
                pos: 5 + self.pos,
                what,
            })
        }
    }

    fn number<T>(&mut self) -> Result<T, LayoutError>
    where
        T: TryFrom<u64>,
    {
        let start = self.pos;
        while self.peek().is_some_and(|b| b.is_ascii_digit()) {
            self.pos += 1;
        }
        if self.pos == start {
            return Err(LayoutError::Syntax {
                pos: 5 + start,
                what: "expected a number",
            });
        }
        let text = std::str::from_utf8(&self.bytes[start..self.pos]).expect("ascii digits");
        let wide: u64 = text
            .parse()
            .map_err(|_| LayoutError::Overflow { pos: 5 + start })?;
        T::try_from(wide).map_err(|_| LayoutError::Overflow { pos: 5 + start })
    }

    /// One cell: `WxH,X,Y` + leaf pane id / `{…}` / `[…]`.
    fn cell(&mut self, depth: usize) -> Result<Node, LayoutError> {
        if depth > MAX_DEPTH {
            return Err(LayoutError::TooDeep);
        }
        let w: u16 = self.number()?;
        self.eat(b'x', "expected 'x' in WxH")?;
        let h: u16 = self.number()?;
        self.eat(b',', "expected ',' before X")?;
        let x: u16 = self.number()?;
        self.eat(b',', "expected ',' before Y")?;
        let y: u16 = self.number()?;
        let geom = Geom { x, y, w, h };

        match self.peek() {
            Some(b',') => {
                // `,digits` is a pane id unless the digits are followed
                // by `x`; then they're the next sibling's width and
                // this cell is an id-less leaf (tmux layout_parse.c).
                let saved = self.pos;
                self.pos += 1;
                let start = self.pos;
                while self.peek().is_some_and(|b| b.is_ascii_digit()) {
                    self.pos += 1;
                }
                if start == self.pos {
                    return Err(LayoutError::Syntax {
                        pos: 5 + self.pos,
                        what: "expected a pane number after ','",
                    });
                }
                if self.peek() == Some(b'x') {
                    self.pos = saved;
                    return Ok(Node::Leaf { geom, pane: None });
                }
                let text = std::str::from_utf8(&self.bytes[start..self.pos]).expect("ascii digits");
                let id: u64 = text
                    .parse()
                    .map_err(|_| LayoutError::Overflow { pos: 5 + start })?;
                Ok(Node::Leaf {
                    geom,
                    pane: Some(PaneId(id)),
                })
            }
            Some(open @ (b'{' | b'[')) => {
                let (dir, close) = if open == b'{' {
                    (SplitDir::LeftRight, b'}')
                } else {
                    (SplitDir::TopBottom, b']')
                };
                self.pos += 1;
                let mut children = vec![self.cell(depth + 1)?];
                while self.peek() == Some(b',') {
                    self.pos += 1;
                    children.push(self.cell(depth + 1)?);
                }
                self.eat(close, "unclosed split")?;
                Ok(Node::Split {
                    geom,
                    dir,
                    children,
                })
            }
            _ => Ok(Node::Leaf { geom, pane: None }),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Build a valid layout string by prefixing the real checksum.
    fn with_csum(body: &str) -> String {
        format!("{:04x},{body}", layout_checksum(body))
    }

    fn parse_body(body: &str) -> Result<Layout, LayoutError> {
        parse_layout(&with_csum(body))
    }

    #[test]
    fn single_pane() {
        let l = parse_body("80x24,0,0,5").unwrap();
        assert_eq!(
            l.root,
            Node::Leaf {
                geom: Geom {
                    x: 0,
                    y: 0,
                    w: 80,
                    h: 24
                },
                pane: Some(PaneId(5))
            }
        );
        assert_eq!(
            l.panes(),
            vec![(
                PaneId(5),
                Geom {
                    x: 0,
                    y: 0,
                    w: 80,
                    h: 24
                }
            )]
        );
    }

    #[test]
    fn two_pane_leftright() {
        let l = parse_body("80x24,0,0{40x24,0,0,0,39x24,41,0,1}").unwrap();
        let Node::Split {
            dir,
            children,
            geom,
        } = &l.root
        else {
            panic!("not a split: {:?}", l.root);
        };
        assert_eq!(*dir, SplitDir::LeftRight);
        assert_eq!(
            *geom,
            Geom {
                x: 0,
                y: 0,
                w: 80,
                h: 24
            }
        );
        assert_eq!(children.len(), 2);
        assert_eq!(
            l.panes(),
            vec![
                (
                    PaneId(0),
                    Geom {
                        x: 0,
                        y: 0,
                        w: 40,
                        h: 24
                    }
                ),
                (
                    PaneId(1),
                    Geom {
                        x: 41,
                        y: 0,
                        w: 39,
                        h: 24
                    }
                ),
            ]
        );
    }

    #[test]
    fn nested_topbottom_in_leftright() {
        let l =
            parse_body("160x48,0,0{80x48,0,0,0,79x48,81,0[79x24,81,0,1,79x23,81,25,2]}").unwrap();
        assert_eq!(
            l.panes(),
            vec![
                (
                    PaneId(0),
                    Geom {
                        x: 0,
                        y: 0,
                        w: 80,
                        h: 48
                    }
                ),
                (
                    PaneId(1),
                    Geom {
                        x: 81,
                        y: 0,
                        w: 79,
                        h: 24
                    }
                ),
                (
                    PaneId(2),
                    Geom {
                        x: 81,
                        y: 25,
                        w: 79,
                        h: 23
                    }
                ),
            ]
        );
        let Node::Split { children, .. } = &l.root else {
            panic!()
        };
        assert!(matches!(
            &children[1],
            Node::Split {
                dir: SplitDir::TopBottom,
                ..
            }
        ));
    }

    #[test]
    fn idless_leaf_before_sibling_disambiguates_on_x() {
        // `40x24,0,0` with no id, sibling follows: the `,39` is a width.
        let l = parse_body("80x24,0,0{40x24,0,0,39x24,41,0}").unwrap();
        let Node::Split { children, .. } = &l.root else {
            panic!()
        };
        assert_eq!(
            children.as_slice(),
            &[
                Node::Leaf {
                    geom: Geom {
                        x: 0,
                        y: 0,
                        w: 40,
                        h: 24
                    },
                    pane: None
                },
                Node::Leaf {
                    geom: Geom {
                        x: 41,
                        y: 0,
                        w: 39,
                        h: 24
                    },
                    pane: None
                },
            ]
        );
        assert!(l.panes().is_empty());
    }

    #[test]
    fn checksum_rejected_when_corrupted() {
        let good = with_csum("80x24,0,0,5");
        let bad = format!("{:04x},80x24,0,0,5", layout_checksum("80x24,0,0,5") ^ 1);
        assert!(parse_layout(&good).is_ok());
        assert!(matches!(
            parse_layout(&bad),
            Err(LayoutError::Checksum { .. })
        ));
    }

    #[test]
    fn header_shapes_rejected() {
        for s in [
            "",
            "abcd",
            "abc,80x24,0,0,5",
            "zzzz,80x24,0,0,5",
            "abcde80x24",
            ",",
        ] {
            let e = parse_layout(s).unwrap_err();
            assert!(
                matches!(e, LayoutError::Header | LayoutError::Checksum { .. }),
                "{s:?} → {e:?}"
            );
        }
    }

    #[test]
    fn every_strict_prefix_of_a_valid_string_errors_not_panics() {
        let full = with_csum("160x48,0,0{80x48,0,0,0,79x48,81,0[79x24,81,0,1,79x23,81,25,2]}");
        for cut in 0..full.len() {
            let prefix = &full[..cut];
            assert!(
                parse_layout(prefix).is_err(),
                "prefix {cut} unexpectedly parsed: {prefix:?}"
            );
        }
    }

    #[test]
    fn structural_garbage_rejected() {
        for body in [
            "80x24,0,0{40x24,0,0,0",   // unclosed brace
            "80x24,0,0{40x24,0,0,0]",  // mismatched close
            "80x24,0,0{}",             // empty split
            "80x24,0,0,5trailing",     // junk after id
            "80x24,0,0,5,6",           // second id
            "80x24",                   // geometry cut short
            "80y24,0,0,5",             // wrong separator
            "80x24,0,0{40x24,0,0,0,}", // trailing comma in split
        ] {
            assert!(parse_body(body).is_err(), "{body:?}");
        }
    }

    #[test]
    fn overflowing_numbers_rejected() {
        assert!(matches!(
            parse_body("99999x24,0,0,5"),
            Err(LayoutError::Overflow { .. })
        ));
        assert!(matches!(
            parse_body("80x24,0,0,99999999999999999999999999"),
            Err(LayoutError::Overflow { .. })
        ));
    }

    #[test]
    fn deep_nesting_hits_the_guard_not_the_stack() {
        // 200 nested `{…`: each level opens a split with one child.
        let mut body = String::new();
        for _ in 0..200 {
            body.push_str("80x24,0,0{");
        }
        body.push_str("80x24,0,0,1");
        for _ in 0..200 {
            body.push('}');
        }
        assert_eq!(parse_body(&body), Err(LayoutError::TooDeep));
    }

    #[test]
    fn checksum_matches_a_real_tmux_string() {
        // Captured verbatim from tmux 3.6 (`#{window_layout}`).
        let real = "8205,80x24,0,0{40x24,0,0,0,39x24,41,0,1}";
        let l = parse_layout(real).unwrap();
        assert_eq!(l.checksum, 0x8205);
        assert_eq!(l.panes().len(), 2);
    }
}
