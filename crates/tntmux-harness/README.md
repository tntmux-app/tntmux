# Docker transport harness

`tntmux-harness` provides a test-only sshd with a matrix of tmux versions. It
uses only the Rust standard library, and runs Docker and the OpenSSH tools.

From the repository root, build the pinned image and run the smoke tests:

```sh
scripts/harness/build-image.sh
TNTMUX_DOCKER_HARNESS=1 cargo test --locked -p tntmux-harness --test smoke -- --include-ignored
```
