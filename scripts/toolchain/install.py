#!/usr/bin/env python3
"""Install the pinned toolchains (`scripts/toolchain/pins.py`) on a bare machine.

Usage:
  scripts/toolchain/install.py [--env | --github-env] <set>...

Sets: jdk, shellcheck, zizmor, vale (with its grammars), reviewdog, ast-grep,
lychee, ruff, shfmt, dprint (with its Markdown plugin), tmux, gitleaks
(on-demand secret scanner), rust (rustup, rust-toolchain.toml's toolchain and
the Android targets), crates (cargo-ndk and cargo-deny, also available
individually), cargo-about, platform (the Android compile platform),
build-tools (the Android build tools), sdk-minimal (cmdline-tools,
platform-tools, build-tools, and platform), sdk-native (ndk and cmake), sdk
(sdk-minimal plus sdk-native), emulator-36 (the emulator and API 36 image),
emulator-37 (the emulator and API 37 image), emulator (emulator-36 plus
emulator-37), or all.

The installer checks every archive against its pinned SHA-256 before use,
deletes any mismatched download and refuses, and refuses archives whose entries
escape their pinned top-level directory. Independent downloads and unpacks run
concurrently; installs go under TNTMUX_TOOLCHAIN_ROOT (default: the build
cache's toolchain/), and a pin change reinstalls that package. Nothing it runs
downloads anything else: sdkmanager is never run.

--env prints the environment for the installed sets:
  env=$(scripts/toolchain/install.py --env all) && eval "$env"
--github-env appends it to GITHUB_ENV and GITHUB_PATH. Needs curl, unzip, tar,
and xz.
"""

import concurrent.futures
import contextlib
import fcntl
import hashlib
import importlib.util
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]
MAX_WORKERS = 4
ALL_SETS = (
    "jdk",
    "shellcheck",
    "zizmor",
    "vale",
    "reviewdog",
    "ast-grep",
    "lychee",
    "ruff",
    "shfmt",
    "dprint",
    "tmux",
    "rust",
    "crates",
    "sdk",
    "emulator",
)
VALID_SETS = set(ALL_SETS) | {
    "all",
    "build-tools",
    "cargo-deny",
    "cargo-ndk",
    "cargo-about",
    "emulator-36",
    "emulator-37",
    "gitleaks",
    "platform",
    "sdk-minimal",
    "sdk-native",
}
LINUX_ARCHIVE_TOOLS = (
    "reviewdog",
    "ast-grep",
    "lychee",
    "ruff",
    "tmux",
    "gitleaks",
)
LINUX_ONLY_SETS = (
    "zizmor",
    "vale",
    *LINUX_ARCHIVE_TOOLS,
    "shfmt",
    "dprint",
)


class InstallError(Exception):
    """Deterministic failure raised by a toolchain installation step."""

    def __init__(self, message, code=1):
        super().__init__(message)
        self.message = message
        self.code = code


def die(message, code=1):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(code)


def usage():
    print(__doc__.strip(), file=sys.stderr)
    raise SystemExit(2)


def _default_log(message):
    print(message, file=sys.stderr)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_pins():
    """Loads all pin records from `scripts/toolchain/pins.py`."""
    pins_path = SRC_ROOT / "scripts/toolchain/pins.py"
    previous_bytecode = sys.dont_write_bytecode
    sys.dont_write_bytecode = True
    try:
        spec = importlib.util.spec_from_file_location(
            "tntmux_toolchain_pins", pins_path
        )
        if spec is None or spec.loader is None:
            die(f"could not load {pins_path}")
        pins_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(pins_mod)
    except SystemExit:
        raise
    except Exception as exc:
        die(f"could not load scripts/toolchain/pins.py: {exc}")
    finally:
        sys.dont_write_bytecode = previous_bytecode
    archives = {
        name: pins_mod.ARCHIVE_PINS[name]
        for name in pins_mod.ARCHIVES
        if name in pins_mod.ARCHIVE_PINS
    }
    return {
        "archives": archives,
        "crates": dict(pins_mod.CRATES),
        "sdk": list(pins_mod.SDK),
        "sdk_minimal": list(pins_mod.SDK_MINIMAL),
        "sdk_native": list(pins_mod.SDK_NATIVE),
        "emulator": list(pins_mod.EMULATOR),
        "emulator_36": list(pins_mod.EMULATOR_36),
        "emulator_37": list(pins_mod.EMULATOR_37),
        "vale_grammars": list(pins_mod.VALE_GRAMMARS),
        "rust_targets": list(pins_mod.RUST_TARGETS),
    }


