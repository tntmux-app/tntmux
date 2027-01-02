//! Compiles TNTmux's single pinned, patched `libvterm` and the flat C99 shim into a static archive.

use std::env;
use std::path::{Path, PathBuf};
use std::process::Command;

const LIBVTERM_SOURCES: &[&str] = &[
    "encoding.c",
    "keyboard.c",
    "mouse.c",
    "parser.c",
    "pen.c",
    "screen.c",
    "state.c",
    "unicode.c",
    "vterm.c",
];

fn env_for_target(base: &str, target: &str) -> Option<String> {
    let target_key = format!("{base}_{}", target.replace('-', "_"));
    println!("cargo:rerun-if-env-changed={target_key}");
    println!("cargo:rerun-if-env-changed={base}");
    env::var(&target_key)
        .ok()
        .filter(|v| !v.is_empty())
        .or_else(|| env::var(base).ok().filter(|v| !v.is_empty()))
}

fn tool_for_target(base: &str, target: &str, host: &str) -> String {
    if let Some(configured) = env_for_target(base, target) {
        return configured;
    }
    assert!(
        target == host,
        "cross-compiling tntmux-vt for {target} from {host} requires {base}_{} or {base}",
        target.replace('-', "_")
    );
    base.to_ascii_lowercase()
}

fn emit_rerun_dir(dir: &Path) {
    println!("cargo:rerun-if-changed={}", dir.display());
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut paths: Vec<PathBuf> = entries.flatten().map(|entry| entry.path()).collect();
    paths.sort();
    for path in paths {
        if path.is_dir() {
            emit_rerun_dir(&path);
        } else {
            println!("cargo:rerun-if-changed={}", path.display());
        }
    }
}

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR"));
    let repo_root = manifest_dir
        .parent()
        .and_then(Path::parent)
        .expect("workspace root")
        .to_path_buf();
    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR"));
    let target = env::var("TARGET").expect("TARGET");
    let host = env::var("HOST").expect("HOST");

    let upstream_cpp = repo_root.join("third_party/termlib/lib/src/main/cpp");
    let patches_dir = repo_root.join("android/termlib/patches");
    let preparer = repo_root.join("scripts/ci/termlib_sources.py");
    let patch_series = repo_root.join("scripts/ci/patch_series.py");
    let shim_dir = manifest_dir.join("c");

    println!("cargo:rerun-if-changed={}", preparer.display());
    println!("cargo:rerun-if-changed={}", patch_series.display());
    emit_rerun_dir(&shim_dir);
    emit_rerun_dir(&patches_dir);
    emit_rerun_dir(&upstream_cpp);

    let prepared_cpp = out_dir.join("termlib-cpp");
    let status = Command::new("python3")
        .arg(&preparer)
        .arg("native")
        .arg(&upstream_cpp)
        .arg(&patches_dir)
        .arg(&prepared_cpp)
        .status()
        .expect("invoke python3 for scripts/ci/termlib_sources.py");
    assert!(
        status.success(),
        "scripts/ci/termlib_sources.py failed with {status}"
    );

    let libvterm_dir = prepared_cpp.join("libvterm");
    let include_dir = libvterm_dir.join("include");
    let src_dir = libvterm_dir.join("src");
    let obj_dir = out_dir.join("obj");
    std::fs::create_dir_all(&obj_dir).expect("create object directory");

    let cc = tool_for_target("CC", &target, &host);
    let ar = tool_for_target("AR", &target, &host);
    let extra_cflags: Vec<String> = env_for_target("CFLAGS", &target)
        .map(|raw| raw.split_whitespace().map(str::to_owned).collect())
        .unwrap_or_default();
    let opt_flag = if env::var("PROFILE").as_deref() == Ok("release") {
        "-O2"
    } else {
        "-O1"
    };

    let mut objects = Vec::with_capacity(LIBVTERM_SOURCES.len() + 1);
    for file in LIBVTERM_SOURCES {
        let src = src_dir.join(file);
        let obj = obj_dir.join(format!("{file}.o"));
        let status = Command::new(&cc)
            .args(["-std=c99", opt_flag, "-fPIC", "-DVTERM_STATIC", "-c"])
            .args(&extra_cflags)
            .arg("-I")
            .arg(&include_dir)
            .arg(&src)
            .arg("-o")
            .arg(&obj)
            .status()
            .unwrap_or_else(|err| panic!("failed to run C compiler '{cc}': {err}"));
        assert!(
            status.success(),
            "compiling {} failed with {status}",
            src.display()
        );
        objects.push(obj);
    }

    let shim_src = shim_dir.join("vterm_shim.c");
    let shim_obj = obj_dir.join("vterm_shim.c.o");
    let status = Command::new(&cc)
        .args([
            "-std=c99",
            opt_flag,
            "-fPIC",
            "-Wall",
            "-Wextra",
            "-DVTERM_STATIC",
            "-c",
        ])
        .args(&extra_cflags)
        .arg("-I")
        .arg(&include_dir)
        .arg("-I")
        .arg(&shim_dir)
        .arg(&shim_src)
        .arg("-o")
        .arg(&shim_obj)
        .status()
        .unwrap_or_else(|err| panic!("failed to run C compiler '{cc}': {err}"));
    assert!(
        status.success(),
        "compiling {} failed with {status}",
        shim_src.display()
    );
    objects.push(shim_obj);

    let archive = out_dir.join("libtntmux_vterm.a");
    let _ = std::fs::remove_file(&archive);
    let mut ar_cmd = Command::new(&ar);
    ar_cmd.arg("rcs").arg(&archive);
    for obj in &objects {
        ar_cmd.arg(obj);
    }
    let status = ar_cmd
        .status()
        .unwrap_or_else(|err| panic!("failed to run archiver '{ar}': {err}"));
    assert!(
        status.success(),
        "archiving {} failed with {status}",
        archive.display()
    );

    println!("cargo:rustc-link-search=native={}", out_dir.display());
    println!("cargo:rustc-link-lib=static=tntmux_vterm");
}
