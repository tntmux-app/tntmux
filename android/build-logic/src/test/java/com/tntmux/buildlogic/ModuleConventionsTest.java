package com.tntmux.buildlogic;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

/** The compiler arguments the conventions give a module's Kotlin compilations. */
public final class ModuleConventionsTest {
  @Test
  public void ourModulesTurnOnTheExtraCheckersAndFailEachUnusedCodeDiagnostic() {
    assertEquals(
        List.of(
            "-Wextra",
            "-Xwarning-level=UNUSED_VARIABLE:error",
            "-Xwarning-level=VARIABLE_NEVER_READ:error",
            "-Xwarning-level=ASSIGNED_VALUE_IS_NEVER_READ:error",
            "-Xwarning-level=VARIABLE_INITIALIZER_IS_REDUNDANT:error",
            "-Xwarning-level=UNUSED_ANONYMOUS_PARAMETER:error",
            "-Xwarning-level=UNUSED_EXPRESSION:error",
            "-Xwarning-level=UNUSED_LAMBDA_EXPRESSION:error"),
        ModuleConventions.unusedCodeArguments(":core:model"));
  }

  @Test
  public void modulesWhoseSourcesOthersWriteKeepTheDefaults() {
    assertEquals(List.of(), ModuleConventions.unusedCodeArguments(":termlib"));
    assertEquals(List.of(), ModuleConventions.unusedCodeArguments(":ffi"));
  }
}