def expand_sdk_packages(wanted, pins):
    """Expands requested Android SDK and emulator sets without duplicates."""
    packages = []

    def add(names):
        for pkg in names:
            if pkg not in packages:
                packages.append(pkg)

    if "sdk" in wanted:
        add(pins["sdk"])
    else:
        if "sdk-minimal" in wanted:
            add(pins["sdk_minimal"])
        else:
            for name in ("build-tools", "platform"):
                if name in wanted:
                    add((name,))
        if "sdk-native" in wanted:
            add(pins["sdk_native"])

    if "emulator" in wanted:
        add(pins["emulator"])
    else:
        if "emulator-36" in wanted:
            add(pins["emulator_36"])
        if "emulator-37" in wanted:
            add(pins["emulator_37"])

    return packages


def host_platform():
    sys_name = subprocess.check_output(["uname", "-s"], text=True).strip()
    machine = subprocess.check_output(["uname", "-m"], text=True).strip()
    return f"{sys_name}-{machine}"


def require_linux_x86_64(tool):
    if host_platform() != "Linux-x86_64":
        die(f"{tool} has a pin for Linux x86-64")


def rustup_archive_name():
    platform = host_platform()
    if platform == "Linux-x86_64":
        return "rustup-init"
    if platform == "Darwin-arm64":
        return "rustup-init-mac"
    die(
        f"rustup-init has pins for Linux x86-64 and macOS arm64, not {platform}"
    )


def archive_entries(archive):
    name = str(archive)
    if name.endswith((".zip", ".whl")):
        cmd = ["unzip", "-Z1", name]
    elif name.endswith((".tar.gz", ".tar.xz")):
        cmd = ["tar", "-tf", name]
    else:
        raise InstallError(f"unknown archive type: {name}")
    proc = subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise InstallError(f"could not list {name}: {proc.stderr.strip()}")
    return proc.stdout.splitlines()


def bad_archive_entries(entries, top):
    bad = []
    parent_re = re.compile(r"(^|/)\.\.(/|$)")
    for entry in entries:
        if entry.startswith("/") or parent_re.search(entry):
            bad.append(entry)
        elif (
            top != "."
            and entry != top
            and entry != f"{top}/"
            and not entry.startswith(f"{top}/")
        ):
            bad.append(entry)
        if len(bad) >= 3:
            break
    return bad


