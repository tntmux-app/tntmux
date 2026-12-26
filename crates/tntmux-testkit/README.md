# In-memory transport fixtures

`tntmux-testkit` provides the scripted asynchronous transport, tmux fixtures,
and shared `enter_gap`, `ops`, and `transport_suite` helper modules for Rust
tests. It depends on the core's public transport port, async-trait, and Tokio.
Only tests use it.

The core's scripted client integration tests exercise the scripted transport.
From the repository root, run them:

```sh
cargo test --locked -p tntmux-core --test core_plain scripted_client::
```
