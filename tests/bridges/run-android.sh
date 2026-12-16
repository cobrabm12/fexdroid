#!/usr/bin/env bash
# Run from the repository root with ANDROID_HOME and ANDROID_SERIAL set.
set -eu
: "${ANDROID_SERIAL:?select an emulator or device}"
adb="$ANDROID_HOME/platform-tools/adb"
abi=$("$adb" shell -n getprop ro.product.cpu.abi | tr -d '\r')
case "$abi" in
    x86_64) arch=x86_64 ;;
    arm64-v8a) arch=aarch64 ;;
    *) echo "Unsupported ABI $abi" >&2; exit 1 ;;
esac
cc="$ANDROID_HOME/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/${arch}-linux-android28-clang"
out=$(mktemp -d)
remote="/data/local/tmp/fex-bridges-$$"
trap 'rm -f "$out/audio" "$out/pixels" "$out/xinput" "$out/display"; rmdir "$out"; "$adb" shell -n "rm -f $remote"' EXIT
for test in pixels audio xinput display; do
    flags=()
    if [[ $test == audio ]]; then
        flags=(-Wl,--wrap=AAudioStream_write,--wrap=AAudioStream_close
               -Wl,--wrap=AAudioStream_getXRunCount,--wrap=AAudio_createStreamBuilder -laaudio -llog)
    elif [[ $test == display ]]; then
        flags=(-landroid -llog)
    elif [[ $test == xinput ]]; then
        flags=(-llog)
    fi
    "$cc" -std=c17 -O2 -Wall -Wextra -Werror "tests/bridges/$test.c" "${flags[@]}" -o "$out/$test"
    "$adb" push "$out/$test" "$remote"
    "$adb" shell -n "chmod 700 $remote && $remote"
done