def fetch_archive(name, pins, downloads, log=None):
    emit = _default_log if log is None else log
    pin = pins["archives"].get(name, {})
    url = pin.get("url", "")
    sha = pin.get("sha256", "")
    filename = pin.get("file", "")
    if not (url and sha and filename):
        raise InstallError(f"no pin recorded for {name} (refusing)")
    dst = downloads / filename
    if dst.is_file() and sha256_file(dst) == sha:
        return dst
    dst.unlink(missing_ok=True)
    emit(f"{PROG}: fetching {url}")
    tmp = dst.parent / f"{filename}.tmp.{os.getpid()}.{threading.get_ident()}"
    try:
        proc = subprocess.run(
            [
                "curl",
                "-fsSL",
                "--proto",
                "=https",
                "--proto-redir",
                "=https",
                "--tlsv1.2",
                "--retry",
                "3",
                "-o",
                str(tmp),
                url,
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            tmp.unlink(missing_ok=True)
            if proc.stderr.strip():
                emit(proc.stderr.rstrip())
            raise InstallError(f"could not fetch {url}")
        if sha256_file(tmp) != sha:
            tmp.unlink(missing_ok=True)
            raise InstallError(
                f"SHA-256 mismatch for {name} (download removed; refusing)"
            )
        os.replace(tmp, dst)
    except OSError as exc:
        tmp.unlink(missing_ok=True)
        raise InstallError(f"could not keep {dst}: {exc}") from exc
    return dst


def valid_rel_install_path(rel_path, require_subdir=False):
    if not isinstance(rel_path, str) or not rel_path or rel_path.endswith("/"):
        return False
    parts = rel_path.split("/")
    if any(part in ("", ".", "..") for part in parts):
        return False
    if require_subdir and len(parts) < 2:
        return False
    return True


def install_archive(name, pins, root, downloads, install_lock=None, log=None):
    emit = _default_log if log is None else log
    lock = contextlib.nullcontext() if install_lock is None else install_lock
    pin = pins["archives"].get(name, {})
    sha = pin.get("sha256", "")
    top = pin.get("top", "")
    rel_path = pin.get("path", "")
    if not valid_rel_install_path(rel_path):
        raise InstallError(
            f"{name}: no install path pinned, or one outside the root (refusing)"
        )
    if not top:
        raise InstallError(f"{name}: no top-level directory pinned (refusing)")
    if not sha:
        raise InstallError(f"no pin recorded for {name} (refusing)")
    dest = root / rel_path
    stamp = root / ".stamps" / name
    with lock:
        if dest.is_dir() and stamp.is_file():
            if (
                stamp.read_text(encoding="utf-8", errors="replace").strip()
                == sha
            ):
                return
    archive = fetch_archive(name, pins, downloads, log=emit)
    bad = bad_archive_entries(archive_entries(archive), top)
    if bad:
        raise InstallError(
            f"{name}: archive entries outside '{top}': {' '.join(bad)} (refusing)"
        )
    unpack = Path(tempfile.mkdtemp(prefix=".unpack.", dir=str(root)))
    try:
        emit(f"{PROG}: installing {name} at {dest}")
        extract_dir = unpack / "x"
        if str(archive).endswith((".zip", ".whl")):
            cmd = ["unzip", "-q", str(archive), "-d", str(extract_dir)]
        else:
            extract_dir.mkdir()
            cmd = ["tar", "-xf", str(archive), "-C", str(extract_dir)]
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            if proc.stdout.strip():
                emit(proc.stdout.rstrip())
            raise InstallError(f"{name}: could not unpack {archive}")
        src_dir = extract_dir if top == "." else extract_dir / top
        # Write each SDK package's package.xml from scripts/toolchain/sdk/.
        pkg_xml = SRC_ROOT / f"scripts/toolchain/sdk/{name}.xml"
        if pkg_xml.is_file():
            shutil.copy2(pkg_xml, src_dir / "package.xml")
        with lock:
            stamp.unlink(missing_ok=True)
            if dest.is_dir() and not dest.is_symlink():
                shutil.rmtree(dest)
            else:
                dest.unlink(missing_ok=True)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(src_dir), str(dest))
            stamp.write_text(f"{sha}\n", encoding="utf-8")
    except OSError as exc:
        raise InstallError(f"could not install {dest}: {exc}") from exc
    finally:
        shutil.rmtree(unpack, ignore_errors=True)


def install_raw_file(name, pins, root, downloads, install_lock=None, log=None):
    emit = _default_log if log is None else log
    lock = contextlib.nullcontext() if install_lock is None else install_lock
    pin = pins["archives"].get(name, {})
    sha = pin.get("sha256", "")
    rel_path = pin.get("path", "")
    if not valid_rel_install_path(rel_path, require_subdir=True):
        raise InstallError(
            f"{name}: no install path pinned, or one outside the root (refusing)"
        )
    if not sha:
        raise InstallError(f"no pin recorded for {name} (refusing)")
    dest = root / rel_path
    stamp = root / ".stamps" / name
    with lock:
        if (
            not dest.is_symlink()
            and dest.is_file()
            and (not pin.get("executable") or os.access(dest, os.X_OK))
            and stamp.is_file()
        ):
            if (
                stamp.read_text(encoding="utf-8", errors="replace").strip()
                == sha
            ):
                return
    fetched = fetch_archive(name, pins, downloads, log=emit)
    emit(f"{PROG}: installing {name} at {dest}")
    with lock:
        dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = (
        dest.parent / f".{dest.name}.tmp.{os.getpid()}.{threading.get_ident()}"
    )
    try:
        shutil.copy2(fetched, tmp)
        if pin.get("executable"):
            tmp.chmod(0o755)
        with lock:
            stamp.unlink(missing_ok=True)
            os.replace(tmp, dest)
            stamp.write_text(f"{sha}\n", encoding="utf-8")
    except OSError as exc:
        tmp.unlink(missing_ok=True)
        raise InstallError(f"could not install {dest}: {exc}") from exc


def run_logged_command(cmd, env, log, failure_message):
    proc = subprocess.run(
        cmd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.stdout:
        log(proc.stdout.rstrip())
    if proc.returncode != 0:
        raise InstallError(failure_message)


def install_rust_toolchain(
    pins,
    downloads,
    cargo_home,
    channel,
    rustup_ver,
    env,
    log=None,
    rustup_key="rustup-init",
):
    emit = _default_log if log is None else log
    rustup_bin = cargo_home / "bin/rustup"
    have_rustup = (
        run_version([str(rustup_bin), "--version"], env).splitlines()
        if rustup_bin.is_file()
        else []
    )
    if not any(
        line.startswith(f"rustup {rustup_ver} ") for line in have_rustup
    ):
        init_bin = fetch_archive(rustup_key, pins, downloads, log=emit)
        init_bin.chmod(init_bin.stat().st_mode | 0o111)
        run_logged_command(
            [
                str(init_bin),
                "-y",
                "--quiet",
                "--no-modify-path",
                "--profile",
                "minimal",
                "--default-toolchain",
                "none",
            ],
            env,
            emit,
            f"rustup-init {rustup_ver} failed",
        )
    run_logged_command(
        ["rustup", "set", "auto-self-update", "disable"],
        env,
        emit,
        "rustup could not disable auto-self-update",
    )
    # Install rust-toolchain.toml's targets with the toolchain; rustup reads
    # rust-toolchain.toml on every rustc or cargo call and would otherwise
    # download missing targets on first use.
    target_args = []
    for target in pins["rust_targets"]:
        target_args.extend(["--target", target])
    run_logged_command(
        [
            "rustup",
            "toolchain",
            "install",
            channel,
            "--profile",
            "minimal",
            "--component",
            "rustfmt",
            "--component",
            "clippy",
            "--component",
            "llvm-tools",
            *target_args,
        ],
        env,
        emit,
        f"rustup could not install toolchain {channel}",
    )
    run_logged_command(
        ["rustup", "default", channel],
        env,
        emit,
        f"rustup could not set default toolchain {channel}",
    )


def run_parallel(tasks, max_workers=MAX_WORKERS, log=None):
    """Runs `(name, fn)` tasks concurrently and replays logs in input order."""
    if not tasks:
        return
    emit = _default_log if log is None else log
    task_logs = [[] for _ in tasks]
    errors = {}
    stop = threading.Event()
    workers = max(1, min(max_workers, len(tasks)))

    def run_task(fn, task_log):
        if stop.is_set():
            return
        try:
            fn(task_log)
        except BaseException:
            stop.set()
            raise

    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        future_to_index = {}
        futures = []
        for idx, (_name, fn) in enumerate(tasks):
            future = pool.submit(run_task, fn, task_logs[idx].append)
            future_to_index[future] = idx
            futures.append(future)
        for future in concurrent.futures.as_completed(futures):
            idx = future_to_index[future]
            if future.cancelled():
                continue
            exc = future.exception()
            if exc is not None:
                errors[idx] = exc
                stop.set()
                for pending in futures:
                    pending.cancel()
    for lines in task_logs:
        for line in lines:
            emit(line)
    if errors:
        first_idx = min(errors)
        first_exc = errors[first_idx]
        if isinstance(first_exc, InstallError):
            raise first_exc
        if isinstance(first_exc, BaseException) and not isinstance(
            first_exc, Exception
        ):
            raise first_exc
        name = tasks[first_idx][0]
        raise InstallError(f"{name}: {first_exc}") from first_exc


def check_inside(command, root, env):
    found = shutil.which(command, path=env["PATH"])
    if not found:
        die(f"{command} is not installed")
    root_prefix = str(root) + os.sep
    if not found.startswith(root_prefix):
        die(f"{command} resolves outside {root}: {found}")
    return found


def run_version(cmd, env, merge_stderr=False):
    try:
        proc = subprocess.run(
            cmd,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT if merge_stderr else subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except OSError:
        return ""
    if proc.returncode != 0:
        return ""
    return proc.stdout.strip()


def read_rust_channel():
    toolchain_toml = (SRC_ROOT / "rust-toolchain.toml").read_text(
        encoding="utf-8"
    )
    match = re.search(r'^channel = "(.*)"$', toolchain_toml, re.MULTILINE)
    if not match or not match.group(1):
        die("no channel in rust-toolchain.toml")
    return match.group(1)


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    output_mode = ""
    if args and args[0] in ("--env", "--github-env"):
        output_mode = args.pop(0)
    if args in (["-h"], ["--help"]):
        print(__doc__.strip())
        return 0
    if not args:
        usage()

    sets = []
    for item in args:
        if item == "all":
            sets.extend(ALL_SETS)
        elif item in VALID_SETS:
            sets.append(item)
        else:
            die(f"unknown set '{item}'")
    wanted = set(sets)

    pins = load_pins()
    crate_tools = [
        crate
        for crate in pins["crates"]
        if crate in wanted or ("crates" in wanted and crate != "cargo-about")
    ]
    needs_rust = "rust" in wanted or bool(crate_tools)
    sdk_names = expand_sdk_packages(wanted, pins)
    sdk_name_set = set(sdk_names)

    # Check platform pins before acquiring locks or starting any downloads.
    for tool in LINUX_ONLY_SETS:
        if tool in wanted:
            require_linux_x86_64(tool)

    channel = ""
    rustup_ver = ""
    rustup_key = "rustup-init"
    if needs_rust:
        channel = read_rust_channel()
        rustup_key = rustup_archive_name()
        rustup_ver = pins["archives"][rustup_key]["version"]

    cache_root = Path(
        os.environ.get("TNTMUX_BUILD_CACHE")
        or str(
            Path(
                os.environ.get("XDG_CACHE_HOME") or str(Path.home() / ".cache")
            )
            / "tntmux/build-v1"
        )
    )
    root = Path(
        os.environ.get("TNTMUX_TOOLCHAIN_ROOT") or str(cache_root / "toolchain")
    )
    downloads = Path(
        os.environ.get("TNTMUX_TOOLCHAIN_DOWNLOADS")
        or str(cache_root / "downloads/toolchain")
    )
    sdk = root / "android-sdk"
    (root / ".stamps").mkdir(parents=True, exist_ok=True)
    downloads.mkdir(parents=True, exist_ok=True)

    # One installer at a time per root so parallel checkouts never race.
    lock_fh = open(root / ".lock", "ab+")
    try:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX)

        now = time.time()
        for leftover in root.glob(".unpack.*"):
            shutil.rmtree(leftover, ignore_errors=True)
        for tmp_dl in downloads.glob("*.tmp.*"):
            try:
                if (now - tmp_dl.stat().st_mtime) > 3600:
                    tmp_dl.unlink(missing_ok=True)
            except OSError:
                pass

        rustup_home = root / "rustup"
        cargo_home = root / "cargo"
        java_home = root / pins["archives"]["jdk"]["path"]
        ndk_home = root / pins["archives"]["ndk"]["path"]

        env = dict(os.environ)
        env.update(
            RUSTUP_HOME=str(rustup_home),
            CARGO_HOME=str(cargo_home),
            JAVA_HOME=str(java_home),
            ANDROID_HOME=str(sdk),
            ANDROID_SDK_ROOT=str(sdk),
            ANDROID_NDK_HOME=str(ndk_home),
            ANDROID_NDK_ROOT=str(ndk_home),
        )
        base_path_entries = [
            str(cargo_home / "bin"),
            str(java_home / "bin"),
            str(root / pins["archives"]["shellcheck"]["path"]),
            str(root / pins["archives"]["platform-tools"]["path"]),
        ]
        env["PATH"] = ":".join(base_path_entries) + ":" + env.get("PATH", "")

        install_lock = threading.Lock()
        tasks = []
        scheduled = set()

        def queue_archive(name):
            if name in scheduled:
                return
            scheduled.add(name)
            tasks.append(
                (
                    name,
                    lambda log, pkg=name: install_archive(
                        pkg,
                        pins,
                        root,
                        downloads,
                        install_lock=install_lock,
                        log=log,
                    ),
                )
            )

        def queue_raw(name):
            if name in scheduled:
                return
            scheduled.add(name)
            tasks.append(
                (
                    name,
                    lambda log, pkg=name: install_raw_file(
                        pkg,
                        pins,
                        root,
                        downloads,
                        install_lock=install_lock,
                        log=log,
                    ),
                )
            )

        if "jdk" in wanted:
            queue_archive("jdk")
        if "shellcheck" in wanted:
            queue_archive("shellcheck")
        if "zizmor" in wanted:
            queue_archive("zizmor")

        vale_grammars_path = root / "vale-grammars/all"
        if "vale" in wanted:
            queue_archive("vale")
            for lang in pins["vale_grammars"]:
                queue_archive(f"vale-grammar-{lang}")

        for linux_tool in LINUX_ARCHIVE_TOOLS:
            if linux_tool in wanted:
                queue_archive(linux_tool)

        if "shfmt" in wanted:
            queue_raw("shfmt")

        dprint_markdown_plugin = (
            root / pins["archives"]["dprint-plugin-markdown"]["path"]
        )
        if "dprint" in wanted:
            queue_archive("dprint")
            queue_raw("dprint-plugin-markdown")

        if needs_rust:
            rust_env = dict(env)
            tasks.append(
                (
                    "rust",
                    lambda log: install_rust_toolchain(
                        pins,
                        downloads,
                        cargo_home,
                        channel,
                        rustup_ver,
                        rust_env,
                        log=log,
                        rustup_key=rustup_key,
                    ),
                )
            )

        for name in sdk_names:
            queue_archive(name)

        try:
            run_parallel(tasks, max_workers=MAX_WORKERS)
        except InstallError as exc:
            die(exc.message, exc.code)

        if "vale" in wanted:
            vale_grammars_path.mkdir(parents=True, exist_ok=True)
            for lang in pins["vale_grammars"]:
                key = f"vale-grammar-{lang}"
                target = (
                    root
                    / pins["archives"][key]["path"]
                    / f"styles/config/grammars/{lang}.wasm"
                )
                link = vale_grammars_path / f"{lang}.wasm"
                if link.is_symlink() or link.exists():
                    link.unlink()
                link.symlink_to(target)

        for crate in crate_tools:
            ver = pins["crates"].get(crate, "")
            if not ver:
                die(f"no version pinned for {crate} (refusing)")
            opts = ["--features", "cli"] if crate == "cargo-about" else []
            proc = subprocess.run(
                [
                    "cargo",
                    "install",
                    "--quiet",
                    "--locked",
                    "--version",
                    f"={ver}",
                    "--root",
                    str(cargo_home),
                    *opts,
                    crate,
                ],
                env=env,
                stdout=sys.stderr,
            )
            if proc.returncode != 0:
                die(f"cargo install {crate} {ver} failed")

        # Verify every requested tool resolves inside root at its pinned version.
        if "jdk" in wanted:
            check_inside("java", root, env)
            jdk_ver = pins["archives"]["jdk"]["version"]
            if jdk_ver not in run_version(
                ["java", "-version"], env, merge_stderr=True
            ):
                die(f"java is not {jdk_ver}")
        if "shellcheck" in wanted:
            check_inside("shellcheck", root, env)
            sc_ver = pins["archives"]["shellcheck"]["version"]
            if (
                f"version: {sc_ver}"
                not in run_version(
                    ["shellcheck", "--version"], env
                ).splitlines()
            ):
                die(f"shellcheck is not {sc_ver}")
        zizmor_bin = None
        if "zizmor" in wanted:
            zizmor_ver = pins["archives"]["zizmor"]["version"]
            zizmor_bin = (
                root
                / pins["archives"]["zizmor"]["path"]
                / f"zizmor-{zizmor_ver}.data/scripts"
            )
            env["PATH"] = f"{zizmor_bin}:{env['PATH']}"
            check_inside("zizmor", root, env)
            if (
                run_version([str(zizmor_bin / "zizmor"), "--version"], env)
                != f"zizmor {zizmor_ver}"
            ):
                die(f"zizmor is not {zizmor_ver}")
        if "vale" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['vale']['path']}:{env['PATH']}"
            )
            check_inside("vale", root, env)
            v_ver = pins["archives"]["vale"]["version"]
            if (
                run_version(["vale", "--version"], env)
                != f"vale version {v_ver}"
            ):
                die(f"vale is not {v_ver}")
            for lang in pins["vale_grammars"]:
                if not (vale_grammars_path / f"{lang}.wasm").is_file():
                    die(f"vale's {lang} grammar is missing")
        if "reviewdog" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['reviewdog']['path']}:{env['PATH']}"
            )
            check_inside("reviewdog", root, env)
            rd_ver = pins["archives"]["reviewdog"]["version"]
            if run_version(["reviewdog", "-version"], env) != rd_ver:
                die(f"reviewdog is not {rd_ver}")
        if "ast-grep" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['ast-grep']['path']}:{env['PATH']}"
            )
            check_inside("ast-grep", root, env)
            ag_ver = pins["archives"]["ast-grep"]["version"]
            if (
                run_version(["ast-grep", "--version"], env)
                != f"ast-grep {ag_ver}"
            ):
                die(f"ast-grep is not {ag_ver}")
        if "lychee" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['lychee']['path']}:{env['PATH']}"
            )
            check_inside("lychee", root, env)
            ly_ver = pins["archives"]["lychee"]["version"]
            if run_version(["lychee", "--version"], env) != f"lychee {ly_ver}":
                die(f"lychee is not {ly_ver}")
        if "ruff" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['ruff']['path']}:{env['PATH']}"
            )
            check_inside("ruff", root, env)
            rf_ver = pins["archives"]["ruff"]["version"]
            if run_version(["ruff", "--version"], env) != f"ruff {rf_ver}":
                die(f"ruff is not {rf_ver}")
        if "gitleaks" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['gitleaks']['path']}:{env['PATH']}"
            )
            check_inside("gitleaks", root, env)
            gl_ver = pins["archives"]["gitleaks"]["version"]
            if (
                run_version(["gitleaks", "--version"], env)
                != f"gitleaks version {gl_ver}"
            ):
                die(f"gitleaks is not {gl_ver}")
        if "shfmt" in wanted:
            shfmt_dir = (root / pins["archives"]["shfmt"]["path"]).parent
            env["PATH"] = f"{shfmt_dir}:{env['PATH']}"
            check_inside("shfmt", root, env)
            sf_ver = pins["archives"]["shfmt"]["version"]
            if run_version(["shfmt", "--version"], env) != sf_ver:
                die(f"shfmt is not {sf_ver}")
        if "dprint" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['dprint']['path']}:{env['PATH']}"
            )
            check_inside("dprint", root, env)
            dp_ver = pins["archives"]["dprint"]["version"]
            if run_version(["dprint", "--version"], env) != f"dprint {dp_ver}":
                die(f"dprint is not {dp_ver}")
            if not dprint_markdown_plugin.is_file():
                die("dprint's Markdown plugin is missing")
        if "tmux" in wanted:
            env["PATH"] = (
                f"{root / pins['archives']['tmux']['path']}:{env['PATH']}"
            )
            check_inside("tmux", root, env)
            tmux_ver = pins["archives"]["tmux"]["version"]
            if run_version(["tmux", "-V"], env) != f"tmux {tmux_ver}":
                die(f"tmux is not {tmux_ver}")
        if needs_rust:
            for tool in ("cargo", "rustc", "rustup"):
                check_inside(tool, root, env)
            if not run_version(["rustc", "--version"], env).startswith(
                f"rustc {channel} "
            ):
                die(f"rustc is not {channel}")
            if not any(
                line.startswith(f"rustup {rustup_ver} ")
                for line in run_version(
                    ["rustup", "--version"], env
                ).splitlines()
            ):
                die(f"rustup is not {rustup_ver}")
        if crate_tools:
            installed_list = run_version(
                ["cargo", "install", "--list", "--root", str(cargo_home)], env
            ).splitlines()
            for crate in crate_tools:
                check_inside(crate, root, env)
                ver = pins["crates"][crate]
                if f"{crate} v{ver}:" not in installed_list:
                    die(f"{crate} is not {ver}")
        for name in sdk_names:
            dest = root / pins["archives"][name]["path"]
            props = dest / "source.properties"
            rev = ""
            if props.is_file():
                for line in props.read_text(
                    encoding="utf-8", errors="replace"
                ).splitlines():
                    if "=" in line:
                        k, v = line.split("=", 1)
                        if k.strip() == "Pkg.Revision":
                            rev = v.strip()
                            break
            want_rev = pins["archives"][name]["version"]
            if rev != want_rev:
                die(
                    f"{name}: {dest} is at revision '{rev or 'none'}', not {want_rev}"
                )
            if not (dest / "package.xml").is_file():
                die(f"{name}: {dest} has no package.xml")
        if "platform-tools" in sdk_name_set:
            check_inside("adb", root, env)

        # Build output environment for requested sets.
        out_vars = [("TNTMUX_TOOLCHAIN_ROOT", str(root))]
        out_bins = []
        if "jdk" in wanted:
            out_vars.append(("JAVA_HOME", str(java_home)))
            out_bins.append(str(java_home / "bin"))
        if "shellcheck" in wanted:
            out_bins.append(str(root / pins["archives"]["shellcheck"]["path"]))
        if "zizmor" in wanted and zizmor_bin is not None:
            out_bins.append(str(zizmor_bin))
        if "vale" in wanted:
            out_vars.append(("VALE_GRAMMARS_PATH", str(vale_grammars_path)))
            out_bins.append(str(root / pins["archives"]["vale"]["path"]))
        if "reviewdog" in wanted:
            out_bins.append(str(root / pins["archives"]["reviewdog"]["path"]))
        if "ast-grep" in wanted:
            out_bins.append(str(root / pins["archives"]["ast-grep"]["path"]))
        if "lychee" in wanted:
            out_bins.append(str(root / pins["archives"]["lychee"]["path"]))
        if "ruff" in wanted:
            out_bins.append(str(root / pins["archives"]["ruff"]["path"]))
        if "gitleaks" in wanted:
            out_bins.append(str(root / pins["archives"]["gitleaks"]["path"]))
        if "shfmt" in wanted:
            out_bins.append(
                str((root / pins["archives"]["shfmt"]["path"]).parent)
            )
        if "dprint" in wanted:
            out_bins.append(str(root / pins["archives"]["dprint"]["path"]))
            out_vars.append(
                ("DPRINT_MARKDOWN_PLUGIN", str(dprint_markdown_plugin))
            )
        if "tmux" in wanted:
            out_bins.append(str(root / pins["archives"]["tmux"]["path"]))
        if needs_rust:
            out_vars.append(("RUSTUP_HOME", str(rustup_home)))
            out_vars.append(("CARGO_HOME", str(cargo_home)))
            out_bins.append(str(cargo_home / "bin"))
        if sdk_names:
            out_vars.append(("ANDROID_HOME", str(sdk)))
            out_vars.append(("ANDROID_SDK_ROOT", str(sdk)))
        if "ndk" in sdk_name_set:
            out_vars.append(("ANDROID_NDK_HOME", str(ndk_home)))
            out_vars.append(("ANDROID_NDK_ROOT", str(ndk_home)))
        if "platform-tools" in sdk_name_set:
            out_bins.append(
                str(root / pins["archives"]["platform-tools"]["path"])
            )
        if "cmdline-tools" in sdk_name_set:
            out_bins.append(
                str(root / pins["archives"]["cmdline-tools"]["path"] / "bin")
            )

        if output_mode == "--env":
            for key, val in out_vars:
                print(f"export {key}={shlex.quote(val)}")
            if out_bins:
                joined = ":".join(out_bins)
                print(f'export PATH={shlex.quote(joined)}:"$PATH"')
        elif output_mode == "--github-env":
            gh_env = os.environ.get("GITHUB_ENV", "")
            gh_path = os.environ.get("GITHUB_PATH", "")
            if not (gh_env and gh_path):
                die("--github-env needs GITHUB_ENV and GITHUB_PATH")
            with open(gh_env, "a", encoding="utf-8") as fh:
                for key, val in out_vars:
                    fh.write(f"{key}={val}\n")
            with open(gh_path, "a", encoding="utf-8") as fh:
                for directory in reversed(out_bins):
                    fh.write(f"{directory}\n")

        print(f"{PROG}: OK ({' '.join(sets)})", file=sys.stderr)
        return 0
    finally:
        lock_fh.close()


if __name__ == "__main__":
    raise SystemExit(main())
