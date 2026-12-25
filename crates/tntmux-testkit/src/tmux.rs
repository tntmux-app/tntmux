//! Builders for the control-mode wire protocol used by client tests.

use tntmux_core::control::layout::layout_checksum;
use tntmux_core::transport::Host;

use crate::{Call, Step};

/// Values tmux reports for a pane with visible cursor and no input modes set by its program.
pub const NORMAL_MODES: &str = "0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t";

pub fn host(name: &str) -> Host {
    Host {
        name: name.into(),
        ..Host::default()
    }
}

pub fn args(values: &[&str]) -> Vec<String> {
    values.iter().map(|value| (*value).into()).collect()
}

pub fn reply(body: &str) -> Vec<u8> {
    if body.is_empty() {
        b"%begin 1 0 1\n%end 1 0 1\n".to_vec()
    } else {
        format!("%begin 1 0 1\n{body}\n%end 1 0 1\n").into_bytes()
    }
}

pub fn version(output: &str) -> Call {
    Call::output(args(&["tmux", "-V"]), format!("{output}\n"))
}

pub fn listing(socket: Option<&str>, pid: u64) -> Call {
    let mut argv = args(&["tmux", "-u"]);
    if let Some(socket) = socket {
        argv.extend(args(&["-L", socket]));
    }
    argv.extend(args(&[
        "list-sessions",
        "-F",
        "#{session_id}\t#{session_windows}\t#{session_attached}\t#{session_created}\t#{pid}\t#{start_time}\t#{session_name}",
    ]));
    Call::output(argv, format!("$0\t1\t0\t101\t{pid}\t100\twork\n"))
}

pub fn attach(socket: Option<&str>, steps: Vec<Step>, status: Option<i32>) -> Call {
    let mut argv = args(&["tmux", "-u"]);
    if let Some(socket) = socket {
        argv.extend(args(&["-L", socket]));
    }
    argv.extend(args(&[
        "-C",
        "attach-session",
        "-t",
        "$0",
        "-f",
        "ignore-size",
    ]));
    Call::Open {
        argv,
        steps,
        status,
    }
}

/// A list-windows row for a window containing one pane.
pub fn window_row(
    window: u64,
    index: u32,
    active: bool,
    pane: u64,
    (cols, rows): (u32, u32),
    name: &str,
) -> String {
    let layout = format!("{cols}x{rows},0,0,{pane}");
    let layout = format!("{:04x},{layout}", layout_checksum(&layout));
    let active = u8::from(active);
    format!("@{window}\t{index}\t{active}\t{layout}\t{layout}\t{name}")
}

pub fn answer(steps: &mut Vec<Step>, command: &str, body: &str) {
    steps.push(Step::Expect(command.into()));
    steps.push(Step::Send(reply(body)));
}

pub fn answer_prefix(steps: &mut Vec<Step>, command_prefix: &str, body: &str) {
    steps.push(Step::ExpectPrefix(command_prefix.into()));
    steps.push(Step::Send(reply(body)));
}

pub fn capture(steps: &mut Vec<Step>, pane: u64, modes: &str, content: &str) {
    steps.push(Step::Expect(format!("display-message -p -t %{pane} '#{{mouse_standard_flag}}\t#{{mouse_button_flag}}\t#{{mouse_all_flag}}\t#{{mouse_sgr_flag}}\t#{{mouse_utf8_flag}}\t#{{cursor_x}}\t#{{cursor_y}}\t#{{cursor_flag}}\t#{{keypad_cursor_flag}}\t#{{keypad_flag}}\t#{{bracket_paste_flag}}\t#{{cursor_shape}}\t#{{cursor_blinking}}' ; capture-pane -p -e -J -S -1000 -t %{pane}")));
    let mut replies = reply(modes);
    replies.extend(reply(content));
    steps.push(Step::Send(replies));
}

/// Attach and seed one window containing one pane and ordinary modes.
pub fn seed(pid: u64, content: &str) -> Vec<Step> {
    let mut steps = vec![Step::Send(reply(""))];
    answer_prefix(
        &mut steps,
        "display-message -p '#{session_id}",
        &format!("$0\t{pid}\t100\t101\twork"),
    );
    answer_prefix(
        &mut steps,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "main"),
    );
    answer_prefix(
        &mut steps,
        "list-panes -s -F ",
        "%0\t@0\t0 bash\tshell café",
    );
    answer_prefix(&mut steps, "refresh-client -B 'tntmux-ptitle:", "");
    answer_prefix(&mut steps, "refresh-client -B 'tntmux-pcmd:", "");
    capture(&mut steps, 0, NORMAL_MODES, content);
    steps
}

/// Expect the client's orderly detach.
pub fn detach(steps: &mut Vec<Step>) {
    steps.push(Step::Expect("detach-client".into()));
    steps.push(Step::Eof);
}
