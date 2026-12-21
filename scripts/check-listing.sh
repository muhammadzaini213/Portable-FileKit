#!/usr/bin/env bash
# Checks the F-Droid store listing in fastlane/metadata/android against F-Droid's limits.
set -euo pipefail
cd "$(dirname "$0")/../fastlane/metadata/android"
bad=0
fail() { echo "listing: $*"; bad=1; }
chars() { python3 -c 'import sys; print(len(open(sys.argv[1], encoding="utf-8").read().rstrip("\n")))' "$1"; }
for lang in */; do
    lang="${lang%/}"
    for f in title.txt:50 short_description.txt:80 full_description.txt:4000; do
        file="$lang/${f%%:*}" max="${f##*:}"
        [[ -s "$file" ]] || { fail "$file is missing"; continue; }
        (( $(chars "$file") <= max )) || fail "$file is longer than $max characters"
    done
    for c in "$lang"/changelogs/*.txt; do
        [[ -e "$c" ]] || continue
        (( $(chars "$c") <= 500 )) || fail "$c is longer than 500 characters"
    done
done
[[ -s en-US/images/icon.png ]] || fail "en-US/images/icon.png is missing"
ls en-US/images/phoneScreenshots/*.png >/dev/null 2>&1 || fail "no phone screenshots"
code="$(sed -E 's/.*\+//' ../../../VERSION | tr -d '[:space:]')"
[[ -s "en-US/changelogs/$code.txt" ]] || echo "note: no en-US/changelogs/$code.txt for this build"
(( bad == 0 )) && echo "listing ok"
exit "$bad"
