//! Version-locked uniffi-bindgen runner (see `android/build-logic`'s `RustBindings` and
//! `scripts/jvm/gen-bindings.sh`).
//!
//! uniffi requires the bindgen binary and the scaffolding macro to come
//! from the same crate version; building the runner inside the
//! workspace guarantees that (and keeps it under the Cargo.lock pin).

fn main() {
    uniffi::uniffi_bindgen_main()
}
