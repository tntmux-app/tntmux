package com.tntmux.buildlogic.canary;

import org.junit.runner.Description;

/** Exposes a type from a used compile-only API dependency. */
public interface JvmCanary {
  Description describe();
}
