#!/usr/bin/env bash
# Builds the native half of the Android port on Linux (Ubuntu 24.04, or WSL2 on
# Windows) and leaves the three libraries the APK needs in $OUT_LIBS.
#
#   bash android/build_wsl.sh            # everything, from a clean tree
#   bash android/build_wsl.sh codegen    # only regenerate the C++ from default.xex
#
# Then, on the machine that has the Android SDK (Windows is fine):
#   python android/build_apk.py --libs <OUT_LIBS> --output out/UT3.apk
#
# Needs: clang-19 (the host rexglue tool uses std::expected; clang 18 reports a
# too-old __cpp_concepts for libstdc++ 14), cmake, ninja, python3, git,
# libx11-xcb-dev libwayland-dev libxcb1-dev pkg-config, and the Android NDK r27
# (ANDROID_NDK_HOME). The repository has to be a real Linux checkout: the vendored
# sources contain symlinks that a Windows checkout turns into text files.
# Also expects the game's executable at ../game_xex/default.xex.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the NDK r27 directory}"
OUT_LIBS="${OUT_LIBS:-$HOME/work/apklibs}"
JOBS="${JOBS:-$(nproc)}"
HOST_CC="${HOST_CC:-clang-19}"
HOST_CXX="${HOST_CXX:-clang++-19}"

export REXGLUE_HOST_TOOL="$ROOT/sdk/out/linux-amd64/Release/rexglue"
export REXGLUE_ANDROID_SDK="$ROOT/sdk/out/install/android-arm64"
STRIP="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

cd "$ROOT/sdk"

# 1. The host tool that turns default.xex into C++.
if [ ! -x "$REXGLUE_HOST_TOOL" ]; then
  cmake --preset linux-amd64 -Wno-dev -DCMAKE_C_COMPILER="$HOST_CC" -DCMAKE_CXX_COMPILER="$HOST_CXX"
  cmake --build --preset linux-amd64-release --target rexglue --parallel "$JOBS"
fi

# 2. The game's code, generated from the player's own default.xex (about 25 s).
cd "$ROOT"
"$REXGLUE_HOST_TOOL" codegen ut3_manifest.toml
[ "${1:-}" = codegen ] && exit 0

# 3. The runtime for Android. The empty compiler overrides let the NDK toolchain
#    pick its own clang instead of the preset's host "clang".
cd "$ROOT/sdk"
cmake --preset android-arm64 -Wno-dev -DCMAKE_C_COMPILER= -DCMAKE_CXX_COMPILER=
cmake --build --preset android-arm64-release --parallel "$JOBS"
cmake --install out/build/android-arm64 --config Release

# 4. The game: libmain.so, the recompiled code plus the app. libadrenotools
#    (custom Vulkan drivers) is fetched next to it, with its submodule.
cd "$ROOT"
if [ ! -f third_party/libadrenotools/CMakeLists.txt ]; then
  git clone --recursive --depth 1 https://github.com/bylaws/libadrenotools third_party/libadrenotools
fi
cmake --preset android-arm64-release
cmake --build --preset android-arm64-release --parallel "$JOBS"

# 5. What goes into the APK, without symbols.
mkdir -p "$OUT_LIBS"
"$STRIP" --strip-unneeded -o "$OUT_LIBS/libmain.so" out/build/android-arm64-release/libmain.so
for lib in librexruntime.so librexgpu-xenos.so; do
  "$STRIP" --strip-unneeded -o "$OUT_LIBS/$lib" "$REXGLUE_ANDROID_SDK/lib/$lib"
done
# libadrenotools' hooks: they have to sit in the app's native library folder.
for hook in libhook_impl.so libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so; do
  "$STRIP" --strip-unneeded -o "$OUT_LIBS/$hook" "$(find out/build/android-arm64-release/adrenotools -name "$hook" | head -1)"
done
ls -l "$OUT_LIBS"
