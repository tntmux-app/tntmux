"""ast-grep's findings (ast-grep scan --json=stream, on stdin) at the given levels, as reviewdog's rdjsonl.

    ast_grep_report.py <level>...

Each finding keeps its node's whole range, so reviewdog's ratchet fails a line added inside an existing string or
heredoc. reviewdog prints each as `path:line:column: level[rule]: message`, with the node's lines when it spans more
than one.
"""

import json
import sys


def position(point):
    return {"line": point["line"] + 1, "column": point["column"] + 1}


def rdjson(finding):
    start, end = (
        position(finding["range"]["start"]),
        position(finding["range"]["end"]),
    )
    lines = (
        f" (lines {start['line']}-{end['line']})"
        if end["line"] > start["line"]
        else ""
    )
    return json.dumps(
        {
            "message": finding["message"],
            "location": {
                "path": finding["file"],
                "range": {"start": start, "end": end},
            },
            "severity": "ERROR"
            if finding["severity"] == "error"
            else "WARNING",
            "code": {"value": finding["ruleId"]},
            "original_output": f"{finding['file']}:{start['line']}:{start['column']}: "
            f"{finding['severity']}[{finding['ruleId']}]: {finding['message']}{lines}",
        }
    )


def main(levels, stdin=sys.stdin, stdout=sys.stdout):
    for line in stdin:
        if line.startswith("{"):
            finding = json.loads(line)
            if finding["severity"] in levels:
                stdout.write(rdjson(finding) + "\n")


if __name__ == "__main__":
    main(sys.argv[1:])
