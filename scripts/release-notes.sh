#!/usr/bin/env bash
# Render release notes from .github/release-notes-template.md.
# Usage: release-notes.sh <tag> <signed: true|false> <output-file>
set -euo pipefail
cd "$(dirname "$0")/.."

tag="${1:?usage: release-notes.sh <tag> <signed> <output>}"
signed="${2:?usage: release-notes.sh <tag> <signed> <output>}"
out="${3:?usage: release-notes.sh <tag> <signed> <output>}"
version="${tag#v}"

prev_tag="$(git describe --tags --abbrev=0 "${tag}^" 2>/dev/null || true)"
if [[ -n "$prev_tag" ]]; then
  range="${prev_tag}..${tag}"
else
  range="$tag"
fi

changes="$(git log --no-merges --pretty=format:'- %s (`%h`)' "$range")"
[[ -z "$changes" ]] && changes="- No commits recorded for this tag."

known_issues="$(awk '/^## Known Issues/{flag=1;next}/^## /{flag=0}flag' README.md | sed '/^[[:space:]]*$/d')"
[[ -z "$known_issues" ]] && known_issues="- Nothing listed."

if [[ "$signed" == "true" ]]; then
  signing_note="Signed release APK. Verify it with the attached \`SHA256SUMS\`."
else
  signing_note="**Unsigned APK.** No signing keystore is configured, so this build is \`app-release-unsigned.apk\` renamed for the release. Android refuses to install an unsigned APK at all, on a fresh install or an update. Sign it before distributing. This is stated rather than faked."
fi

export VERSION="$version" DATE="$(date -u +%Y-%m-%d)" CHANGES="$changes" KNOWN_ISSUES="$known_issues" SIGNING_NOTE="$signing_note" CHANGELOG="$changes"
python3 - "$out" <<'PY'
import os, re, sys

out = sys.argv[1]
with open('.github/release-notes-template.md', encoding='utf-8') as fh:
    text = fh.read()
allowed = ('VERSION', 'DATE', 'CHANGES', 'KNOWN_ISSUES', 'SIGNING_NOTE', 'CHANGELOG')
unknown = [t for t in re.findall(r'\{\{([A-Z_]+)\}\}', text) if t not in allowed]
if unknown:
    raise SystemExit('unknown placeholder in release notes: ' + ', '.join(sorted(set(unknown))))
for key in allowed:
    text = text.replace('{{%s}}' % key, os.environ.get(key, ''))
with open(out, 'w', encoding='utf-8') as fh:
    fh.write(text)
PY
echo "wrote $out"
