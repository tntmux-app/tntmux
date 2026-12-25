"""scripts/ci/lint.py: the prose check's rules (.vale.ini), the code check's (sgconfig.yml), clippy's glue, the link
check, the description check, and their ratchet, in a throwaway repository that holds this checkout's configuration and runs the pinned tools. The
checks that run a pinned tool run only on Linux x86-64, where the tools are pinned."""

import json
import os
import platform
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
LINUX_X86_64 = platform.system() == "Linux" and platform.machine() == "x86_64"


class LintRepository(unittest.TestCase):
    """A throwaway repository with lint.py, the configuration in CONFIG, and the repository's own installer."""

    CONFIG = []
    CHECK = ""

    def setUp(self):
        self.repo = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.repo)
        for path in self.CONFIG:
            (self.repo / path).parent.mkdir(parents=True, exist_ok=True)
            (shutil.copytree if (ROOT / path).is_dir() else shutil.copy)(
                ROOT / path, self.repo / path
            )
        (self.repo / "scripts/ci").mkdir(parents=True, exist_ok=True)
        shutil.copy(ROOT / "scripts/ci/lint.py", self.repo / "scripts/ci")
        # The repository's pins, and its own installer, which caches the pinned tools.
        for path in [
            "scripts/toolchain/pins.py",
            "android/gradle/libs.versions.toml",
        ]:
            (self.repo / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / path, self.repo / path)
        installer = self.repo / "scripts/toolchain/install.py"
        installer.write_text(
            "#!/usr/bin/env python3\n"
            "import os\n"
            "import sys\n\n"
            f'TARGET = "{ROOT}/scripts/toolchain/install.py"\n'
            "os.execv(TARGET, [TARGET, *sys.argv[1:]])\n"
        )
        installer.chmod(0o755)
        self.git("init", "-q")
        self.commit()

    def git(self, *args):
        return subprocess.run(
            ["git", "-c", "user.name=t", "-c", "user.email=t@t", *args],
            cwd=self.repo,
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()

    def write(self, path, text):
        (self.repo / path).parent.mkdir(parents=True, exist_ok=True)
        (self.repo / path).write_text(text)

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", "base")
        self.base = self.git("rev-parse", "HEAD")

    def lint(self, base=None, env=None):
        run = subprocess.run(
            ["scripts/ci/lint.py", self.CHECK, base or self.base],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=env,
        )
        return run.returncode, run.stdout + run.stderr

    def lint_tool(self, *command):
        script = 'eval "$(scripts/toolchain/install.py --env vale reviewdog ast-grep dprint 2>/dev/null)" && exec "$@"'
        return subprocess.run(
            ["bash", "-c", script, "lint", *command],
            cwd=self.repo,
            check=True,
            capture_output=True,
            text=True,
        ).stdout


@unittest.skipUnless(
    LINUX_X86_64, "Vale and reviewdog are pinned for Linux x86-64"
)
class ProseTest(LintRepository):
    CONFIG = [".vale.ini", ".vale"]
    CHECK = "prose"
    # A rule with a backlog, so at level warning, for the ratchet's tests, which then don't depend on which of the
    # project's rules still have one.
    BACKLOG = 'extends: existence\nmessage: "Fix the backlog."\nlevel: warning\ntokens:\n  - BACKLOG\n'

    def setUp(self):
        super().setUp()
        self.write(".vale/styles/TNTmux/Backlog.yml", self.BACKLOG)
        self.commit()

    def vale(self, path):
        """Each finding in the file, as (line, rule)."""
        run = self.lint_tool("vale", "--output=line", "--no-exit", path)
        return {
            (int(line.split(":")[1]), line.split(":")[3])
            for line in run.splitlines()
            if line.startswith(path)
        }

    def test_the_projects_rules_find_what_they_name_and_pass_their_lookalikes(
        self,
    ):
        cases = {
            "TNTmux.Todo": ("TODO: fix the race.", "The list of things to do."),
            "TNTmux.SectionNumber": (
                "See §5.1 for the rule.",
                "See the rule's own section.",
            ),
            "TNTmux.SectionAnchor": (
                "See [the timing](other.md#21-enter-timing).",
                "See [the timing](other.md#enter-timing).",
            ),
            "TNTmux.OwnerCitation": (
                "It waits a second (owner, 2026-11-12).",
                "The tile's owner decides its size.",
            ),
            "TNTmux.DecisionDate": (
                "It was decided on 2026-11-12.",
                "Version 2.1 was published 2026-11-12.",
            ),
            "TNTmux.PlanStep": (
                "This is item 22's linter.",
                "The first step reads the file.",
            ),
            "TNTmux.PlanningCode": (
                "This fixes App-12.",
                "It is licensed under Apache-2.0.",
            ),
            "TNTmux.PrivateReference": (
                "This fixes #123 for now.",
                "Upstream's tailscale#4129 explains it.",
            ),
            "TNTmux.Touch": ("Touch the key.", "Touch & hold the key."),
            "TNTmux.WordListCase": (
                "A kill ends it.",
                "The kill path ends it.",
            ),
        }
        for rule, (bad, good) in cases.items():
            with self.subTest(rule=rule):
                self.write("docs/rule.md", f"# Rule\n\n{bad}\n\n{good}\n")
                rules = self.vale("docs/rule.md")
                self.assertIn((3, rule), rules)
                self.assertNotIn((5, rule), rules)

    def test_an_adr_may_record_who_decided_what_and_when(self):
        self.write(
            "docs/adr/0001-a.md",
            "# A\n\nThe owner decided on 2026-11-12 (owner, 2026-11-12).\n",
        )
        self.assertFalse(
            {rule for _, rule in self.vale("docs/adr/0001-a.md")}
            & {"TNTmux.DecisionDate", "TNTmux.OwnerCitation"}
        )

    def test_code_is_read_by_its_comments_alone_and_leaves_their_code_spans_alone(
        self,
    ):
        self.write(
            "A.kt",
            "\n".join(
                [
                    "// We will see.",
                    'val text = "we will see [x](a.md#21-b)"',
                    "// Sends the `kill` signal.",
                    "",
                ]
            ),
        )
        self.assertEqual(
            {(1, "Google.We"), (1, "Google.Will")}, self.vale("A.kt")
        )

    def test_above_fails_a_reference_to_text_or_a_number_and_passes_a_place_on_screen(
        self,
    ):
        lines = [
            "Run it again (see above).",
            "The RSA note above covers it.",
            "It reads above 60 Hz.",
            "The banner sits above the row.",
            "The list above every tile.",
            "The toolbar is shown above it.",
        ]
        self.write("docs/a.md", "# A\n\n" + "\n\n".join(lines) + "\n")
        self.assertEqual(
            {(3, "TNTmux.Above"), (5, "TNTmux.Above"), (7, "TNTmux.Above")},
            self.vale("docs/a.md"),
        )
        for guide in ["docs/user-guide.md", "docs/user-guide-desktop.md"]:
            self.write(guide, "# Guide\n\nThe banner sits above the row.\n")
            self.assertEqual({(3, "Google.WordListCase")}, self.vale(guide))

    def test_the_word_list_copy_keeps_googles_entries_but_three(self):
        def entries(path):
            text = (ROOT / path).read_text()
            return [
                line
                for line in text[text.index("swap:") :].splitlines()[1:]
                if not line.lstrip().startswith("#")
            ]

        google = entries(".vale/styles/Google/WordListCase.yml")
        dropped = [
            line
            for line in google
            if line.split(":")[0]
            .strip("' ")
            .startswith(("above", "long press", "touch"))
        ]
        self.assertEqual(3, len(dropped))
        self.assertEqual(
            [line for line in google if line not in dropped],
            entries(".vale/styles/TNTmux/WordListCase.yml"),
        )

    def test_code_comments_may_name_androids_touch_events(self):
        self.write(
            "A.kt", "// A touch past the slop, or a long press, claims it.\n"
        )
        self.assertEqual(set(), self.vale("A.kt"))

    def test_the_vocabulary_passes_its_phrases_alone_and_leaves_headings_to_their_own_case(
        self,
    ):
        self.write(
            "docs/v.md",
            "# Panes and windows\n\n## Rust and compose\n\nCopilot CLI runs.\n\nThe CLI runs.\n\n"
            "Its menu: Kill pane ends it.\n\nIts menu: Copy copies it.\n\nAn Android device key.\n",
        )
        self.assertEqual(
            {
                (7, "Google.WordList"),
                (11, "Google.Colons"),
                (13, "Google.WordList"),
            },
            self.vale("docs/v.md"),
        )

    def test_markdown_records_an_exception_in_place(self):
        self.write(
            "docs/c.md",
            "\n".join(
                [
                    "# C",
                    "",
                    "It will see.",
                    "",
                    "<!-- vale Google.Will = NO -->",
                    "Its API's word: it will see.",
                    "<!-- vale Google.Will = YES -->",
                    "",
                    "It will see again.",
                    "",
                ]
            ),
        )
        self.assertEqual(
            {(3, "Google.Will"), (9, "Google.Will")}, self.vale("docs/c.md")
        )

    def test_a_backlog_rule_fails_only_on_the_lines_a_change_adds(self):
        self.write("docs/a.md", "# A\n\nA BACKLOG line.\n")
        self.commit()
        self.assertEqual(0, self.lint()[0])
        self.write(
            "docs/a.md", "# A\n\nA BACKLOG line.\n\nAnother BACKLOG line.\n"
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/a.md:5:9:TNTmux.Backlog", output)
        self.assertNotIn("docs/a.md:3:", output)

    def test_a_rule_whose_level_the_configuration_lowers_still_fails_an_added_line(
        self,
    ):
        with open(self.repo / ".vale.ini", "a") as config:
            config.write("\n[docs/*.md]\nTNTmux.Todo = warning\n")
        self.write("docs/a.md", "# A\n\nTODO: one.\n")
        self.commit()
        self.write("docs/a.md", "# A\n\nTODO: one.\n\nTODO: two.\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/a.md:5:1:TNTmux.Todo", output)
        self.assertNotIn("docs/a.md:3:", output)

    def test_the_ratchet_reads_its_diff_whatever_the_users_git_configuration(
        self,
    ):
        self.git("config", "diff.noprefix", "true")
        self.git("config", "diff.external", "false")
        self.git("config", "diff.renames", "false")
        text = "# A\n\nA BACKLOG line.\n" + "".join(
            f"\nLine {n}.\n" for n in range(10)
        )
        self.write("docs/a.md", text)
        self.commit()
        self.git("mv", "docs/a.md", "docs/b.md")
        self.write("docs/b.md", text + "\nAnother BACKLOG line.\n")
        code, output = self.lint()
        self.assertEqual(1, code, output)
        self.assertIn("docs/b.md:25:", output)
        self.assertNotIn("docs/b.md:3:", output)

    def test_a_file_name_outside_ascii_is_read(self):
        self.write("docs/café.md", "# Café\n\nWe will see.\n")
        code, output = self.lint()
        self.assertEqual(1, code, output)
        self.assertIn("docs/café.md:3:", output)

    def test_a_space_in_a_file_name_stops_the_check_with_the_fix(self):
        self.write("docs/a b.md", "# A\n\nWe will see.\n")
        code, output = self.lint()
        self.assertEqual(2, code)
        self.assertIn("rename 'docs/a b.md'", output)

    def test_a_file_deleted_in_the_worktree_is_skipped(self):
        self.write("docs/a.md", "# A\n")
        self.commit()
        (self.repo / "docs/a.md").unlink()
        with open(self.repo / ".vale.ini", "a") as config:
            config.write("\n# A comment.\n")
        self.assertEqual((0, ""), (self.lint()[0], ""))

    def test_off_linux_the_machines_own_tools_serve_only_at_the_pinned_versions_with_their_grammars(
        self,
    ):
        tools = self.lint_tool(
            "bash",
            "-c",
            'echo "$(dirname "$(command -v vale)") '
            '$(dirname "$(command -v reviewdog)") $VALE_GRAMMARS_PATH"',
        ).split()
        bin_dir = self.repo / ".fake-bin"
        bin_dir.mkdir()
        (bin_dir / "uname").write_text(
            '#!/bin/sh\n[ "$1" = -s ] && echo Darwin || echo arm64\n'
        )
        (bin_dir / "uname").chmod(0o755)
        self.write(".git/info/exclude", ".fake-bin/\n")
        self.write("A.kt", "// We will see.\n")
        path = f"{bin_dir}:{tools[0]}:{tools[1]}:/usr/bin:/bin"

        def lint(**env):
            run = subprocess.run(
                ["scripts/ci/lint.py", "prose", self.base],
                cwd=self.repo,
                capture_output=True,
                text=True,
                env={"PATH": path, "HOME": str(self.repo), **env},
            )
            return run.returncode, run.stdout + run.stderr

        code, output = lint()
        self.assertEqual(3, code, output)
        self.assertIn("lint.py: prose needs Vale's c grammar", output)
        code, output = lint(VALE_GRAMMARS_PATH=tools[2])
        self.assertEqual(1, code, output)
        self.assertIn("A.kt:1:4:Google.We", output)

    def test_an_untracked_file_is_read_whole(self):
        self.write("docs/new.md", "# New\n\nWe will see.\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/new.md:3:", output)

    def test_an_error_rule_reads_every_line_of_a_changed_file(self):
        self.write("docs/b.md", "# B\n\nTODO: describe it.\n")
        self.commit()
        self.write("docs/b.md", "# B\n\nTODO: describe it.\n\nA second line.\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/b.md:3:1:TNTmux.Todo", output)

    def test_a_change_to_the_configuration_reads_the_whole_tree(self):
        self.write("docs/b.md", "# B\n\nTODO: describe it.\n")
        self.commit()
        self.assertEqual(0, self.lint()[0])
        with open(self.repo / ".vale.ini", "a") as config:
            config.write("\n# A comment.\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/b.md:3:1:TNTmux.Todo", output)


@unittest.skipUnless(
    LINUX_X86_64, "ast-grep and reviewdog are pinned for Linux x86-64"
)
class CodeTest(LintRepository):
    CONFIG = [
        "sgconfig.yml",
        "lint",
        "scripts/ci/ast_grep_report.py",
        "scripts/ci/base_ref.py",
    ]
    CHECK = "code"
    # Rules with a backlog, so at level warning, for the ratchet's tests, which then don't depend on which of the
    # project's rules still have one.
    BACKLOG = {
        "bash": "[{kind: comment}, {kind: string}, {kind: heredoc_body}]",
        "python": "[{kind: comment}, {kind: string}]",
    }

    def setUp(self):
        super().setUp()
        for language, kinds in self.BACKLOG.items():
            self.write(
                f"lint/ast-grep/rules/{language}-backlog.yml",
                "\n".join(
                    [
                        f"id: {language}-backlog",
                        f"language: {language}",
                        "severity: warning",
                        "message: Fix the backlog.",
                        f"rule: {{any: {kinds}, regex: BACKLOG}}",
                        "",
                    ]
                ),
            )
        self.commit()

    def test_a_test_only_rule_reads_tests_alone(self):
        sleep = "fun f() { Thread.sleep(50) }\n"
        self.write("android/core/x/src/main/kotlin/A.kt", sleep)
        self.write("android/core/x/src/test/kotlin/ATest.kt", sleep)
        self.write("android/core/x/src/androidTest/kotlin/BTest.kt", sleep)
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertNotIn("src/main/kotlin/A.kt", output)
        # The rule's files are under test, not its level.
        for path in [
            "src/test/kotlin/ATest.kt",
            "src/androidTest/kotlin/BTest.kt",
        ]:
            self.assertRegex(
                output,
                re.escape(path)
                + r":1:11: (?:warning|error)\[kotlin-test-sleep\]",
            )

    def test_a_backlog_rule_fails_only_on_the_lines_a_change_adds(self):
        self.write("scripts/a.sh", "#!/bin/sh\n# A BACKLOG line.\nexit 0\n")
        self.commit()
        self.write(
            "scripts/a.sh",
            "#!/bin/sh\n# A BACKLOG line.\nexit 0\n# Another BACKLOG line.\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/a.sh:4:1: warning[bash-backlog]", output)
        self.assertNotIn("scripts/a.sh:2:", output)

    def test_a_fresh_historys_first_push_counts_every_line_as_added(self):
        self.write("scripts/a.sh", "#!/bin/sh\n# A BACKLOG line.\n")
        self.git("checkout", "-q", "--orphan", "fresh")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "root")
        zero = "0" * 40
        code, output = self.lint(zero)
        self.assertEqual(1, code)
        self.assertIn("scripts/a.sh:2:1: warning[bash-backlog]", output)
        # Anywhere else, an all-zero base names no commit.
        self.commit()
        code, output = self.lint(zero)
        self.assertEqual(2, code)
        self.assertIn("lint.py: an all-zero base names no commit", output)

    def test_a_line_added_inside_an_existing_heredoc_or_string_fails(self):
        self.write("scripts/a.sh", "#!/bin/sh\ncat <<'EOF'\nfirst\nlast\nEOF\n")
        self.write("scripts/b.py", 'x = """first\nlast\n"""\n')
        self.commit()
        self.write(
            "scripts/a.sh",
            "#!/bin/sh\ncat <<'EOF'\nfirst\nBACKLOG: more\nlast\nEOF\n",
        )
        self.write("scripts/b.py", 'x = """first\nBACKLOG.\nlast\n"""\n')
        code, output = self.lint()
        self.assertEqual(1, code, output)
        self.assertIn("scripts/a.sh:3:1: warning[bash-backlog]", output)
        self.assertIn("(lines 3-6)", output)
        self.assertIn("scripts/b.py:1:5: warning[python-backlog]", output)

    def test_an_error_rule_reads_every_line_of_a_changed_file(self):
        self.write(
            "android/a/src/main/kotlin/A.kt",
            "fun f() { GlobalScope.launch { } }\n",
        )
        self.commit()
        self.write(
            "android/a/src/main/kotlin/A.kt",
            "fun f() { GlobalScope.launch { } }\nval x = 1\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("A.kt:1:11: error[kotlin-global-scope]", output)

    def test_an_untracked_file_is_read_whole(self):
        self.write("scripts/b.py", 'print("BACKLOG")\n')
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/b.py:1:7: warning[python-backlog]", output)

    def test_an_exception_needs_its_rule_its_reason_and_a_finding_to_suppress(
        self,
    ):
        fetch = 'urllib.request.urlopen("https://example.com")'
        self.write(
            "scripts/c.py",
            "\n".join(
                [
                    "import urllib.request",
                    "# ast-grep-ignore: python-download -- it checks what it reads against pinned hashes",
                    fetch,
                    "",
                ]
            ),
        )
        code, output = self.lint()
        self.assertEqual(0, code, output)
        for comment in [
            "# ast-grep-ignore",
            "# ast-grep-ignore: python-download",
        ]:
            with self.subTest(comment=comment):
                self.write(
                    "scripts/c.py",
                    f"import urllib.request\n{comment}\n{fetch}\n",
                )
                code, output = self.lint()
                self.assertEqual(1, code)
                self.assertIn(
                    "scripts/c.py:2:1: error[python-suppression-reason]", output
                )
        self.write(
            "scripts/c.py",
            "# ast-grep-ignore: python-download -- nothing to suppress\nx = 1\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/c.py:1:1: error[unused-suppression]", output)

    def test_a_rule_that_fails_its_own_tests_fails_the_check(self):
        rule = self.repo / "lint/ast-grep/rules/kotlin-global-scope.yml"
        rule.write_text(
            rule.read_text().replace("^GlobalScope$", "^NoSuchScope$")
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("kotlin-global-scope", output)

    def test_a_rule_ast_grep_cannot_read_fails_the_check(self):
        self.write(
            "lint/ast-grep/rules/broken.yml",
            "id: broken\nlanguage: rust\nrule: {regex: '('}\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("unclosed group", output)


@unittest.skipUnless(LINUX_X86_64, "lychee is pinned for Linux x86-64")
class LinksTest(LintRepository):
    CONFIG = ["lychee.toml"]
    CHECK = "links"

    def test_a_link_to_a_missing_file_or_heading_fails(self):
        self.write(
            "docs/a.md",
            "# A\n\n## Its part\n\nSee [it](b.md), [its part](#its-part) and [the web](https://example.com/x).\n",
        )
        self.write("docs/b.md", "# B\n")
        self.assertEqual(0, self.lint()[0])
        for link, missing in [
            ("[gone](c.md)", "docs/c.md"),
            ("[no part](b.md#no-part)", "docs/b.md#no-part"),
        ]:
            with self.subTest(link=link):
                self.write("docs/d.md", f"# D\n\n{link}\n")
                code, output = self.lint()
                self.assertEqual(1, code)
                self.assertIn(missing, output)
        (self.repo / "docs/d.md").unlink()

    def test_a_deleted_file_still_in_the_index_is_left_out(self):
        self.write("docs/a.md", "# A\n")
        self.commit()
        (self.repo / "docs/a.md").unlink()
        self.assertEqual(0, self.lint()[0])

    def test_a_name_lychee_would_read_as_a_glob_fails(self):
        self.write("docs/a[1].md", "# A\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("lychee reads 'docs/a[1].md' as a glob", output)

    def test_markdown_the_export_leaves_out_is_left_to_the_lab(self):
        self.write(".gitattributes", "/lab/** export-ignore\n")
        self.write("lab/a.md", "# A\n\nSee [the plan](plan.md).\n")
        self.assertEqual(0, self.lint()[0])


@unittest.skipUnless(LINUX_X86_64, "ruff is pinned for Linux x86-64")
class PythonFormatTest(LintRepository):
    CONFIG = ["ruff.toml"]
    CHECK = "python-format"

    def test_unformatted_python_fails_and_formatted_passes(self):
        self.write("scripts/a.py", 'x = "hello"\n')
        self.assertEqual(0, self.lint()[0])
        self.write("scripts/a.py", "x=1+2\n")
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/a.py", output)

    def test_a_line_over_80_columns_fails(self):
        # 84 columns: passes Ruff's default 88-column limit, fails ruff.toml's 80-column limit.
        self.write(
            "scripts/wide.py",
            'x = ["' + "a" * 36 + '", "' + "b" * 36 + '"]\n',
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/wide.py", output)

    def test_deleted_and_third_party_python_files_are_skipped(self):
        self.write("scripts/gone.py", "x=1\n")
        self.write("third_party/ext/mod.py", "x=1\n")
        self.commit()
        (self.repo / "scripts/gone.py").unlink()
        self.assertEqual(0, self.lint()[0])


@unittest.skipUnless(LINUX_X86_64, "shfmt is pinned for Linux x86-64")
class ShellFormatTest(LintRepository):
    CHECK = "shell-format"

    def test_google_shell_style_passes_and_violations_fail(self):
        self.write(
            "scripts/ok.sh",
            "#!/usr/bin/env bash\n"
            'case "$1" in\n'
            "  a)\n"
            "    echo a \\\n"
            "      && echo b\n"
            "    ;;\n"
            "esac\n",
        )
        self.assertEqual(0, self.lint()[0])
        # 4-space indentation violates -i 2.
        self.write(
            "scripts/ok.sh",
            "#!/usr/bin/env bash\nif true; then\n    echo hi\nfi\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("scripts/ok.sh", output)
        # Unindented case branch violates -ci.
        self.write(
            "scripts/ok.sh",
            '#!/usr/bin/env bash\ncase "$1" in\na) echo a ;;\nesac\n',
        )
        self.assertEqual(1, self.lint()[0])
        # Trailing binary operator violates -bn.
        self.write(
            "scripts/ok.sh",
            "#!/usr/bin/env bash\necho a && \\\n  echo b\n",
        )
        self.assertEqual(1, self.lint()[0])

    def test_githooks_checked_and_deleted_or_third_party_skipped(self):
        self.write(
            "scripts/gone.sh", "#!/bin/sh\nif true; then\n    echo x\nfi\n"
        )
        self.write(
            "third_party/ext/a.sh", "#!/bin/sh\nif true; then\n    echo x\nfi\n"
        )
        self.commit()
        (self.repo / "scripts/gone.sh").unlink()
        self.assertEqual(0, self.lint()[0])
        self.write(
            ".githooks/pre-push", "#!/bin/sh\nif true; then\n    echo x\nfi\n"
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn(".githooks/pre-push", output)


@unittest.skipUnless(LINUX_X86_64, "dprint is pinned for Linux x86-64")
class MarkdownFormatTest(LintRepository):
    CONFIG = ["dprint.json"]
    CHECK = "markdown-format"

    def test_formatted_markdown_passes_and_wide_prose_fails(self):
        self.write("docs/a.md", "# Title\n\nShort paragraph.\n")
        self.assertEqual(0, self.lint()[0])
        self.write(
            "docs/a.md",
            "# Title\n\n" + " ".join(["word"] * 25) + "\n",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        self.assertIn("docs/a.md", output)

    def test_deleted_third_party_fixture_and_lab_only_markdown_are_skipped(
        self,
    ):
        self.write(".gitattributes", "/lab/** export-ignore\n")
        wide = "# Title\n\n" + " ".join(["word"] * 25) + "\n"
        self.write("docs/gone.md", wide)
        self.write("third_party/ext/readme.md", wide)
        self.write("scripts/programs/answer.md", wide)
        self.write("lab/notes.md", wide)
        self.commit()
        (self.repo / "docs/gone.md").unlink()
        self.assertEqual(0, self.lint()[0])

    def test_off_linux_dprint_and_plugin_digest_are_required(self):
        tools = self.lint_tool(
            "bash",
            "-c",
            'echo "$(dirname "$(command -v dprint)") $DPRINT_MARKDOWN_PLUGIN"',
        ).split()
        bin_dir = self.repo / ".fake-bin"
        bin_dir.mkdir()
        (bin_dir / "uname").write_text(
            '#!/bin/sh\n[ "$1" = -s ] && echo Darwin || echo arm64\n'
        )
        (bin_dir / "uname").chmod(0o755)
        self.write("docs/a.md", "# Title\n\nShort paragraph.\n")
        base_path = f"{bin_dir}:/usr/bin:/bin"
        # Without dprint on PATH: exit 3.
        code, output = self.lint(env={"PATH": base_path})
        self.assertEqual(3, code, output)
        self.assertIn("dprint", output)
        # With pinned dprint but no DPRINT_MARKDOWN_PLUGIN: exit 3.
        with_dprint = f"{bin_dir}:{tools[0]}:/usr/bin:/bin"
        code, output = self.lint(env={"PATH": with_dprint})
        self.assertEqual(3, code, output)
        self.assertIn("DPRINT_MARKDOWN_PLUGIN", output)
        # With a tampered plugin file (wrong SHA-256): exit 3.
        bad_plugin = self.repo / "bad.wasm"
        bad_plugin.write_bytes(b"not the pinned wasm")
        code, output = self.lint(
            env={
                "PATH": with_dprint,
                "DPRINT_MARKDOWN_PLUGIN": str(bad_plugin),
            }
        )
        self.assertEqual(3, code, output)
        self.assertIn("DPRINT_MARKDOWN_PLUGIN", output)
        # With pinned dprint and pinned plugin: passes.
        code, output = self.lint(
            env={
                "PATH": with_dprint,
                "DPRINT_MARKDOWN_PLUGIN": tools[1],
            }
        )
        self.assertEqual(0, code, output)


@unittest.skipUnless(LINUX_X86_64, "Vale is pinned for Linux x86-64")
class DescriptionsTest(LintRepository):
    CONFIG = [".vale.ini", ".vale", "scripts/ci/check_dco.py"]
    CHECK = "descriptions"

    def test_the_commits_since_the_base_follow_the_guide_and_vales_rules(self):
        self.git(
            "commit",
            "-q",
            "--allow-empty",
            "-m",
            "Fix the key\n\nThe owner decided this in item 22 (#12).",
        )
        self.assertEqual(0, self.lint()[0])
        agent = "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>\nSigned-off-by: t <t@t>"
        self.git(
            "commit",
            "-q",
            "--allow-empty",
            "-m",
            f"Fixed the key.\n\nWe fixed it.\n\n{agent}",
        )
        code, output = self.lint()
        self.assertEqual(1, code)
        for said in (
            "an agent's commit carries a Signed-off-by",
            "subject starts with 'Fixed'",
            "subject ends with a period",
            "message:3:1: Try to avoid using first-person plural like 'We'.",
        ):
            self.assertIn(said, output)

    def test_commits_before_the_base_are_left_alone(self):
        self.git("commit", "-q", "--allow-empty", "-m", "Fixed the key.")
        self.commit()
        self.assertEqual(0, self.lint()[0])


def disallowed(path, line):
    """clippy's JSON for a disallowed call at the line, as rustc renders it."""
    text = "use of a disallowed method `std::thread::sleep`"
    return json.dumps(
        {
            "reason": "compiler-message",
            "message": {
                "message": text,
                "level": "warning",
                "rendered": f"warning: {text}\n --> {path}:{line}:5\n",
                "code": {"code": "clippy::disallowed_methods"},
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


class ClippyTest(LintRepository):
    """lint.py clippy's glue, with a cargo that prints the findings it's given."""

    CONFIG = ["scripts/ci/clippy_report.py"]
    CHECK = "clippy"

    def clippy(self, findings, status=0):
        bin_dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, bin_dir)
        (bin_dir / "findings.jsonl").write_text(
            "".join(finding + "\n" for finding in findings)
        )
        (bin_dir / "cargo").write_text(
            f'#!/bin/sh\ncat "{bin_dir}/findings.jsonl"\nexit {status}\n'
        )
        (bin_dir / "cargo").chmod(0o755)
        return self.lint(
            env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}"}
        )

    def test_a_disallowed_call_fails_on_a_line_the_change_left_alone(self):
        self.write("src/a.rs", "fn a() {}\nfn b() {}\n")
        self.commit()
        code, output = self.clippy([disallowed("src/a.rs", 2)])
        self.assertEqual(1, code)
        self.assertIn(
            "warning: use of a disallowed method `std::thread::sleep`\n --> src/a.rs:2:5",
            output,
        )
        self.assertEqual(0, self.clippy([])[0])

    def test_a_failed_clippy_run_fails(self):
        self.assertEqual(1, self.clippy([], status=101)[0])


if __name__ == "__main__":
    unittest.main()
