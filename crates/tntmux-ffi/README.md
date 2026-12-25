# UniFFI bridge

`tntmux-ffi` owns the Tokio runtime, and projects the core's types and callbacks
across the boundary. It depends on the core, log, Tokio, and UniFFI. See the
[FFI contract](../../docs/ffi.md).

Run the tests from the repository root:

```sh
cargo test --locked -p tntmux-ffi --lib
```
