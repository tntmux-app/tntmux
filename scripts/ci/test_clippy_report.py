"""scripts/ci/clippy_report.py: which of clippy's findings fail, and in what form."""

import io
import json
import unittest

import clippy_report


def message(code, text, path="crates/a/src/lib.rs", line=3, level="warning"):
    rendered = f"{level}: {text}\n --> {path}:{line}:5\n"
    return json.dumps(
        {
            "reason": "compiler-message",
            "message": {
                "message": text,
                "level": level,
                "rendered": rendered,
                "code": {"code": code} if code else None,
                "spans": [
                    {
                        "file_name": path,
                        "line_start": line,
                        "column_start": 5,
                        "is_primary": True,
                    }
                ],
                "children": [],
            },
        }
    )


SLEEP = message(
    "clippy::disallowed_methods",
    "use of a disallowed method `std::thread::sleep`",
)


class ClippyReportTest(unittest.TestCase):
    def run_report(self, lines):
        printed = io.StringIO()
        code = clippy_report.main(io.StringIO("\n".join(lines)), printed)
        return code, printed.getvalue()

    def test_every_warning_or_error_fails_as_rustc_renders_it(self):
        for line in [
            SLEEP,
            message("clippy::needless_return", "unneeded `return` statement"),
            message(
                "unfulfilled_lint_expectations",
                "this lint expectation is unfulfilled",
            ),
            message(
                "E0425", "cannot find value `x` in this scope", level="error"
            ),
            message(
                "clippy::disallowed_methods",
                "use of a disallowed method",
                level="error",
            ),
        ]:
            with self.subTest(line=line):
                code, printed = self.run_report(
                    [line, '{"reason": "build-finished", "success": false}']
                )
                self.assertEqual(1, code)
                self.assertEqual(
                    json.loads(line)["message"]["rendered"], printed
                )

    def test_a_file_compiled_for_several_targets_reports_each_finding_once(
        self,
    ):
        code, printed = self.run_report(
            [
                SLEEP,
                SLEEP,
                message("clippy::disallowed_methods", "other", line=9),
            ]
        )
        self.assertEqual(1, code)
        self.assertEqual(
            [" --> crates/a/src/lib.rs:3:5", " --> crates/a/src/lib.rs:9:5"],
            [line for line in printed.splitlines() if line.startswith(" --> ")],
        )

    def test_summaries_and_other_records_are_not_findings(self):
        summary = json.dumps(
            {
                "reason": "compiler-message",
                "message": {
                    "message": "2 warnings emitted",
                    "level": "warning",
                    "rendered": "warning: 2 warnings emitted\n",
                    "code": None,
                    "spans": [],
                    "children": [],
                },
            }
        )
        artifact = json.dumps(
            {"reason": "compiler-artifact", "target": {"name": "a"}}
        )
        self.assertEqual(
            (0, ""),
            self.run_report([summary, artifact, "Compiling a v0.1.0", ""]),
        )


if __name__ == "__main__":
    unittest.main()
