// The `:ffi` module is the tntmux-ffi AAR: per-ABI `libtntmux_ffi.so`, cross-built by cargo-ndk
// (`--locked`), and the UniFFI-generated Kotlin bindings. The tntmux.rust-library plugin builds
// both from the Cargo workspace using rust-library.properties.
plugins {
    id("tntmux.android-library")
    id("tntmux.rust-library")
}

android {
    namespace = "com.tntmux.ffi"
    ndkVersion = libs.versions.android.ndk.get()
}

dependencies {
    // JNA is the uniffi Kotlin bindings' FFI runtime. The `@aar` artifact bundles
    // `libjnidispatch.so` per ABI. JNA is dual-licensed under LGPL-2.1 and Apache-2.0, and the
    // app uses it under Apache-2.0 (`docs/toolchain-pins.md`).
    implementation(variantOf(libs.jna) { artifactType("aar") })
}
