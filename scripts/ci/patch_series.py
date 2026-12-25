"""Read, apply and export dependency patch queues in git-format-patch format."""

import argparse
import datetime
import email
import email.policy
import os
from pathlib import Path
import re
import subprocess
import tempfile


AUTHOR_NAME = "TNTmux patch queue"
AUTHOR_EMAIL = "patches@tntmux.invalid"


class PatchError(ValueError):
    pass


def git(directory, *args, author_date=None):
    """Run Git with a reproducible identity and formatting, independent of the user's settings."""
    command = [
        "git",
        "--no-replace-objects",
        "-c",
        f"user.name={AUTHOR_NAME}",
        "-c",
        f"user.email={AUTHOR_EMAIL}",
        "-c",
        "commit.gpgsign=false",
        "-c",
        "core.hooksPath=/dev/null",
        "-c",
        "core.autocrlf=false",
        "-C",
        str(directory),
        *map(str, args),
    ]
    environment = {
        key: value
        for key, value in os.environ.items()
        if not key.startswith("GIT_")
    }
    environment.update(
        GIT_CONFIG_NOSYSTEM="1",
        GIT_CONFIG_GLOBAL=os.devnull,
        GIT_EDITOR="true",
        LC_ALL="C",
    )
    if author_date is not None:
        environment.update(
            GIT_AUTHOR_NAME=AUTHOR_NAME,
            GIT_AUTHOR_EMAIL=AUTHOR_EMAIL,
            GIT_AUTHOR_DATE=author_date,
            GIT_COMMITTER_NAME=AUTHOR_NAME,
            GIT_COMMITTER_EMAIL=AUTHOR_EMAIL,
            GIT_COMMITTER_DATE=author_date,
        )
    result = subprocess.run(
        command, capture_output=True, timeout=60, env=environment
    )
    if result.returncode:
        raise PatchError(
            f"git {' '.join(map(str, args))}: {(result.stderr or result.stdout).decode().strip()}"
        )
    return result.stdout.decode("utf-8")


def read(directory):
    """Return the listed patches in order. A missing or unlisted file makes the queue invalid."""
    names = [
        line.strip()
        for line in (directory / "series").read_text().splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    ]
    for name in names:
        if not re.fullmatch(r"[0-9]{4}-[a-z0-9][a-z0-9.-]*\.patch", name):
            raise PatchError(
                f"{directory}/series: expected a numbered patch filename: {name}"
            )
        if names.count(name) != 1:
            raise PatchError(f"{directory}/series lists {name} twice")
        path = directory / name
        if not path.is_file() or path.resolve().parent != directory.resolve():
            raise PatchError(
                f"{directory}/series: missing or unsafe patch {name}"
            )
    unlisted = sorted(
        path.name
        for path in directory.glob("*.patch")
        if path.name not in names
    )
    if unlisted:
        raise PatchError(f"{directory}/series omits {', '.join(unlisted)}")
    return [directory / name for name in names]


def validate(name, mail):
    """Check the commit message and require an added attribution in each unified-diff hunk."""
    if not mail.startswith("From "):
        raise PatchError(f"{name}: export the commit with git format-patch")
    message = email.message_from_string(mail, policy=email.policy.default)
    body, separator, diff = message.get_content().partition("\n---\n")
    if not separator or not all(
        message[key] for key in ("From", "Date", "Subject")
    ):
        raise PatchError(f"{name}: expected a format-patch message and diff")
    for key in (
        "Description",
        "Origin",
        "Forwarded",
        "Applied-Upstream",
        "Last-Update",
    ):
        values = re.findall(rf"^{key}: ([^\n]+)$", body, re.MULTILINE)
        if len(values) != 1 or not values[0].strip():
            raise PatchError(f"{name}: give the commit message one {key} field")
        value = values[0].strip()
        if key == "Forwarded" and not re.fullmatch(
            r"no|not-needed|https?://\S+", value
        ):
            raise PatchError(
                f"{name}: Forwarded must be no, not-needed or a URL"
            )
        if key == "Last-Update":
            try:
                datetime.date.fromisoformat(value)
            except ValueError as error:
                raise PatchError(
                    f"{name}: Last-Update must be an ISO date"
                ) from error
    hunks = re.split(r"^(@@ [^\n]+\n)", diff, flags=re.MULTILINE)
    if len(hunks) == 1:
        raise PatchError(f"{name}: expected a source diff")
    for header, lines in zip(hunks[1::2], hunks[2::2]):
        if not re.search(r"^\+.*\bTNTmux:", lines, re.MULTILINE):
            raise PatchError(
                f"{name}: mark the change with a TNTmux: comment in {header.strip()}"
            )


def changed_paths(repo, patch):
    """Read root-relative paths with Git's diff parser, including spaces and non-ASCII names."""
    entries = git(repo, "apply", "--numstat", "-z", patch.resolve()).split("\0")
    return [entry.split("\t", 2)[2] for entry in entries if entry]


