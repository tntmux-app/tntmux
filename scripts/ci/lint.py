#!/usr/bin/env python3
"""Project linter checks, shared between CI (scripts/ci/feedback.py) and scripts/dev/check.py.

Usage:
  scripts/ci/lint.py prose [base]        Vale over Markdown and code comments (.vale.ini)
  scripts/ci/lint.py code [base]         ast-grep rules over code (sgconfig.yml), after their own tests
  scripts/ci/lint.py clippy              clippy over the workspace (clippy.toml)
  scripts/ci/lint.py links               lychee over every Markdown link to a file or heading (lychee.toml)
  scripts/ci/lint.py python-format       Ruff format check over owned Python files (ruff.toml)
  scripts/ci/lint.py shell-format        shfmt format check over owned shell scripts (-i 2 -ci -bn)
  scripts/ci/lint.py markdown-format     dprint format check over exported Markdown files (dprint.json)
  scripts/ci/lint.py descriptions [base] commit messages since base (scripts/ci/check_dco.py --commits)

Prose and code read the files changed since the branch forked from base
(default: TNTMUX_CI_BASE, else origin/main), or the whole tree when their own
configuration or their tools' pins changed, skipping lab-only files that the
export leaves out. An all-zero base counts every line as added. Rules at level
error fail on any line; rules at level warning fail only on added lines via
reviewdog.

On Linux x86-64 the tools come from `scripts/toolchain/pins.py`. Elsewhere they
come from PATH at the pinned versions (Vale's grammars from
VALE_GRAMMARS_PATH, and dprint's Markdown plugin from DPRINT_MARKDOWN_PLUGIN);
without them, the check exits 3, which check.py reports as skipped.
"""

import hashlib
import importlib.util
import os
from pathlib import Path
import shlex
import subprocess
import sys

PROG = Path(sys.argv[0]).name
ROOT = Path(__file__).resolve().parents[2]
ZERO_SHA = "0" * 40


