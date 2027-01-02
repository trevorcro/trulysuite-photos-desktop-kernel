#!/bin/bash
# Kernel-only iPhone builds (2026-12-17/18), and Android APKs on a Linux
# runner since 2026-12-18: the app comes as a Dart kernel made on Windows
# for that platform, gzipped and encrypted (kernel/app.dill.gz.enc), not as
# source. Copied into every build repo as .github/scripts/use_kernel.sh by
# tools\apple\kernel.ps1 and run by the workflows (TrulySuiteFriends ios.yml,
# tools\apple\apple_build.yml, tools\github\android_build.yml) right after
# Flutter is set up (Linux and macOS alike):
#   bash "$GITHUB_WORKSPACE/.github/scripts/use_kernel.sh"
# With no kernel (a private source build) it does nothing.
# An argument names the kernel file in kernel/ (desktop repos hold two,
# 2026-12-18: windows.dill.gz.enc, linux.dill.gz.enc); app.dill.gz.enc when
# none. On a Windows runner it runs in Git Bash (the flutter bash script
# hands over to flutter.bat there).
#
# The key is the repo's TRULY_KERNEL_KEY secret (64 hex characters, from
# %USERPROFILE%\.trustedmutuals\ios-kernel.key on the user's PC). File
# format: 16-byte IV, then AES-256-CBC (PKCS7), as kernel.ps1 writes it.
#
# Flutter's KernelSnapshot is patched (common.dart.patched) to copy the
# kernel named by TRULY_PREBUILT_DILL instead of compiling, and the tool is
# rebuilt once with the patch. gen_snapshot then makes the app from it,
# obfuscated: TRULY_OBFUSCATE is what the workflows add to their
# flutter build --config-only lines, the mapping kept outside the app. The
# Android APK workflow does not use it (APKs are never obfuscated, build
# rule 8).
#
# "web" as the argument (2026-12-21, web_github_build.ps1): the web build's
# two kernels, kernel/web-wasm.dill.gz.enc (dart2wasm) and
# kernel/web-js.dill.gz.enc (dart2js, the JavaScript fallback), beside the
# Android kernel in the app's Android repo, opened to $RUNNER_TEMP, Flutter's web
# target patched by patch_flutter_web.py to finish from them
# (TRULY_PREBUILT_WASM_DILL, TRULY_PREBUILT_JS_DILL), and the tool rebuilt.
set -euo pipefail
W="$GITHUB_WORKSPACE"
# open <encrypted kernel> <plain kernel>
open_kernel() {
  local iv
  iv=$(head -c 16 "$1" | od -An -tx1 | tr -d ' \n')
  tail -c +17 "$1" | openssl enc -d -aes-256-cbc -K "$TRULY_KERNEL_KEY" -iv "$iv" | gunzip > "$2"
  ls -la "$2"
}
if [ "${1:-}" = web ]; then
  if [ -z "${TRULY_KERNEL_KEY:-}" ]; then echo "No TRULY_KERNEL_KEY secret: the kernels cannot be opened."; exit 1; fi
  open_kernel "$W/kernel/web-wasm.dill.gz.enc" "$RUNNER_TEMP/wasm.dill"
  open_kernel "$W/kernel/web-js.dill.gz.enc" "$RUNNER_TEMP/js.dill"
  python3 -I "$W/.github/scripts/patch_flutter_web.py" "$FLUTTER_ROOT"
  rm -f "$FLUTTER_ROOT/bin/cache/flutter_tools.snapshot" "$FLUTTER_ROOT/bin/cache/flutter_tools.stamp"
  flutter --version
  {
    echo "TRULY_PREBUILT_WASM_DILL=$RUNNER_TEMP/wasm.dill"
    echo "TRULY_PREBUILT_JS_DILL=$RUNNER_TEMP/js.dill"
  } >> "$GITHUB_ENV"
  exit 0
fi
K="$W/kernel/${1:-app.dill.gz.enc}"
# A private repo may hold it not encrypted (app.dill.gz; Codemagic, 2026-12-31).
PLAIN="${K%.enc}"
if [ ! -f "$K" ] && [ -f "$PLAIN" ]; then
  gunzip -c "$PLAIN" > "$RUNNER_TEMP/app.dill"
  ls -la "$RUNNER_TEMP/app.dill"
else
  if [ ! -f "$K" ]; then echo "No kernel: a source build."; exit 0; fi
  if [ -z "${TRULY_KERNEL_KEY:-}" ]; then echo "No TRULY_KERNEL_KEY secret: the kernel cannot be opened."; exit 1; fi
  open_kernel "$K" "$RUNNER_TEMP/app.dill"
fi
FT="$FLUTTER_ROOT/packages/flutter_tools"
cp "$W/.github/scripts/common.dart.patched" "$FT/lib/src/build_system/targets/common.dart"
rm -f "$FLUTTER_ROOT/bin/cache/flutter_tools.snapshot" "$FLUTTER_ROOT/bin/cache/flutter_tools.stamp"
flutter --version
grep -c TRULY_PREBUILT_DILL "$FT/lib/src/build_system/targets/common.dart"
{
  echo "TRULY_PREBUILT_DILL=$RUNNER_TEMP/app.dill"
  echo "TRULY_OBFUSCATE=--obfuscate --split-debug-info=$RUNNER_TEMP/debug-info"
} >> "$GITHUB_ENV"
