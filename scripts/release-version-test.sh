#!/usr/bin/env bash
# Small self-test for the tag -> version derivation used by the release workflow.
set -euo pipefail
cd "$(dirname "$0")/.."

assert_eq() { [[ "$1" == "$2" ]] || { echo "FAIL: expected '$2', got '$1'" >&2; exit 1; }; }

out=$(bash scripts/release-version.sh v1.2.3)
assert_eq "$(echo "$out" | sed -n 's/^VERSION_NAME=//p')" "1.2.3"
assert_eq "$(echo "$out" | sed -n 's/^VERSION_CODE=//p')" "10203"

out=$(bash scripts/release-version.sh v1.0.0)
assert_eq "$(echo "$out" | sed -n 's/^VERSION_CODE=//p')" "10000"

for bad in "1.2.3" "v1.2" "v1.2.3-beta" "v1.x.3" "release-1.2.3"; do
  if bash scripts/release-version.sh "$bad" >/dev/null 2>&1; then
    echo "FAIL: '$bad' should have been rejected" >&2
    exit 1
  fi
done

echo "release-version tests passed"
