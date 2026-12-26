package com.tntmux.buildlogic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.gradle.api.Project;
import org.gradle.api.file.Directory;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests Rust task cacheability inputs, stale jniLibs detection, Rust env guards, marker reuse, and memoization. */
public final class RustAndroidLibraryTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  /** Controllable subclass that avoids spawning Cargo while counting metadata queries. */
  public abstract static class StubRustAndroidLibrary extends RustAndroidLibrary {
    private String metadataTargetDirectory = "";
    private boolean cleanEnv = true;
    private int cargoCalls = 0;

    void setMetadataTargetDirectory(File targetDirectory) {
      this.metadataTargetDirectory = targetDirectory.getAbsolutePath();
    }

    void setCleanEnv(boolean cleanEnv) {
      this.cleanEnv = cleanEnv;
    }

    int getCargoCalls() {
      return cargoCalls;
    }

    @Override
    protected Output cargo(List<String> arguments, Map<String, String> environment) {
      cargoCalls++;
      String escaped = metadataTargetDirectory.replace("\\", "\\\\").replace("\"", "\\\"");
      return new Output("{\"target_directory\":\"" + escaped + "\"}", "");
    }

    @Override
    public boolean hasCleanRustEnv() {
      return cleanEnv;
    }
  }

  /** Controllable RustBindings subclass for verifying marker and up-to-date transitions. */
  public abstract static class StubRustBindings extends RustBindings {
    private String metadataTargetDirectory = "";
    private boolean cleanEnv = true;
    private int cargoCalls = 0;

    void setMetadataTargetDirectory(File targetDirectory) {
      this.metadataTargetDirectory = targetDirectory.getAbsolutePath();
    }

    void setCleanEnv(boolean cleanEnv) {
      this.cleanEnv = cleanEnv;
    }

    int getCargoCalls() {
      return cargoCalls;
    }

    @Override
    protected Output cargo(List<String> arguments, Map<String, String> environment) {
      cargoCalls++;
      String escaped = metadataTargetDirectory.replace("\\", "\\\\").replace("\"", "\\\"");
      return new Output("{\"target_directory\":\"" + escaped + "\"}", "");
    }

    @Override
    public boolean hasCleanRustEnv() {
      return cleanEnv;
    }
  }

  @Test
  public void cacheableAnnotationsCoverAllContentAddressedInputsAndKeepLocalPathsInternal() throws Exception {
    assertNotNull(RustAndroidLibrary.class.getAnnotation(CacheableTask.class));

    for (String methodName : List.of("getSources", "getStaleJniLibs")) {
      Method method = RustAndroidLibrary.class.getMethod(methodName);
      assertNotNull(methodName + " must declare @InputFiles", method.getAnnotation(InputFiles.class));
      PathSensitive pathSensitive = method.getAnnotation(PathSensitive.class);
      assertNotNull(methodName + " must declare @PathSensitive", pathSensitive);
      assertEquals(PathSensitivity.RELATIVE, pathSensitive.value());
    }

    for (String methodName : List.of(
        "getAbis", "getBuild", "getLibrary", "getCargoNdk", "getNdkVersion", "getHostPlatform")) {
      Method method = RustAndroidLibrary.class.getMethod(methodName);
      assertNotNull(methodName + " must declare @Input", method.getAnnotation(Input.class));
    }

    for (String methodName : List.of("getNdk", "getDefaultJniLibs", "getDistributionBuild", "getWorkspace")) {
      Method method = RustAndroidLibrary.class.getMethod(methodName);
      assertNotNull(methodName + " must declare @Internal", method.getAnnotation(Internal.class));
    }

    // Gradle treats any public zero-arg get*()/is*() method on a Task subclass as a task property.
    for (Class<?> taskClass : List.of(
        CargoTask.class, RustBindings.class, RustAndroidLibrary.class, CheckCoverageIsolation.class)) {
      for (Method method : taskClass.getDeclaredMethods()) {
        if (!Modifier.isPublic(method.getModifiers())
            || Modifier.isStatic(method.getModifiers())
            || method.getParameterCount() != 0) {
          continue;
        }
        String name = method.getName();
        boolean beanGetter = (name.startsWith("get") && name.length() > 3)
            || (name.startsWith("is") && name.length() > 2 && method.getReturnType() == boolean.class);
        if (!beanGetter) {
          continue;
        }
        boolean annotated = method.isAnnotationPresent(Input.class)
            || method.isAnnotationPresent(InputFiles.class)
            || method.isAnnotationPresent(OutputDirectory.class)
            || method.isAnnotationPresent(Internal.class);
        assertTrue(
            taskClass.getSimpleName() + "." + name + "() must carry a Gradle property annotation",
            annotated);
      }
    }
  }

  @Test
  public void hasCleanRustEnvAllowsNormalCiVariablesAndRejectsBuildOverrides() {
    Map<String, String> clean = Map.of(
        "PATH", "/usr/bin",
        "CARGO_HOME", "/cache/cargo",
        "RUSTUP_HOME", "/cache/rustup",
        "CARGO_INCREMENTAL", "0",
        "CARGO_BUILD_JOBS", "4",
        // Checked explicitly by buildsInOwnTarget(), not rejected by hasCleanRustEnv().
        "CARGO_TARGET_DIR", "/workspace/target",
        "ANDROID_NDK_HOME", "/opt/android-ndk",
        "ANDROID_HOME", "/opt/android-sdk",
        "HOSTNAME", "runner-1");
    assertTrue(CargoTask.hasCleanRustEnv(clean));

    for (String dirtyKey : List.of(
        "RUSTFLAGS",
        "CARGO_ENCODED_RUSTFLAGS",
        "CARGO_BUILD_RUSTFLAGS",
        "CARGO_BUILD_TARGET",
        "RUSTC",
        "RUSTC_WRAPPER",
        "RUSTC_WORKSPACE_WRAPPER",
        "RUSTC_BOOTSTRAP",
        "RUSTUP_TOOLCHAIN",
        "CARGO_PROFILE_RELEASE_OPT_LEVEL",
        "CARGO_PROFILE_DEV_DEBUG",
        "CARGO_NDK_PLATFORM",
        "CARGO_UNSTABLE_BUILD_STD",
        "CARGO_CFG_TARGET_FEATURE",
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS",
        "CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS",
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER",
        "CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_RUNNER",
        "AWS_LC_SYS_CFLAGS",
        "AWS_LC_SYS_PREBUILT_NASM",
        "CC",
        "CXX",
        "AR",
        "ARFLAGS",
        "RANLIB",
        "CC_aarch64_linux_android",
        "CXX_x86_64_linux_android",
        "AR_aarch64_linux_android",
        "ARFLAGS_aarch64_linux_android",
        "RANLIB_aarch64_linux_android",
        "CFLAGS",
        "CXXFLAGS",
        "CPPFLAGS",
        "LDFLAGS",
        "CFLAGS_aarch64_linux_android",
        "CXXFLAGS_x86_64_linux_android",
        "CPPFLAGS_x86_64_linux_android",
        "LDFLAGS_aarch64_linux_android",
        "TARGET_CC",
        "TARGET_CFLAGS",
        "HOST_CC",
        "HOST_CFLAGS",
        "CRATE_CC_NO_DEFAULTS",
        "CMAKE_TOOLCHAIN_FILE",
        "CMAKE_C_FLAGS",
        "PKG_CONFIG",
        "PKG_CONFIG_PATH",
        "PKG_CONFIG_ALLOW_CROSS",
        "OPENSSL_DIR",
        "LIBCRYPTO_PATH")) {
      Map<String, String> dirty = new HashMap<>(clean);
      // Even an empty string can override `.cargo/config.toml` rustflags.
      dirty.put(dirtyKey, "");
      assertFalse(dirtyKey + " must disable Rust task caching", CargoTask.hasCleanRustEnv(dirty));
    }
  }

  @Test
  public void staleJniLibsTreeHandlesMissingDirectoryAndDisablesCachingWhenPresent() throws IOException {
    File workspaceDir = temporary.newFolder("workspace");
    File moduleDir = new File(workspaceDir, "android/ffi");
    assertTrue(moduleDir.mkdirs());
    Project project = ProjectBuilder.builder().withName("ffi").withProjectDir(moduleDir).build();

    Directory defaultJniLibs = project.getLayout().getProjectDirectory().dir("src/main/jniLibs");
    StubRustAndroidLibrary cleanTask =
        registerNative(project, "rustJniLibsClean", workspaceDir, new File(workspaceDir, "target"), true, false);
    cleanTask.getDefaultJniLibs().set(defaultJniLibs);
    cleanTask.getStaleJniLibs().from(project.fileTree(defaultJniLibs));

    // Missing directory: empty file tree, no error, and caching stays enabled.
    assertTrue(cleanTask.getStaleJniLibs().getFiles().isEmpty());
    assertFalse(cleanTask.hasStaleJniLibs());
    assertTrue(cleanTask.cacheableRun());
    assertTrue(cleanTask.canBeUpToDate());

    // Empty src/main/jniLibs directory: disables cache so build() runs and reports the error.
    assertTrue(defaultJniLibs.getAsFile().mkdirs());
    StubRustAndroidLibrary emptyDirTask =
        registerNative(project, "rustJniLibsEmptyDir", workspaceDir, new File(workspaceDir, "target"), true, false);
    emptyDirTask.getDefaultJniLibs().set(defaultJniLibs);
    emptyDirTask.getStaleJniLibs().from(project.fileTree(defaultJniLibs));
    assertTrue(emptyDirTask.hasStaleJniLibs());
    assertFalse(emptyDirTask.cacheableRun());
    assertFalse(emptyDirTask.canBeUpToDate());

    // Stray native library inside src/main/jniLibs: file tree is non-empty too.
    File stray = new File(defaultJniLibs.getAsFile(), "arm64-v8a/libtntmux_ffi.so");
    assertTrue(stray.getParentFile().mkdirs());
    Files.writeString(stray.toPath(), "stale");
    StubRustAndroidLibrary strayTask =
        registerNative(project, "rustJniLibsStray", workspaceDir, new File(workspaceDir, "target"), true, false);
    strayTask.getDefaultJniLibs().set(defaultJniLibs);
    strayTask.getStaleJniLibs().from(project.fileTree(defaultJniLibs));
    assertEquals(
        Set.of(stray.getCanonicalFile()),
        strayTask.getStaleJniLibs().getFiles().stream()
            .map(RustAndroidLibraryTest::canonical)
            .collect(Collectors.toSet()));
    assertFalse(strayTask.cacheableRun());
    assertFalse(strayTask.canBeUpToDate());
  }

  @Test
  public void cachingRequiresOwnTargetCleanEnvAndNonDistributionBuild() throws IOException {
    File workspaceDir = temporary.newFolder("workspace");
    File ownTarget = new File(workspaceDir, "target");
    File otherTarget = temporary.newFolder("shared-cargo-target");
    Project project = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();

    StubRustAndroidLibrary clean = registerNative(project, "clean", workspaceDir, ownTarget, true, false);
    assertTrue(clean.buildsInOwnTarget());
    assertTrue(clean.cacheableRun());
    assertTrue(clean.canBeUpToDate());

    // Distribution builds always opt out of caching and up-to-date reuse.
    StubRustAndroidLibrary dist = registerNative(project, "dist", workspaceDir, ownTarget, true, true);
    assertFalse(dist.cacheableRun());
    assertFalse(dist.canBeUpToDate());

    // Shared external target disables caching.
    StubRustAndroidLibrary shared = registerNative(project, "shared", workspaceDir, otherTarget, true, false);
    assertFalse(shared.buildsInOwnTarget());
    assertFalse(shared.cacheableRun());
    assertFalse(shared.canBeUpToDate());

    // Dirty Rust environment disables caching even in own target.
    StubRustAndroidLibrary dirty = registerNative(project, "dirty", workspaceDir, ownTarget, false, false);
    assertFalse(dirty.cacheableRun());
    assertFalse(dirty.canBeUpToDate());
  }

  @Test
  public void dirtyAndDistributionRunsInvalidateSubsequentCleanUpToDateChecksForNativeAndBindings()
      throws IOException {
    File workspaceDir = temporary.newFolder("workspace");
    File ownTarget = new File(workspaceDir, "target");

    // Simulate separate Gradle invocations against the same project directory (same getTemporaryDir()).
    Project dirtyRun = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustAndroidLibrary dirtyNative =
        registerNative(dirtyRun, "rustJniLibsDebug", workspaceDir, ownTarget, false, false);
    assertFalse(dirtyNative.canBeUpToDate());
    dirtyNative.beginCargoRun();
    // Marker exists immediately before Cargo runs (even if interrupted before finishCargoRun).
    assertTrue(dirtyNative.hasNonCacheableRunMarker());
    dirtyNative.finishCargoRun();
    assertTrue(dirtyNative.hasNonCacheableRunMarker());

    // Next invocation is clean: must NOT be up-to-date while the dirty marker is present.
    Project cleanAfterDirty = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustAndroidLibrary cleanNative =
        registerNative(cleanAfterDirty, "rustJniLibsDebug", workspaceDir, ownTarget, true, false);
    assertTrue(cleanNative.cacheableRun());
    assertFalse(cleanNative.canBeUpToDate());
    cleanNative.beginCargoRun();
    // Marker stays until Cargo finishes cleanly.
    assertTrue(cleanNative.hasNonCacheableRunMarker());
    cleanNative.finishCargoRun();
    assertFalse(cleanNative.hasNonCacheableRunMarker());
    assertTrue(cleanNative.canBeUpToDate());

    // Clean -> distribution run must also not be up-to-date and must taint the next clean run.
    Project distRun = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustAndroidLibrary distNative =
        registerNative(distRun, "rustJniLibsDebug", workspaceDir, ownTarget, true, true);
    assertFalse(distNative.canBeUpToDate());
    distNative.beginCargoRun();
    distNative.finishCargoRun();
    assertTrue(distNative.hasNonCacheableRunMarker());

    Project cleanAfterDist = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustAndroidLibrary cleanAfterDistNative =
        registerNative(cleanAfterDist, "rustJniLibsDebug", workspaceDir, ownTarget, true, false);
    assertFalse(cleanAfterDistNative.canBeUpToDate());

    // Same transition holds for RustBindings (dirty -> clean -> clean -> dirty).
    Project dirtyBindingsRun = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustBindings dirtyBindings =
        registerBindings(dirtyBindingsRun, "rustBindingsDebug", workspaceDir, ownTarget, false);
    assertFalse(dirtyBindings.canBeUpToDate());
    dirtyBindings.beginCargoRun();
    assertTrue(dirtyBindings.hasNonCacheableRunMarker());
    dirtyBindings.finishCargoRun();
    assertTrue(dirtyBindings.hasNonCacheableRunMarker());

    Project cleanBindingsRun = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustBindings cleanBindings =
        registerBindings(cleanBindingsRun, "rustBindingsDebug", workspaceDir, ownTarget, true);
    assertTrue(cleanBindings.cacheableRun());
    assertFalse(cleanBindings.canBeUpToDate());
    cleanBindings.beginCargoRun();
    assertTrue(cleanBindings.hasNonCacheableRunMarker());
    cleanBindings.finishCargoRun();
    assertFalse(cleanBindings.hasNonCacheableRunMarker());
    assertTrue(cleanBindings.canBeUpToDate());
  }

  @Test
  public void cacheableRunMemoizesCargoMetadataLookupPerTaskInstance() throws IOException {
    File workspaceDir = temporary.newFolder("workspace");
    File ownTarget = new File(workspaceDir, "target");
    Project project = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();

    StubRustAndroidLibrary nativeTask =
        registerNative(project, "rustJniLibsMemo", workspaceDir, ownTarget, true, false);
    assertTrue(nativeTask.canBeUpToDate());
    assertTrue(nativeTask.cacheableRun());
    nativeTask.beginCargoRun();
    nativeTask.finishCargoRun();
    assertEquals(1, nativeTask.getCargoCalls());

    StubRustBindings bindingsTask =
        registerBindings(project, "rustBindingsMemo", workspaceDir, ownTarget, true);
    assertTrue(bindingsTask.canBeUpToDate());
    assertTrue(bindingsTask.cacheableRun());
    bindingsTask.beginCargoRun();
    bindingsTask.finishCargoRun();
    assertEquals(1, bindingsTask.getCargoCalls());
  }

  @Test
  public void workspaceSourcesIncludeAllRustBuildInputs() throws IOException {
    File workspaceDir = temporary.newFolder("workspace");
    Files.createDirectories(new File(workspaceDir, "crates/tntmux-ffi").toPath());
    Files.createDirectories(new File(workspaceDir, "third_party/crates/dep").toPath());
    Files.createDirectories(new File(workspaceDir, ".cargo").toPath());
    File crateFile = new File(workspaceDir, "crates/tntmux-ffi/lib.rs");
    File thirdPartyFile = new File(workspaceDir, "third_party/crates/dep/lib.rs");
    File cargoToml = new File(workspaceDir, "Cargo.toml");
    File cargoLock = new File(workspaceDir, "Cargo.lock");
    File toolchain = new File(workspaceDir, "rust-toolchain.toml");
    File cargoConfig = new File(workspaceDir, ".cargo/config.toml");
    for (File file : List.of(crateFile, thirdPartyFile, cargoToml, cargoLock, toolchain, cargoConfig)) {
      Files.writeString(file.toPath(), "fixture\n");
    }

    Project project = ProjectBuilder.builder().withName("ffi").withProjectDir(workspaceDir).build();
    StubRustAndroidLibrary task =
        project.getTasks().register("rustJniLibsDebug", StubRustAndroidLibrary.class).get();
    RustLibraryPlugin.addWorkspaceSources(task.getSources(), project.getLayout().getProjectDirectory());

    Set<File> resolved = task.getSources().getAsFileTree().getFiles().stream()
        .map(RustAndroidLibraryTest::canonical)
        .collect(Collectors.toSet());
    for (File expected : List.of(crateFile, thirdPartyFile, cargoToml, cargoLock, toolchain, cargoConfig)) {
      assertTrue("missing workspace source " + expected, resolved.contains(canonical(expected)));
    }
  }

  private static StubRustAndroidLibrary registerNative(
      Project project,
      String name,
      File workspaceDir,
      File metadataTarget,
      boolean cleanEnv,
      boolean distributionBuild) {
    StubRustAndroidLibrary task =
        project.getTasks().register(name, StubRustAndroidLibrary.class).get();
    task.getWorkspace().set(workspaceDir);
    task.setMetadataTargetDirectory(metadataTarget);
    task.setCleanEnv(cleanEnv);
    task.getDefaultJniLibs().set(project.getLayout().getProjectDirectory().dir("src/main/jniLibs"));
    RustLibraryPlugin.configureNativeCaching(task, project.getProviders().provider(() -> distributionBuild));
    return task;
  }

  private static StubRustBindings registerBindings(
      Project project,
      String name,
      File workspaceDir,
      File metadataTarget,
      boolean cleanEnv) {
    StubRustBindings task =
        project.getTasks().register(name, StubRustBindings.class).get();
    task.getWorkspace().set(workspaceDir);
    task.setMetadataTargetDirectory(metadataTarget);
    task.setCleanEnv(cleanEnv);
    RustLibraryPlugin.configureBindingsCaching(task);
    return task;
  }

  private static File canonical(File file) {
    try {
      return file.getCanonicalFile();
    } catch (IOException error) {
      throw new AssertionError(error);
    }
  }
}
