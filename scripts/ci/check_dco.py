"""Check a pull request's commits and description for DCO sign-offs, agents' commits, and change descriptions.

    check_dco.py                   the pull request in GITHUB_EVENT_PATH, as dco.yml runs it
    check_dco.py --commits <base>  the commits since base, as scripts/ci/lint.py descriptions runs it

Every pull request's commits pass two checks, members' included:
- An agent's commit carries no Signed-off-by: a sign-off is a person's certification.
- Unless a bot opened the PR, commit subjects and the PR's title follow Google's guide to change descriptions, with an
  optional `area:` prefix, and Vale (.vale.ini, on PATH) reads the commit bodies and the PR's body.
Then every commit in a PR from anyone but a member, the owner or a dependency bot carries its author's sign-off.
"""

import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


SHA = re.compile(r"[0-9a-f]{40}")
DEPENDENCY_BOTS = {
    "dependabot[bot]",
    "tntmux-renovate[bot]",
    "tntmux-app-renovate[bot]",
}
# A commit is an agent's when a co-author trailer names one of these agents' addresses (Claude's), or when one of the
# agents' GitHub accounts wrote it. Optional GitHub logins for dedicated agent machine-user accounts live in
# AGENT_ACCOUNTS.
AGENT_COAUTHORS = {"noreply@anthropic.com"}
AGENT_ACCOUNTS = {"tntmux-agent"}
# An optional area prefix, such as `ci: ` or `docs/ci: `.
AREA = re.compile(r"[a-z0-9][a-z0-9/._-]*: ")
# Orders whose ending looks like a past tense, a gerund, or the third person. A prefix such as re- or un- keeps them
# orders.
ORDERS = {
    "bleed",
    "breed",
    "embed",
    "exceed",
    "feed",
    "heed",
    "need",
    "proceed",
    "seed",
    "shed",
    "shred",
    "speed",
    "succeed",
    "bring",
    "cling",
    "fling",
    "ping",
    "ring",
    "sing",
    "sling",
    "spring",
    "sting",
    "string",
    "swing",
    "wring",
    "alias",
    "always",
    "bias",
}
# A description records a change's history, as an ADR does, so it may cite the PRs, plans, and decisions involved.
# Vale's rules for those stay off; any other rule a description breaks fails it.
HISTORY_RULES = [
    "TNTmux.DecisionDate",
    "TNTmux.OwnerCitation",
    "TNTmux.PlanStep",
    "TNTmux.PlanningCode",
    "TNTmux.PrivateReference",
    "TNTmux.SectionAnchor",
    "TNTmux.SectionNumber",
]
# Pull request bodies are written by people describing their own review and testing, so allow first-person pronouns.
PR_BODY_RULES = [*HISTORY_RULES, "Google.FirstPerson", "Google.We"]
VALE_CONFIG = Path(__file__).resolve().parents[2] / ".vale.ini"


def exempt(request):
    """Use the PR author's association and account type from the GitHub event."""
    if request["author_association"] in {"OWNER", "MEMBER"}:
        return True
    author = request["user"]
    return author["type"] == "Bot" and author["login"] in DEPENDENCY_BOTS


