#!/bin/bash
# zstandard_ios's pod (CocoaPods only: the Camera, apple_build.ps1's $NoSpm)
# runs scripts/sync_zstd.sh, which copies zstd's C source from a folder
# named zstandard_native beside it; the pub cache's is
# zstandard_native-<version> (2026-12-16 on Codemagic, 2026-12-18 on GitHub:
# "zstd source not found"). This gives it that name, the version the app
# locked. Both packages' real folders come from package_config.json, and the
# link goes beside zstandard_ios both in the cache and under
# ios/.symlinks/plugins (the script may see either path).
#
# One copy for every build (tools\apple, copied into each build repo as
# .github/scripts/link_zstd.sh by kernel.ps1's Copy-KernelScripts); run from
# the app's folder after flutter pub get, before pod install:
#   bash "$GITHUB_WORKSPACE/.github/scripts/link_zstd.sh"     (GitHub)
#   bash "$CM_BUILD_DIR/.github/scripts/link_zstd.sh"         (Codemagic)
# An app without zstandard: nothing to do.
set -u
[ -f .dart_tool/package_config.json ] || { echo "link_zstd: no package_config.json (run flutter pub get)"; exit 0; }
rootof() { grep -A 2 "\"name\": \"$1\"" .dart_tool/package_config.json \
  | sed -n 's/.*"rootUri": "file:\/\/\([^"]*\)".*/\1/p' | head -1 | sed 's:/*$::'; }
ZN=$(rootof zstandard_native); ZI=$(rootof zstandard_ios)
if [ -z "$ZN" ]; then echo "link_zstd: no zstandard in this app."; exit 0; fi
echo "zstandard_native: $ZN  zstandard_ios: ${ZI:-none}"
if [ -f "$ZN/src/zstd/zstd.h" ]; then
  [ -n "$ZI" ] && ln -sfn "$ZN" "$(dirname "$ZI")/zstandard_native"
  mkdir -p ios/.symlinks/plugins
  ln -sfn "$ZN" ios/.symlinks/plugins/zstandard_native
  echo "Linked zstandard_native beside zstandard_ios."
else
  echo "WARNING: $ZN has no src/zstd/zstd.h"; ls "$ZN" "$ZN/src" || true
fi
