"""Check DCO trailers, exact commit comparisons, trusted PR authorship, agents' commits, and change descriptions."""

import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import check_dco


BASE = "a" * 40
HEAD = "b" * 40
EARLIER = "c" * 40
SIGNED = "Signed-off-by: Contributor Example <contributor@example.com>"
AGENT = "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
ROOT = Path(__file__).resolve().parents[2]


def entry(sha, message, login="contributor"):
    return {
        "sha": sha,
        "author": {"login": login},
        "commit": {
            "author": {
                "name": "Contributor Example",
                "email": "contributor@example.com",
            },
            "message": message,
        },
    }


def request(
    association="COLLABORATOR",
    login="someone",
    account_type="User",
    title="Change",
    body="",
    number=42,
    commits=1,
):
    return {
        "number": number,
        "commits": commits,
        "author_association": association,
        "user": {"login": login, "type": account_type},
        "base": {"sha": BASE},
        "head": {"sha": HEAD},
        "title": title,
        "body": body,
    }


def vale_on_path():
    """PATH with the pinned Vale first, as dco.yml sets it up."""
    script = 'env=$(scripts/toolchain/install.py --env vale) && eval "$env" && printf %s "$PATH"'
    return subprocess.run(
        ["bash", "-c", script],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
    ).stdout


