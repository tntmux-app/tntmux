"""Reports one clippy run's findings (cargo clippy --message-format=json, on stdin) for scripts/ci/lint.py clippy.

    clippy_report.py

Prints each warning or error as rustc renders it, and fails if there is any, as -D warnings does. Unlike -D warnings,
which stops at the first crate that fails, it reports every crate's findings, each once.
"""

import json
import re
import sys

# rustc's count of a crate's warnings, which follows them.
SUMMARY = re.compile(r"\d+ warnings? emitted$")


def findings(lines):
    """Each compiler message once: cargo reports a file's message for every target that compiles the file."""
    seen = set()
    for line in lines:
        if not line.startswith("{"):
            continue
        record = json.loads(line)
        message = (
            record.get("message")
            if record.get("reason") == "compiler-message"
            else None
        )
        if (
            not message
            or message["level"] not in ("warning", "error")
            or SUMMARY.match(message["message"])
        ):
            continue
        key = (
            message.get("rendered"),
            json.dumps(message["spans"], sort_keys=True),
        )
        if key not in seen:
            seen.add(key)
            yield message


def main(stdin=sys.stdin, stdout=sys.stdout):
    failed = False
    for message in findings(stdin):
        failed = True
        stdout.write(message.get("rendered") or message["message"] + "\n")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
