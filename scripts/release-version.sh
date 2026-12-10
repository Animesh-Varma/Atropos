#!/usr/bin/env bash
# Derive VERSION_NAME/VERSION_CODE from a release tag (v<major>.<minor>.<patch>).
# Fails loudly for anything else; never guesses.
set -euo pipefail

tag="${1:-}"
if [[ -z "$tag" ]]; then
  echo "error: usage: release-version.sh <tag>" >&2
  exit 2
fi
if [[ ! "$tag" =~ ^v([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
  echo "error: tag '$tag' is not v<major>.<minor>.<patch>" >&2
  exit 1
fi

major="${BASH_REMATCH[1]}"
minor="${BASH_REMATCH[2]}"
patch="${BASH_REMATCH[3]}"
code=$((major * 10000 + minor * 100 + patch))

printf 'VERSION_NAME=%s\n' "${major}.${minor}.${patch}"
printf 'VERSION_CODE=%s\n' "$code"
