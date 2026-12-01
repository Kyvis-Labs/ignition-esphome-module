#!/usr/bin/env bash
# Negative test for a signed module: the verifier must reject a copy with a modified entry and a
# copy with an added, unsigned entry. Exits non-zero if either tampered copy is accepted.
#
# Usage: tamper-test.sh [signed.modl] [expected-sha256]
set -euo pipefail

module="${1:-esphome-device-build/target/ESP-Home-device-driver-signed.modl}"
fp_args=()
[[ -z "${2:-}" ]] || fp_args=("$2")

[[ -f "$module" ]] || { echo "tamper-test: module not found: $module" >&2; exit 2; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# The untouched module must pass first, otherwise the test proves nothing.
verify-module.sh "$module" "${fp_args[@]}" >/dev/null

failures=0
expect_rejected() {
    local label="$1" file="$2"
    if verify-module.sh "$file" "${fp_args[@]}" >/dev/null 2>&1; then
        echo "tamper-test: FAIL - $label was accepted" >&2
        failures=$((failures + 1))
    else
        echo "tamper-test: ok   - $label rejected"
    fi
}

# 1. Modify a signed entry.
cp "$module" "$work/modified.modl"
(cd "$work" && unzip -q modified.modl module.xml && printf '\n<!-- tampered -->\n' >> module.xml \
    && zip -q modified.modl module.xml && rm module.xml)
expect_rejected "modified module.xml" "$work/modified.modl"

# 2. Add an entry that has no signature.
cp "$module" "$work/added.modl"
(cd "$work" && echo "extra" > extra.txt && zip -q added.modl extra.txt && rm extra.txt)
expect_rejected "added unsigned entry" "$work/added.modl"

[[ $failures -eq 0 ]] || exit 1
echo "tamper-test: passed"
