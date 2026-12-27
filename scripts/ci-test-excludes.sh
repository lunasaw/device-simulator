#!/usr/bin/env bash
# Print the Surefire -Dtest selector (default unit-test includes, minus the exclusions) built from scripts/offline-excludes.txt,
# so CI and scripts/OfflineSurefire.java skip exactly the same methods.
set -euo pipefail
cd "$(dirname "$0")/.."
# -Dtest replaces Surefire's default includes, so repeat them to keep *IT classes (run by Failsafe/live) out.
printf '%s,' 'Test*' '*Test' '*Tests' '*TestCase'
grep -vE '^[[:space:]]*(#|$)' scripts/offline-excludes.txt | cut -f1 | sed 's/^/!/' | paste -sd, -