class CheckDcoTest(unittest.TestCase):
    def test_workflow_command_accepts_signed_and_rejects_unsigned_contributions(
        self,
    ):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            event = root / "event.json"
            event.write_text(json.dumps({"pull_request": request()}))
            response = root / "comparison.json"
            gh = root / "gh"
            gh.write_text('#!/bin/sh\ncat "$COMPARISON"\n')
            gh.chmod(0o755)
            vale = root / "vale"
            vale.write_text("#!/bin/sh\n")
            vale.chmod(0o755)
            env = dict(
                os.environ,
                PATH=str(root) + os.pathsep + os.environ["PATH"],
                COMPARISON=str(response),
                GITHUB_EVENT_PATH=str(event),
                GITHUB_REPOSITORY="example/project",
            )
            cases = [
                (request(), "Change\n\n" + SIGNED, 0, ""),
                (request(), "Change", 1, "Missing author sign-off on " + HEAD),
                (request("MEMBER"), "Change", 0, ""),
                (
                    request("MEMBER"),
                    "Change\n\n" + AGENT + "\n" + SIGNED,
                    1,
                    "an agent's commit carries",
                ),
                (
                    request("MEMBER", title="Changes things."),
                    "Change",
                    1,
                    "the PR's title ends with a period",
                ),
                (
                    request(
                        "MEMBER",
                        login="dependabot[bot]",
                        account_type="Bot",
                        title="Bumps x.",
                    ),
                    "Bumped x",
                    0,
                    "",
                ),
            ]
            for pull, message, status, said in cases:
                with self.subTest(pull=pull, message=message):
                    event.write_text(json.dumps({"pull_request": pull}))
                    response.write_text(json.dumps([[entry(HEAD, message)]]))
                    result = subprocess.run(
                        [sys.executable, "scripts/ci/check_dco.py"],
                        cwd=ROOT,
                        env=env,
                        capture_output=True,
                        text=True,
                        timeout=10,
                    )
                    self.assertEqual(status, result.returncode, result.stderr)
                    self.assertIn(said, result.stderr)

    def test_checks_every_new_commit_even_if_the_latest_is_signed(self):
        self.assertEqual(
            [EARLIER],
            check_dco.missing_signoffs(
                [
                    entry(EARLIER, "Earlier change"),
                    entry(HEAD, "Later change\n\n" + SIGNED),
                ]
            ),
        )

    def test_accepts_the_authors_signoff_after_another_trailer(self):
        self.assertEqual(
            [],
            check_dco.missing_signoffs(
                [entry(HEAD, "Change\n\nReviewed-by: Reviewer\n" + SIGNED)]
            ),
        )

    def test_requires_author_identity_and_a_real_trailer(self):
        for message in (
            "Change\n\n" + SIGNED.replace("Contributor Example", "Reviewer"),
            "Change\n\n" + SIGNED.replace("contributor@", "other@"),
            "Change\n\n" + SIGNED + "\n\nFurther prose.",
        ):
            with self.subTest(message=message):
                self.assertEqual(
                    [HEAD], check_dco.missing_signoffs([entry(HEAD, message)])
                )

    def test_uses_pr_author_association_and_the_real_bot_identity(self):
        for association in ("OWNER", "MEMBER"):
            self.assertTrue(check_dco.exempt(request(association)))
        self.assertTrue(
            check_dco.exempt(
                request(login="dependabot[bot]", account_type="Bot")
            )
        )
        self.assertFalse(check_dco.exempt(request(login="dependabot[bot]")))
        self.assertTrue(
            check_dco.exempt(
                request(login="tntmux-renovate[bot]", account_type="Bot")
            )
        )
        self.assertFalse(
            check_dco.exempt(request(login="tntmux-renovate[bot]"))
        )
        self.assertTrue(
            check_dco.exempt(
                request(login="tntmux-app-renovate[bot]", account_type="Bot")
            )
        )
        self.assertFalse(
            check_dco.exempt(request(login="tntmux-app-renovate[bot]"))
        )
        self.assertFalse(
            check_dco.exempt(request(login="another[bot]", account_type="Bot"))
        )

    def test_an_agents_commit_carries_no_signoff(self):
        self.assertEqual(
            [],
            check_dco.agents_signoffs(
                [
                    entry(HEAD, "Change\n\n" + AGENT),
                    entry(EARLIER, "Change\n\n" + SIGNED),
                ]
            ),
        )
        for message in (
            "Change\n\n" + AGENT + "\n" + SIGNED,
            "Change\n\nCo-authored-by: Claude <NoReply@Anthropic.com>\nSigned-off-by: Someone <s@x>",
        ):
            with self.subTest(message=message):
                self.assertEqual(
                    1, len(check_dco.agents_signoffs([entry(HEAD, message)]))
                )
        self.assertEqual(
            1,
            len(
                check_dco.agents_signoffs(
                    [entry(HEAD, "Change\n\n" + SIGNED, login="tntmux-agent")]
                )
            ),
        )
        with patch.object(check_dco, "AGENT_ACCOUNTS", {"agents"}):
            self.assertEqual(
                1,
                len(
                    check_dco.agents_signoffs(
                        [entry(HEAD, "Change\n\n" + SIGNED, login="agents")]
                    )
                ),
            )
            self.assertEqual(
                [],
                check_dco.agents_signoffs([entry(HEAD, "Change\n\n" + SIGNED)]),
            )

    def test_subjects_are_short_orders_with_an_optional_area(self):
        for subject in (
            "Fix the keyboard's first key",
            "ci: Pin Vale",
            "docs/ci: Describe the link check",
            "Embed the fonts",
            "Always run the smoke",
            "Process each frame",
            "Don't retry a refusal",
            "Merge branch 'main' into x",
            'Revert "Pin Vale"',
            "Reseed the fake",
            "Unalias x",
        ):
            with self.subTest(subject=subject):
                self.assertEqual([], check_dco.subject_problems(subject, "it"))
        for subject, said in (
            ("Fixed the key", "starts with 'Fixed'"),
            ("Fixes the key", "starts with 'Fixes'"),
            ("ci: Fixing the key", "starts with 'Fixing'"),
            ("The key's fix", "starts with 'The'"),
            ("A fix", "starts with 'A'"),
            ("Fix the key.", "ends with a period"),
            ("ci: ", "is empty"),
            ("Fixed: the key", "starts with 'Fixed'"),
            ("Monitoring x", "starts with 'Monitoring'"),
        ):
            with self.subTest(subject=subject):
                self.assertIn(
                    said, " ".join(check_dco.subject_problems(subject, "it"))
                )

    def test_a_blank_line_follows_the_subject(self):
        self.assertEqual(
            [], check_dco.message_problems(entry(HEAD, "Fix x\n\nWhy."))
        )
        self.assertIn(
            "runs onto a second line",
            check_dco.message_problems(entry(HEAD, "Fix x\nWhy."))[0],
        )

    def test_a_body_keeps_its_line_numbers_without_its_subject_or_trailers(
        self,
    ):
        self.assertEqual(
            "\n\nWhy.",
            check_dco.message_body(
                "Fix x\n\nWhy.\n\n" + AGENT + "\n" + SIGNED + "\n"
            ),
        )
        # Trailers come only from the last paragraph, which may hold prose too.
        self.assertEqual(
            "\n\n" + SIGNED + "\n\nMore.",
            check_dco.message_body("Fix x\n\n" + SIGNED + "\n\nMore."),
        )
        self.assertEqual(
            "\n\nWhy.", check_dco.message_body("Fix x\n\nWhy.\n" + SIGNED)
        )

    @unittest.skipUnless(
        platform.system() == "Linux" and platform.machine() == "x86_64",
        "Vale is pinned for Linux x86-64",
    )
    def test_vale_reads_the_bodies_with_the_history_rules_off(self):
        message = (
            # ast-grep-ignore: python-citation -- the description check allows these citations
            "Fix x\n\nThe owner decided on 2026-11-03, in item 22 (#123) and App-12.\nWe fixed it.\n\n"
            + AGENT
        )
        with patch.dict(os.environ, PATH=vale_on_path()):
            found = check_dco.description_problems(
                [entry(HEAD, message)],
                "Fix x",
                "I reviewed and tested every line.\r\n\r\nWe added it.\r\n\r\nThis will break.\r\n",
            )
        self.assertEqual(
            [
                f"commit {HEAD[:12]}'s message:4:1: Try to avoid using first-person plural like 'We'. "
                "(Google.We)",
                "the PR's body:5:6: Avoid using 'will'. (Google.Will)",
            ],
            found,
        )

    def test_paginates_the_exact_comparison_and_requires_every_commit(self):
        earlier = entry(EARLIER, "Earlier")
        head = entry(HEAD, "Latest")
        pages = [[earlier], [head]]
        result = subprocess.CompletedProcess([], 0, json.dumps(pages))
        with patch.object(
            check_dco.subprocess, "run", return_value=result
        ) as github:
            self.assertEqual(
                [earlier, head],
                check_dco.compare_commits(
                    "example/project", request(number=17, commits=2)
                ),
            )
        self.assertEqual(
            [
                "gh",
                "api",
                "--paginate",
                "--slurp",
                "repos/example/project/pulls/17/commits?per_page=100",
            ],
            github.call_args.args[0],
        )
        for incomplete in (
            [[earlier]],
            [[earlier], [earlier]],
            [[earlier], [entry(BASE, "Other")]],
            [],
        ):
            with self.subTest(incomplete=incomplete):
                bad_result = subprocess.CompletedProcess(
                    [], 0, json.dumps(incomplete)
                )
                with patch.object(
                    check_dco.subprocess, "run", return_value=bad_result
                ):
                    with self.assertRaisesRegex(
                        ValueError, "did not return all commits"
                    ):
                        check_dco.compare_commits(
                            "example/project", request(number=17, commits=2)
                        )
        for bad_shape in ({}, [{"commits": [head]}]):
            with self.subTest(bad_shape=bad_shape):
                bad_result = subprocess.CompletedProcess(
                    [], 0, json.dumps(bad_shape)
                )
                with patch.object(
                    check_dco.subprocess, "run", return_value=bad_result
                ):
                    with self.assertRaisesRegex(
                        ValueError, "unexpected commit list"
                    ):
                        check_dco.compare_commits(
                            "example/project", request(number=17, commits=1)
                        )
        for bad_request in (
            request(number=True),
            request(number=0),
            request(commits=True),
            request(commits=-1),
            {**request(), "head": {"sha": None}},
            {**request(), "head": {"sha": "not-a-sha"}},
        ):
            with self.subTest(bad_request=bad_request):
                with self.assertRaises(ValueError):
                    check_dco.compare_commits("example/project", bad_request)
        missing_commits = request()
        del missing_commits["commits"]
        with self.assertRaises(KeyError):
            check_dco.compare_commits("example/project", missing_commits)
