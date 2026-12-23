#!/usr/bin/env bash
# Gate untuk binary yang di-exec: PIE, linker Android, dan NEEDED hanya pustaka sistem.
set -euo pipefail
for f in "$@"; do
  hdr=$(readelf -h "$f")
  case "$hdr" in *AArch64*|*X86-64*) want=/system/bin/linker64 ;; *) want=/system/bin/linker ;; esac
  grep -qE 'Type:\s+DYN' <<<"$hdr" || { echo "GAGAL $f: bukan PIE"; exit 1; }
  interp=$(readelf -l "$f" | sed -n 's/.*program interpreter: \(.*\)]/\1/p')
  [ "$interp" = "$want" ] || { echo "GAGAL $f: INTERP='$interp', harus $want"; exit 1; }
  bad=$(readelf -d "$f" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' | grep -vxE 'lib(log|dl|c|m)\.so' || true)
  [ -z "$bad" ] || { echo "GAGAL $f: NEEDED tidak diizinkan: $bad"; exit 1; }
  echo "OK $f ($interp)"
done
