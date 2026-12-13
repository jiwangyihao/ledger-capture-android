#!/usr/bin/env bash
# Read-only collection of LedgerCapture's startup diagnostics. No pairing/outbox reads.
set -euo pipefail
umask 077

usage() {
    printf 'Usage: ADB=/path/to/adb %s SERIAL [OUTPUT_PARENT]\n' "${0##*/}"
    printf 'Requires the selected device and KSU permission for the ADB shell. Does not change Root profiles or SELinux.\n'
}
if [[ ${1:-} == --help || ${1:-} == -h ]]; then usage; exit 0; fi
if [[ $# -lt 1 || $# -gt 2 || -z $1 ]]; then usage >&2; exit 2; fi
adb_bin=${ADB:-adb}
serial=$1
parent=${2:-${TMPDIR:-/tmp}}
if ! command -v "$adb_bin" >/dev/null; then printf 'ADB not found; set ADB explicitly.\n' >&2; exit 2; fi
if [[ $("$adb_bin" -s "$serial" get-state) != device ]]; then
    printf 'The explicitly selected ADB device is not online.\n' >&2
    exit 1
fi
mkdir -p "$parent"
out=$(mktemp -d "$parent/ledger-root-diagnostics.XXXXXX")
{
    printf 'Collected UTC: '; date -u '+%Y-%m-%dT%H:%M:%SZ'
    printf 'Collection is read-only; no Keystore, pairing preferences, event DB, or full logcat included.\n'
    "$adb_bin" -s "$serial" shell 'for key in ro.build.version.sdk ro.build.version.release ro.product.manufacturer ro.product.model; do printf "%s=" "$key"; getprop "$key"; done'
    "$adb_bin" -s "$serial" shell 'dumpsys package top.jwyihao.ledgercapture | grep -E "versionCode=|versionName="'
} > "$out/device.txt" 2>&1

# These are app-private, bounded launch records written by this app, not system-wide logs.
# su is a single explicit collection request, never a retry loop or a policy modification.
command='id; printf "SELinux="; getenforce
base=/data/user/0/top.jwyihao.ledgercapture/files/root-launch
if [ ! -d "$base" ]; then printf "No launch diagnostic directory (older build or no attempt).\n"; exit 0; fi
for name in result status daemon-exit stderr stderr-tail stdout stdout-tail; do
    find "$base" -maxdepth 2 -type f -name "$name" -exec /system/bin/sh -c '\''for file do printf "\n--- %s ---\n" "$file"; tail -c 16384 "$file"; printf "\n"; done'\'' sh {} +
done'
set +e
quoted="'${command//\'/\'\\\'\'}'"
"$adb_bin" -s "$serial" shell "su -c $quoted" > "$out/root-launch.txt" 2>&1
result=$?
set -e
printf 'ADB/su collection exit=%s\n' "$result" >> "$out/device.txt"
printf 'Diagnostics: %s\n' "$out"
if [[ $result -ne 0 ]]; then
    printf 'Root collection failed (exit %s); partial diagnostics retained. No permissions were changed.\n' "$result" >&2
    exit "$result"
fi
