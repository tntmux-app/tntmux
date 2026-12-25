# In-memory transport fixtures

`tntmux-testkit` provides the scripted asynchronous transport and the tmux
fixtures for Rust tests. It depends on the core's public transport port,
async-trait, and Tokio. Only tests use it.

The core's scripted client integration tests exercise these fixtures. From the
repository root, run them:

```sh
cargo test --locked -p tntmux-core --test scripted_client
```