def apply(repo, directory, *, subtree=None):
    paths = read(directory)
    selected = []
    for path in paths:
        validate(path.name, path.read_text(encoding="utf-8"))
        if subtree is None or any(
            name.startswith(subtree + "/") for name in changed_paths(repo, path)
        ):
            selected.append(path.resolve())
    if selected:
        scope = [f"--include={subtree}/*"] if subtree else []
        git(
            repo,
            "am",
            "--keep",
            "--keep-cr",
            "--whitespace=error-all",
            *scope,
            *selected,
        )


def export_commit(repo, commit):
    """Give Git the queue author and omit the scratch sign-off. Keep upstream credits and the patch date."""
    date, author, committer, message = git(
        repo, "show", "-s", "--format=%aI%n%ae%n%ce%n%B", commit
    ).split("\n", 3)
    body, separator, trailers = message.rstrip("\n").rpartition("\n\n")
    scratch_emails = {author.casefold(), committer.casefold(), AUTHOR_EMAIL}
    kept = []
    for line in trailers.splitlines():
        signoff = re.fullmatch(
            r"Signed-off-by:\s*.*<([^<>]+)>\s*", line, re.IGNORECASE
        )
        if not signoff or signoff[1].casefold() not in scratch_emails:
            kept.append(line)
    message = (body + separator + "\n".join(kept)).rstrip("\n")
    return git(
        repo,
        "commit-tree",
        f"{commit}^{{tree}}",
        "-p",
        f"{commit}^",
        "-m",
        message,
        author_date=date,
    ).strip()


def formatted(repo, base):
    """Return canonical mail patches in commit order. Committer dates and commit IDs don't change their text."""
    if git(repo, "rev-list", "--merges", f"{base}..HEAD").strip():
        raise PatchError("export a linear patch queue")
    git(repo, "merge-base", "--is-ancestor", base, "HEAD")
    commits = git(repo, "rev-list", "--reverse", f"{base}..HEAD").splitlines()
    mails = {}
    slugs = set()
    for number, commit in enumerate(commits, 1):
        subject = git(repo, "show", "-s", "--format=%s", commit).strip()
        slug = re.sub(r"[^a-z0-9]+", "-", subject.lower()).strip("-")
        if not slug or slug in slugs:
            raise PatchError(
                f"give each patch a distinct descriptive subject: {subject}"
            )
        slugs.add(slug)
        name = f"{number:04d}-{slug}.patch"
        mail = git(
            repo,
            "format-patch",
            "-1",
            "--stdout",
            "--zero-commit",
            "--full-index",
            "--no-signature",
            "--keep-subject",
            "--no-renames",
            "--no-from",
            "--no-signoff",
            export_commit(repo, commit),
        )
        validate(name, mail)
        mails[name] = mail
    return mails


def export(repo, base, directory, *, check=False):
    gitdir = Path(git(repo, "rev-parse", "--absolute-git-dir").strip())
    if any(
        (gitdir / state).exists() for state in ("rebase-apply", "rebase-merge")
    ):
        raise PatchError(
            f"finish the rebase or git am in {repo} before exporting"
        )
    if git(repo, "status", "--porcelain", "--untracked-files=no").strip():
        raise PatchError(f"commit changes in {repo} before exporting")
    mails = formatted(repo, base)
    order = "".join(name + "\n" for name in mails)
    if check:
        if (directory / "series").read_bytes() != order.encode() or any(
            (directory / name).read_bytes() != mail.encode()
            for name, mail in mails.items()
        ):
            raise PatchError(
                f"{directory}: importing then exporting changes the queue"
            )
        return
    # Validate every commit before replacing any file; remove only files owned by the old series.
    old = read(directory) if (directory / "series").exists() else []
    if not old and any(directory.glob("*.patch")):
        raise PatchError(
            f"{directory}: refusing to overwrite patches without an owning series"
        )
    directory.mkdir(parents=True, exist_ok=True)
    # Finish all writes before publishing: a full disk must leave the queue available for retry.
    with tempfile.TemporaryDirectory(dir=directory) as temporary:
        stage = Path(temporary)
        for name, mail in mails.items():
            (stage / name).write_bytes(mail.encode())
        (stage / "series").write_bytes(order.encode())
        for name in (*mails, "series"):
            (stage / name).replace(directory / name)
    for path in old:
        if path.name not in mails:
            path.unlink()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["import", "export"])
    parser.add_argument("repo", type=Path)
    parser.add_argument("series_directory", type=Path)
    parser.add_argument(
        "--base", default="upstream", help="export commits after this revision"
    )
    args = parser.parse_args()
    try:
        if args.command == "import":
            apply(args.repo, args.series_directory)
        else:
            export(args.repo, args.base, args.series_directory)
    except (PatchError, OSError) as error:
        raise SystemExit(str(error))
