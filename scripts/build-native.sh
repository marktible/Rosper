#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME}/ndk/28.2.13676358}
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo "Use a Linux or macOS Android build host." >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
output=app/build/rust-libs
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a x86_64-linux-android:x86_64; do
    target=${pair%:*}
    abi=${pair#*:}
    cc_target=${target/armv7-/armv7a-}
    key=${target//-/_}
    cargo_key=$(tr '[:lower:]' '[:upper:]' <<< "$key")
    env "CC_$key=$bin/${cc_target}29-clang" "AR_$key=$bin/llvm-ar" \
        "CARGO_TARGET_${cargo_key}_LINKER=$bin/${cc_target}29-clang" \
        CARGO_ENCODED_RUSTFLAGS=$'-Clink-arg=-Wl,-z,max-page-size=16384' \
        cargo build --locked --release --target "$target" -p rosper
    mkdir -p "$output/$abi"
    cp "${CARGO_TARGET_DIR:-target}/$target/release/librosper.so" "$output/$abi/"
done
