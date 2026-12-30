# TinyASR Android Native Bridge

Built from pinned `dkaraush/tinyasr` (Apache-2.0):
- Commit SHA: `c2e03f26442ab2e4b9e14c3919a85eede2f86d84`
- ABI: `arm64-v8a` (`aarch64-linux-android`, API 26+)
- Output: `app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so`
- Linked with `-Wl,-z,max-page-size=16384` for Android 15+ 16 KB page-size support.

No Rust toolchain is required for regular Android Gradle builds or CI; the prebuilt `.so` is committed directly under `app/src/main/jniLibs/`.
