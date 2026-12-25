# Android diagnostics

`:diagnostics` owns support diagnostics, redacted state-transition breadcrumbs,
local crash capture and API 30+ tombstone parsing, opt-in zero-SDK Sentry crash
reporting, and energy instrumentation. It uses `:core:model` records,
`:core:workspace` state, `:termlib` terminal APIs, and native counters and log
events from `:ffi`.

From the repository root, run `scripts/dev/test.py EnergyReportTest
DiagnosticsClipboardTest SentryCrashReporterTest`.
