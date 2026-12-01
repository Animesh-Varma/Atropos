#!/bin/bash
# check-version.sh — enforce the version schema on a repo before merging into dev.
#
# Release:  versionName "X.Y.Z"      versionCode X*10000 + Y*100 + Z
# Dev:      versionName "X.Y.Z-devN" versionCode X*10000 + Y*100 + Z + 50 + N
#
# The dev offset of 50 keeps dev builds above the release they precede and below
# the next patch, so installs upgrade in the right order.
set -u
ROOT="${1:-.}"
GRADLE="$ROOT/app/build.gradle.kts"
[ -f "$GRADLE" ] || { echo "FAIL: $GRADLE not found"; exit 1; }

NAME=$(grep -oE 'versionName = envVersionName \?: "[^"]+"' "$GRADLE" | sed -E 's/.*"([^"]+)"$/\1/')
CODE=$(grep -oE 'versionCode = envVersionCode \?: [0-9]+' "$GRADLE" | grep -oE '[0-9]+$')

[ -n "$NAME" ] && [ -n "$CODE" ] || { echo "FAIL: could not read versionName/versionCode defaults"; exit 1; }

python3 - "$NAME" "$CODE" <<'PY'
import re, sys
name, code = sys.argv[1], int(sys.argv[2])

dev = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)-dev(\d+)", name)
rel = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)", name)

if dev:
    major, minor, patch, n = map(int, dev.groups())
    base = major * 10000 + minor * 100 + patch
    expected = base + 50 + n
    kind = "dev"
elif rel:
    major, minor, patch = map(int, rel.groups())
    expected = major * 10000 + minor * 100 + patch
    kind = "release"
else:
    print(f"FAIL: versionName '{name}' is neither X.Y.Z nor X.Y.Z-devN")
    sys.exit(1)

if code != expected:
    print(f"FAIL: {kind} {name} should have versionCode {expected}, found {code}")
    sys.exit(1)

print(f"OK: {kind} {name} versionCode {code}")
PY
