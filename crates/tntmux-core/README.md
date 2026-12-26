# Rust core

`tntmux-core` connects to hosts over SSH, runs tmux's control mode there, and
keeps each session's model for the app. It has no UI and no FFI. Its modules:

| Module        | Purpose                                                                                          |
| ------------- | ------------------------------------------------------------------------------------------------ |
| `transport`   | The SSH transport port, russh (`transport-russh`), and OpenSSH (`desktop-tools`)                 |
| `hostkey`     | Host-key verification, the Android pin store, and the desktop tailnet verifier (`desktop-tools`) |
| `keys`        | SSH key generation, and private-key import                                                       |
| `control`     | The control-mode protocol: framing, replies, the session model, layouts, input, and passthrough  |
| `client`      | The service layer: connection pool, session actors, lifecycle, and event delivery                |
| `ops`         | One-shot tmux operations                                                                         |
| `discovery`   | Tailnet peers from the Tailscale CLI (`desktop-tools`)                                           |
| `failure`     | Typed failures, and their retry classes                                                          |
| `diagnostics` | Safe operational warnings for the app's log                                                      |
| `energy`      | Always-on energy counters                                                                        |

Its normal dependencies are pinned crates.io crates only. The only workspace
crates it uses are dev dependencies: the testkit and the Docker harness. The FFI
crate depends on the core, not the reverse. Host keys and the auth chain follow
[Host keys and authentication](../../docs/security/host-keys-and-auth.md).

From the repository root, run the tests with `ssh` and `ssh-keygen` installed.
To run fewer, name a target and a filter, such as `--test core_plain
scripted_client::` or `--lib transport::russh::`.

```sh
cargo test --locked -p tntmux-core --features transport-russh,desktop-tools
```

The tests that need a local tmux, the Docker harness, or a real host report as
ignored. [Running them yourself](../../docs/ci.md#running-them-yourself) says
how to run them.