def compare_commits(repository, request):
    number = request["number"]
    head = request["head"]["sha"]
    expected = request["commits"]
    if isinstance(number, bool) or not isinstance(number, int) or number < 1:
        raise ValueError("the pull request must have a positive integer number")
    if not isinstance(head, str) or not SHA.fullmatch(head):
        raise ValueError("the pull request must name an exact head commit")
    if (
        isinstance(expected, bool)
        or not isinstance(expected, int)
        or expected < 0
    ):
        raise ValueError(
            "the pull request commit count must be a non-negative integer"
        )
    # Fetch immutable commit data from the pulls endpoint so cross-fork PRs resolve cleanly.
    # No pull request files are checked out or executed.
    result = subprocess.run(
        [
            "gh",
            "api",
            "--paginate",
            "--slurp",
            f"repos/{repository}/pulls/{number}/commits?per_page=100",
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=True,
        timeout=90,
    )
    pages = json.loads(result.stdout)
    if not isinstance(pages, list) or not all(
        isinstance(page, list) for page in pages
    ):
        raise ValueError("GitHub returned an unexpected commit list")
    commits = [commit for page in pages for commit in page]
    if (
        len(commits) != expected
        or len({commit["sha"] for commit in commits}) != len(commits)
        or (commits and not any(commit["sha"] == head for commit in commits))
    ):
        raise ValueError(
            "GitHub did not return all commits for the requested pull request"
        )
    return commits


def local_commits(base):
    """The commits since base, oldest first, in the compare API's shape, without GitHub's account."""
    shas = subprocess.run(
        ["git", "rev-list", "--reverse", f"{base}..HEAD"],
        capture_output=True,
        text=True,
        check=True,
        timeout=30,
    ).stdout.split()
    commits = []
    for sha in shas:
        name, email, message = subprocess.run(
            ["git", "log", "-1", "--format=%an%x00%ae%x00%B", sha],
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=True,
            timeout=10,
        ).stdout.split("\0", 2)
        commits.append(
            {
                "sha": sha,
                "author": None,
                "commit": {
                    "author": {"name": name, "email": email},
                    "message": message,
                },
            }
        )
    return commits


def trailers(message):
    """The message's trailers, as (lowercase key, value) pairs, as git reads them."""
    parsed = subprocess.run(
        ["git", "-c", "trailer.separators=:", "interpret-trailers", "--parse"],
        input=message,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=True,
        timeout=10,
    ).stdout
    return [
        (key.strip().lower(), value.strip())
        for line in parsed.splitlines()
        for key, _, value in [line.partition(":")]
    ]


def missing_signoffs(commits):
    missing = []
    for entry in commits:
        author = entry["commit"]["author"]
        identity = f"{author['name']} <{author['email']}>"
        if identity not in {
            value
            for key, value in trailers(entry["commit"]["message"])
            if key == "signed-off-by"
        }:
            missing.append(entry["sha"])
    return missing


def agents_signoffs(commits):
    """The agents' commits that carry a Signed-off-by, each with the fix."""
    problems = []
    for entry in commits:
        found = trailers(entry["commit"]["message"])
        coauthors = {
            email.lower()
            for key, value in found
            if key == "co-authored-by"
            for email in re.findall(r"<([^>]+)>", value)
        }
        account = (entry.get("author") or {}).get("login")
        if (coauthors & AGENT_COAUTHORS or account in AGENT_ACCOUNTS) and any(
            k == "signed-off-by" for k, _ in found
        ):
            problems.append(
                f"commit {entry['sha'][:12]}: an agent's commit carries a Signed-off-by, which only a "
                "person can give. Remove it; or, to certify the change as your own, drop the AI "
                "co-author trailer, sign off, and disclose the AI use in the PR."
            )
    return problems


def subject_problems(subject, what):
    """Where a subject or title breaks Google's guide to change descriptions: a short order, with no period."""
    area = AREA.match(subject)
    rest = subject[area.end() :] if area else subject
    word = re.match(r"[A-Za-z]+", rest)
    first = word.group(0).lower() if word else ""
    order = first in ORDERS or re.sub(r"^(?:de|pre|re|un)", "", first) in ORDERS
    problems = []
    if not rest.strip():
        problems.append(
            f"{what} is empty: summarize the change as an order, such as 'Fix the ...'."
        )
    elif not order and (
        first in {"a", "an", "the", "this"}
        or first.endswith(("ed", "ing"))
        or re.search(r"[^su]s$", first)
    ):
        problems.append(
            f"{what} starts with '{word.group(0)}': write it as an order, such as 'Fix the ...', "
            "not 'Fixed', 'Fixes', 'Fixing' or 'The fix'."
        )
    if subject.rstrip().endswith("."):
        problems.append(f"{what} ends with a period: drop it.")
    return problems


def message_problems(entry):
    """Where a commit message's form breaks the guide."""
    lines = entry["commit"]["message"].split("\n")
    what = f"commit {entry['sha'][:12]}'s subject"
    problems = subject_problems(lines[0], what)
    if len(lines) > 1 and lines[1].strip():
        problems.append(
            f"{what} runs onto a second line: leave a blank line between the subject and the body."
        )
    return problems


def message_body(message):
    """The message with its subject line and its trailers blanked, so its other lines keep their numbers."""
    found = set(trailers(message))
    lines = [""] + message.rstrip("\n").split("\n")[1:]
    for index, line in enumerate(lines):
        key, separator, value = line.partition(":")
        if separator and (key.strip().lower(), value.strip()) in found:
            lines[index] = ""
    return "\n".join(lines).rstrip("\n")


def vale_problems(texts):
    """Vale's findings in each (label, Markdown text[, skipped rules]), one `label:line:column:` line each."""
    with tempfile.TemporaryDirectory() as directory:
        paths = {}
        for index, entry in enumerate(texts):
            if len(entry) == 3:
                label, text, skipped = entry
            else:
                label, text = entry
                skipped = HISTORY_RULES
            if text.strip():
                off = "".join(f"<!-- vale {rule} = NO -->" for rule in skipped)
                path = Path(directory, f"{index}.md")
                # The first line turns the skipped rules off, so each reported line is one past the text's own.
                path.write_text(off + "\n" + text, encoding="utf-8")
                paths[path.name] = label
        if not paths:
            return []
        output = subprocess.run(
            [
                "vale",
                "--config",
                str(VALE_CONFIG),
                "--output=line",
                "--no-exit",
                *(str(Path(directory, name)) for name in paths),
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=True,
            timeout=120,
        ).stdout
    problems = []
    for line in output.splitlines():
        path, number, column, rule, message = line.split(":", 4)
        problems.append(
            f"{paths[Path(path).name]}:{int(number) - 1}:{column}: {message} ({rule})"
        )
    return problems


def description_problems(commits, title=None, body=None):
    """Where the commits' messages, and the PR's title and body when given, break the guide or Vale's rules."""
    problems = [
        problem for entry in commits for problem in message_problems(entry)
    ]
    texts = [
        (
            f"commit {entry['sha'][:12]}'s message",
            message_body(entry["commit"]["message"]),
            HISTORY_RULES,
        )
        for entry in commits
    ]
    if title is not None:
        problems += subject_problems(title, "the PR's title")
        texts.append(
            (
                "the PR's body",
                (body or "").replace("\r\n", "\n"),
                PR_BODY_RULES,
            )
        )
    return problems + vale_problems(texts)


def report(problems, missing):
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        print(
            "Edit the PR's title or body on GitHub, which reruns this check. Reword a commit with git rebase "
            "--interactive, then git push --force-with-lease. To keep a Vale rule's finding on purpose, put "
            "<!-- vale Rule.Name = NO --> before it and <!-- vale Rule.Name = YES --> after it, with the reason.",
            file=sys.stderr,
        )
    if missing:
        print(
            "Missing author sign-off on " + ", ".join(missing), file=sys.stderr
        )
        print(
            "Review your commits, then run git rebase --force-rebase --signoff against the PR base "
            "and git push --force-with-lease on your PR branch.",
            file=sys.stderr,
        )
    return 1 if problems or missing else 0


def main(argv):
    try:
        if argv[:1] == ["--commits"] and len(argv) == 2:
            commits = local_commits(argv[1])
            return report(
                agents_signoffs(commits) + description_problems(commits), []
            )
        if argv:
            raise ValueError("usage: check_dco.py [--commits <base>]")
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        request = event["pull_request"]
        commits = compare_commits(os.environ["GITHUB_REPOSITORY"], request)
        problems = agents_signoffs(commits)
        if request["user"]["type"] != "Bot":
            problems += description_problems(
                commits, request["title"], request["body"]
            )
        missing = [] if exempt(request) else missing_signoffs(commits)
    except (
        KeyError,
        OSError,
        TypeError,
        ValueError,
        subprocess.SubprocessError,
    ) as error:
        print(f"DCO check failed: {error}", file=sys.stderr)
        return 1
    return report(problems, missing)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
