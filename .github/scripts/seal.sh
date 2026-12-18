#!/bin/bash
# Encrypts what a run is about to upload (2026-12-18): a public repo's run
# artifacts can be downloaded by any signed-in GitHub user, and an .ipa
# holds the compiled app and every asset, the debug mapping undoes the
# obfuscation. Copied into every build repo as .github/scripts/seal.sh by
# tools\apple\kernel.ps1; the workflows run it on their out folder before
# actions/upload-artifact:
#   bash "$GITHUB_WORKSPACE/.github/scripts/seal.sh" <folder>
# Each file in <folder> becomes <file>.enc, each folder <folder>.tar.gz.enc,
# the plain copy deleted. With no TRULY_KERNEL_KEY (a private repo) it does
# nothing. kernel.ps1's Unprotect-Downloads opens them on the user's PC.
# Format: 16-byte IV, then AES-256-CBC (PKCS7).
set -euo pipefail
D="$1"
if [ -z "${TRULY_KERNEL_KEY:-}" ]; then echo "No TRULY_KERNEL_KEY: uploads left as they are (private repo)."; exit 0; fi
if [ ! -d "$D" ]; then echo "Nothing in $D to seal."; exit 0; fi
# The IV as bytes from openssl itself, its hex from od (no xxd: not on every
# runner image, 2026-12-18, the Linux Android builds).
seal() {
  openssl rand -out "$1.iv" 16
  IV=$(od -An -tx1 "$1.iv" | tr -d ' \n')
  { cat "$1.iv"; openssl enc -aes-256-cbc -K "$TRULY_KERNEL_KEY" -iv "$IV" -in "$1"; } > "$1.enc"
  rm -f "$1" "$1.iv"
  echo "Sealed $(basename "$1")"
}
for p in "$D"/*; do
  [ -e "$p" ] || continue
  case "$p" in *.enc) continue ;; esac
  if [ -d "$p" ]; then
    if [ -z "$(ls -A "$p")" ]; then rm -rf "$p"; continue; fi
    tar -czf "$p.tar.gz" -C "$p" .
    rm -rf "$p"
    seal "$p.tar.gz"
  else
    seal "$p"
  fi
done