def git_lines(*args, stdin_text=None):
    proc = subprocess.run(
        ["git", "-c", "core.quotePath=false", *args],
        cwd=ROOT,
        input=stdin_text,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        if proc.stderr:
            print(proc.stderr, file=sys.stderr, end="")
        raise SystemExit(2)
    return proc.stdout.splitlines()


def resolve_fork(base):
    if base == ZERO_SHA:
        sys.path.insert(0, str(ROOT / "scripts/ci"))
        import base_ref

        try:
            return base_ref.resolve(base).diff_start
        except ValueError as error:
            print(f"{PROG}: {error}", file=sys.stderr)
            raise SystemExit(2)
    proc = subprocess.run(
        ["git", "merge-base", base, "HEAD"],
        cwd=ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        print(
            f"{PROG}: no fork point with {base}: fetch it, or name the base as the second argument",
            file=sys.stderr,
        )
        raise SystemExit(2)
    return proc.stdout.strip()


def unready(check, need):
    print(f"{PROG}: {check} needs {need} (CI runs it)", file=sys.stderr)
    raise SystemExit(3)


def apply_env_script(env, text):
    """Parses export lines produced by scripts/toolchain/install.py --env."""
    for line in text.splitlines():
        if not line.startswith("export "):
            continue
        assignment = line[len("export ") :]
        key, sep, raw_val = assignment.partition("=")
        if not sep:
            continue
        if key == "PATH" and raw_val.endswith(':"$PATH"'):
            prefix = shlex.split(raw_val[: -len(':"$PATH"')])[0]
            env["PATH"] = f"{prefix}:{env.get('PATH', '')}"
        else:
            tokens = shlex.split(raw_val)
            env[key] = tokens[0] if tokens else ""


def host_platform(env):
    sys_name = subprocess.check_output(
        ["uname", "-s"], env=env, text=True
    ).strip()
    machine = subprocess.check_output(
        ["uname", "-m"], env=env, text=True
    ).strip()
    return f"{sys_name}-{machine}"


def ensure_tools(check, *tool_names):
    """Returns an environment with the pinned tools on PATH, or exits 3 if unready."""
    env = dict(os.environ)
    if host_platform(env) == "Linux-x86_64":
        installer = ROOT / "scripts/toolchain/install.py"
        proc = subprocess.run(
            [str(installer), "--env", *tool_names],
            cwd=ROOT,
            env=env,
            stdout=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            raise SystemExit(proc.returncode)
        apply_env_script(env, proc.stdout)
        return env

    # Off Linux x86-64: verify the machine's PATH tools match scripts/toolchain/pins.py.
    pins_path = ROOT / "scripts/toolchain/pins.py"
    try:
        spec = importlib.util.spec_from_file_location(
            "tntmux_toolchain_pins", pins_path
        )
        if spec is None or spec.loader is None:
            print(f"{PROG}: could not load {pins_path}", file=sys.stderr)
            raise SystemExit(2)
        pins_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(pins_mod)
    except SystemExit:
        raise
    except Exception as exc:
        print(f"{PROG}: could not load {pins_path}: {exc}", file=sys.stderr)
        raise SystemExit(2)
    for tool in tool_names:
        raw_want = pins_mod.ARCHIVE_PINS.get(tool, {}).get("version")
        want = raw_want.strip() if isinstance(raw_want, str) else ""
        try:
            ver_out = subprocess.run(
                [tool, "--version"],
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            have = ver_out.stdout.strip() if ver_out.returncode == 0 else ""
        except OSError:
            have = ""
        last_word = have.split()[-1] if have.split() else ""
        if not want or last_word != want:
            unready(check, f"{tool} {want} on PATH")
        if tool == "vale":
            grammars_env = env.get("VALE_GRAMMARS_PATH") or ""
            for lang in pins_mod.VALE_GRAMMARS:
                if (
                    not grammars_env
                    or not (Path(grammars_env) / f"{lang}.wasm").is_file()
                ):
                    unready(
                        check,
                        f"Vale's {lang} grammar (pins.py's vale-grammar-{lang}) in VALE_GRAMMARS_PATH",
                    )
        if tool == "dprint":
            plugin_env = env.get("DPRINT_MARKDOWN_PLUGIN") or ""
            want_sha = pins_mod.ARCHIVE_PINS.get(
                "dprint-plugin-markdown", {}
            ).get("sha256")
            plugin_path = Path(plugin_env) if plugin_env else None
            have_sha = (
                hashlib.sha256(plugin_path.read_bytes()).hexdigest()
                if plugin_path is not None and plugin_path.is_file()
                else ""
            )
            if not want_sha or have_sha != want_sha:
                unready(
                    check,
                    "dprint's Markdown plugin (pins.py's dprint-plugin-markdown)"
                    " in DPRINT_MARKDOWN_PLUGIN",
                )
    return env


def filter_exported(paths):
    if not paths:
        return []
    lines = git_lines(
        "check-attr",
        "--stdin",
        "export-ignore",
        stdin_text="\n".join(paths) + "\n",
    )
    kept = []
    for line in lines:
        if line.endswith(": export-ignore: unspecified"):
            kept.append(line[: -len(": export-ignore: unspecified")])
        elif line.endswith(": export-ignore: unset"):
            kept.append(line[: -len(": export-ignore: unset")])
    return kept


def filter_readable(paths):
    readable = []
    for path in paths:
        if " " in path:
            print(
                f"{PROG}: rename '{path}': the linters' reports can't carry a space in a filename",
                file=sys.stderr,
            )
            raise SystemExit(2)
        if (ROOT / path).exists():
            readable.append(path)
    return readable


def pick_files(fork, config_paths, pathspecs):
    """Returns (tracked_files, untracked_added) exported and readable."""
    cfg_diff = git_lines("diff", "--name-only", fork, "--", *config_paths)
    cfg_new = git_lines(
        "ls-files", "--others", "--exclude-standard", "--", *config_paths
    )
    if cfg_diff or cfg_new:
        tracked = git_lines("ls-files", "--", *pathspecs)
    else:
        tracked = git_lines(
            "diff", "--name-only", "--diff-filter=d", fork, "--", *pathspecs
        )
    untracked = git_lines(
        "ls-files", "--others", "--exclude-standard", "--", *pathspecs
    )
    return (
        filter_readable(filter_exported(tracked)),
        filter_readable(filter_exported(untracked)),
    )


def run_reviewdog(name, fmt_arg, stdin_text, env, fork=None):
    cmd = [
        "reviewdog",
        f"-name={name}",
        fmt_arg,
        "-reporter=local",
        f"-filter-mode={'added' if fork is not None else 'nofilter'}",
        "-fail-level=any",
    ]
    if fork is not None:
        cmd.append(
            f"-diff=git diff --no-ext-diff --no-color --no-relative --src-prefix=a/ --dst-prefix=b/ -M {fork}"
        )
    proc = subprocess.run(
        cmd,
        cwd=ROOT,
        env=env,
        input=stdin_text,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return proc.returncode


def run_prose(fork):
    env = ensure_tools("prose", "vale", "reviewdog")
    files, added = pick_files(
        fork,
        [
            ".vale.ini",
            ".vale",
            "scripts/ci/lint.py",
            "scripts/toolchain/pins.py",
        ],
        [
            "*.md",
            "*.c",
            "*.java",
            "*.kt",
            "*.kts",
            "*.py",
            "*.rs",
            ":!third_party/**",
        ],
    )
    status = 0
    if files:
        err_run = subprocess.run(
            ["vale", "--output=line", "--minAlertLevel=error", *files],
            cwd=ROOT,
            env=env,
        )
        if err_run.returncode != 0:
            status = 1
        all_run = subprocess.run(
            ["vale", "--output=line", "--no-exit", *files],
            cwd=ROOT,
            env=env,
            stdout=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if all_run.returncode != 0:
            status = 1
        if (
            run_reviewdog(
                "vale", "-efm=%f:%l:%c:%m", all_run.stdout, env, fork=fork
            )
            != 0
        ):
            status = 1
    if added:
        all_run = subprocess.run(
            ["vale", "--output=line", "--no-exit", *added],
            cwd=ROOT,
            env=env,
            stdout=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if all_run.returncode != 0:
            status = 1
        if run_reviewdog("vale", "-efm=%f:%l:%c:%m", all_run.stdout, env) != 0:
            status = 1
    return status


def ast_grep_scan(paths, env):
    proc = subprocess.run(
        [
            "ast-grep",
            "scan",
            "--json=stream",
            "--error=unused-suppression",
            *paths,
        ],
        cwd=ROOT,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode not in (0, 1):
        subprocess.run(
            ["ast-grep", "scan", "--error=unused-suppression", *paths],
            cwd=ROOT,
            env=env,
            stdout=subprocess.DEVNULL,
        )
        print(f"{PROG}: ast-grep failed ({proc.returncode})", file=sys.stderr)
        return None
    return proc.stdout


def ast_grep_report(findings, levels, env):
    proc = subprocess.run(
        [sys.executable, "scripts/ci/ast_grep_report.py", *levels],
        cwd=ROOT,
        env=env,
        input=findings,
        stdout=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise SystemExit(2)
    return proc.stdout


def run_code(fork):
    env = ensure_tools("code", "ast-grep", "reviewdog")
    test_run = subprocess.run(
        ["ast-grep", "test", "--skip-snapshot-tests"],
        cwd=ROOT,
        env=env,
        stdout=subprocess.DEVNULL,
    )
    if test_run.returncode != 0:
        subprocess.run(
            ["ast-grep", "test", "--skip-snapshot-tests"], cwd=ROOT, env=env
        )
        return 1
    files, added = pick_files(
        fork,
        [
            "sgconfig.yml",
            "lint/ast-grep",
            "scripts/ci/lint.py",
            "scripts/ci/ast_grep_report.py",
            "scripts/toolchain/pins.py",
        ],
        [
            "*.kt",
            "*.kts",
            "*.rs",
            "*.py",
            "*.sh",
            "*.yml",
            "*.yaml",
            ".githooks/*",
            ":!third_party/**",
            ":!.vale/styles/Google/**",
        ],
    )
    status = 0
    if files:
        findings = ast_grep_scan(files, env)
        if findings is None:
            return 2
        err_rd = ast_grep_report(findings, ["error"], env)
        if run_reviewdog("ast-grep", "-f=rdjsonl", err_rd, env) != 0:
            status = 1
        warn_rd = ast_grep_report(findings, ["warning"], env)
        if (
            run_reviewdog("ast-grep", "-f=rdjsonl", warn_rd, env, fork=fork)
            != 0
        ):
            status = 1
    if added:
        findings = ast_grep_scan(added, env)
        if findings is None:
            return 2
        all_rd = ast_grep_report(findings, ["error", "warning"], env)
        if run_reviewdog("ast-grep", "-f=rdjsonl", all_rd, env) != 0:
            status = 1
    return status


def run_clippy():
    clippy = subprocess.Popen(
        [
            "cargo",
            "clippy",
            "--workspace",
            "--all-targets",
            "--features",
            "tntmux-core/desktop-tools,tntmux-ffi/desktop",
            "--locked",
            "--message-format=json",
        ],
        cwd=ROOT,
        stdout=subprocess.PIPE,
    )
    assert clippy.stdout is not None
    report = subprocess.Popen(
        [sys.executable, "scripts/ci/clippy_report.py"],
        cwd=ROOT,
        stdin=clippy.stdout,
    )
    clippy.stdout.close()
    report_rc = report.wait()
    clippy_rc = clippy.wait()
    return 0 if (clippy_rc == 0 and report_rc == 0) else 1


def run_links():
    env = ensure_tools("links", "lychee")
    paths = git_lines(
        "ls-files",
        "--cached",
        "--others",
        "--exclude-standard",
        "--",
        "*.md",
        ":!third_party/**",
    )
    files = []
    for path in filter_exported(paths):
        if any(ch in path for ch in "[]*?"):
            print(
                f"{PROG}: lychee reads '{path}' as a glob: rename it",
                file=sys.stderr,
            )
            return 1
        if (ROOT / path).exists():
            files.append(path)
    proc = subprocess.run(
        ["lychee", "--config", "lychee.toml", "--files-from", "-"],
        cwd=ROOT,
        env=env,
        input="\n".join(files) + ("\n" if files else ""),
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return 0 if proc.returncode == 0 else 1


def run_python_format():
    env = ensure_tools("python-format", "ruff")
    paths = git_lines(
        "ls-files",
        "--cached",
        "--others",
        "--exclude-standard",
        "--",
        "*.py",
        ":!third_party/**",
    )
    py_files = [path for path in paths if (ROOT / path).exists()]
    if not py_files:
        return 0
    proc = subprocess.run(
        ["ruff", "format", "--check", "--config", "ruff.toml", "--", *py_files],
        cwd=ROOT,
        env=env,
    )
    return 0 if proc.returncode == 0 else 1


def run_shell_format():
    env = ensure_tools("shell-format", "shfmt")
    paths = git_lines(
        "ls-files",
        "--cached",
        "--others",
        "--exclude-standard",
        "--",
        "*.sh",
        ".githooks/*",
        ":!third_party/**",
    )
    sh_files = [path for path in paths if (ROOT / path).is_file()]
    if not sh_files:
        return 0
    proc = subprocess.run(
        ["shfmt", "-d", "-i", "2", "-ci", "-bn", "--", *sh_files],
        cwd=ROOT,
        env=env,
    )
    return 0 if proc.returncode == 0 else 1


def run_markdown_format():
    env = ensure_tools("markdown-format", "dprint")
    plugin = env.get("DPRINT_MARKDOWN_PLUGIN") or ""
    if not plugin or not Path(plugin).is_file():
        print(
            f"{PROG}: DPRINT_MARKDOWN_PLUGIN is missing or not a file",
            file=sys.stderr,
        )
        return 2
    paths = git_lines(
        "ls-files",
        "--cached",
        "--others",
        "--exclude-standard",
        "--",
        "*.md",
        ":!third_party/**",
        ":!scripts/programs/answer.md",
    )
    md_files = [
        path for path in filter_exported(paths) if (ROOT / path).is_file()
    ]
    if not md_files:
        return 0
    proc = subprocess.run(
        [
            "dprint",
            "check",
            "--config",
            "dprint.json",
            "--config-discovery=false",
            "--incremental=false",
            "--plugins",
            plugin,
            "--stdin-files",
        ],
        cwd=ROOT,
        env=env,
        input="\n".join(md_files) + "\n",
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return 0 if proc.returncode == 0 else 1


def run_descriptions(fork):
    env = ensure_tools("descriptions", "vale")
    proc = subprocess.run(
        [sys.executable, "scripts/ci/check_dco.py", "--commits", fork],
        cwd=ROOT,
        env=env,
    )
    return proc.returncode


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    if args in (["-h"], ["--help"]):
        print(__doc__.strip())
        return 0
    check = args[0] if args else ""
    base = (
        args[1]
        if len(args) > 1
        else (os.environ.get("TNTMUX_CI_BASE") or "origin/main")
    )
    os.chdir(ROOT)

    if check not in (
        "prose",
        "code",
        "clippy",
        "links",
        "python-format",
        "shell-format",
        "markdown-format",
        "descriptions",
    ):
        print(__doc__.strip(), file=sys.stderr)
        return 2

    fork = resolve_fork(base)
    if check == "prose":
        return run_prose(fork)
    if check == "code":
        return run_code(fork)
    if check == "clippy":
        return run_clippy()
    if check == "links":
        return run_links()
    if check == "python-format":
        return run_python_format()
    if check == "shell-format":
        return run_shell_format()
    if check == "markdown-format":
        return run_markdown_format()
    return run_descriptions(fork)


if __name__ == "__main__":
    raise SystemExit(main())
