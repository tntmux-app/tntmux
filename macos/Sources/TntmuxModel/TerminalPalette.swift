/// Default 24-bit RGB terminal palette (`0x00RRGGBB`) shared by `tntmux-vt` session appearance
/// and the Metal renderer's default theme.
///
/// Replaces `libvterm`'s raw primary ANSI colors (such as `#0000E0` blue, which has under 2:1
/// contrast on `#0D0E12`) with balanced dark-theme colors so every non-black ANSI slot (1–15)
/// clears WCAG AA contrast (>= 4.5:1) against the default background and pure black.
public enum TerminalPalette {
    public static let defaultBackgroundRGB: UInt32 = 0x0D0E12
    public static let defaultForegroundRGB: UInt32 = 0xE6E8EE
    public static let boldHighbright: Bool = true

    /// Standard 16-entry ANSI palette (indices 0–7 normal, 8–15 bright).
    public static let ansi16: [UInt32] = [
        // Normal (0–7): black, red, green, yellow, blue, magenta, cyan, white
        0x1C1E26,
        0xE06C75,
        0x63C784,
        0xE5C07B,
        0x5FA8FF,
        0xC678DD,
        0x56B6C2,
        0xD0D5E0,
        // Bright (8–15): bright black through bright white
        0x767E92,
        0xF28B94,
        0x82DBA0,
        0xF3D496,
        0x8AC2FF,
        0xDA9DF0,
        0x78D4DF,
        0xF4F6FA,
    ]
}
