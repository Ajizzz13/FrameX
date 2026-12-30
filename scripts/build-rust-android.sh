#!/usr/bin/env bash
# Builds libframex_core.so for every Android ABI shipped in the APK and copies
# the results into app/src/main/jniLibs for Gradle to package.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
API_LEVEL="${ANDROID_API_LEVEL:-29}"

find_ndk() {
    if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
        echo "${ANDROID_NDK_HOME}"
        return
    fi
    if [[ -n "${ANDROID_NDK_ROOT:-}" && -d "${ANDROID_NDK_ROOT}" ]]; then
        echo "${ANDROID_NDK_ROOT}"
        return
    fi
    local sdk=""
    for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${HOME}/Android/Sdk"; do
        if [[ -n "${candidate}" && -d "${candidate}/ndk" ]]; then
            sdk="${candidate}"
            break
        fi
    done
    if [[ -z "${sdk}" ]]; then
        echo "error: Android SDK with NDK not found; set ANDROID_NDK_HOME" >&2
        exit 1
    fi
    local newest
    newest="$(ls -1 "${sdk}/ndk" | sort -V | tail -n 1)"
    if [[ -z "${newest}" ]]; then
        echo "error: no NDK installed under ${sdk}/ndk" >&2
        exit 1
    fi
    echo "${sdk}/ndk/${newest}"
}

NDK="$(find_ndk)"
case "$(uname -s)" in
    Linux) HOST_TAG="linux-x86_64" ;;
    Darwin) HOST_TAG="darwin-x86_64" ;;
    *)
        echo "error: unsupported host $(uname -s)" >&2
        exit 1
        ;;
esac
TOOLCHAIN="${NDK}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
if [[ ! -d "${TOOLCHAIN}" ]]; then
    echo "error: NDK toolchain not found at ${TOOLCHAIN}" >&2
    exit 1
fi

OUT="${ROOT}/app/src/main/jniLibs"

build_abi() {
    local triple="$1"
    local abi="$2"
    local clang="$3"
    local cc="${TOOLCHAIN}/${clang}${API_LEVEL}-clang"
    local cxx="${TOOLCHAIN}/${clang}${API_LEVEL}-clang++"
    if [[ ! -x "${cc}" ]]; then
        echo "error: compiler ${cc} not found" >&2
        exit 1
    fi

    local target_env="${triple//-/_}"
    target_env="${target_env^^}"
    export "CARGO_TARGET_${target_env}_LINKER=${cc}"
    export "CC_${triple//-/_}=${cc}"
    export "CXX_${triple//-/_}=${cxx}"
    export "AR_${triple//-/_}=${TOOLCHAIN}/llvm-ar"

    cargo build \
        --manifest-path "${ROOT}/rust/Cargo.toml" \
        --release \
        --locked \
        -p framex-core \
        --target "${triple}"

    local built="${ROOT}/rust/target/${triple}/release/libframex_core.so"
    if [[ ! -f "${built}" ]]; then
        echo "error: expected library missing: ${built}" >&2
        exit 1
    fi
    mkdir -p "${OUT}/${abi}"
    cp "${built}" "${OUT}/${abi}/libframex_core.so"
    echo "packaged ${abi}/libframex_core.so ($(wc -c < "${built}") bytes)"
}

build_abi "aarch64-linux-android" "arm64-v8a" "aarch64-linux-android"
build_abi "armv7-linux-androideabi" "armeabi-v7a" "armv7a-linux-androideabi"
build_abi "x86_64-linux-android" "x86_64" "x86_64-linux-android"

echo "Native libraries ready in ${OUT}"
