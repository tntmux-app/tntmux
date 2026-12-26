//! A name that neither a shell nor tmux format expansion may rewrite.

pub const HOSTILE: &str = "it's a;b $(id) `id` #{pid} #(touch pwned) é";
