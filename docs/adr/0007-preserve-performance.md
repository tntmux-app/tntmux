# Preserve performance and battery life across changes

- Status: Accepted
- Date: 2026-11-12

## Context

TNTmux targets phone-class battery life and smooth rendering, verified by
repeatable benchmark, lifecycle, and energy measurements. Feature changes and
architecture refactors can accidentally move work back onto hot paths or revive
background wakeups.

## Decision

Require no statistically significant loss of performance or battery life for any
change. The
[performance and battery rule](../../ARCHITECTURE.md#performance-and-battery)
defines how to judge affected measurements, lifecycle proofs, background work,
and memory. A maintainer must approve any exception.

## Consequences

Check affected scenarios on a test phone after changes likely to affect hot
paths or background work. Fix statistically significant regressions, and
document any unavoidable exception for maintainer approval before merging.
