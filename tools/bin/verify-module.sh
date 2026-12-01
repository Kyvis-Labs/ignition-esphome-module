#!/usr/bin/env bash
# Verify a signed .modl against an expected certificate SHA-256 fingerprint.
#
# Usage: verify-module.sh [module.modl] [expected-sha256]
#   module          default: esphome-device-build/target/ESP-Home-device-driver-signed.modl
#   expected-sha256 default: $EXPECTED_CERT_SHA256, else signing/lokomoti-signing.sha256
set -euo pipefail

module="${1:-esphome-device-build/target/ESP-Home-device-driver-signed.modl}"
fingerprint="${2:-${EXPECTED_CERT_SHA256:-}}"

if [[ -z "$fingerprint" ]]; then
    fp_file="${FINGERPRINT_FILE:-signing/lokomoti-signing.sha256}"
    if [[ ! -f "$fp_file" ]]; then
        echo "verify-module: no expected fingerprint (pass it, set EXPECTED_CERT_SHA256, or commit $fp_file)" >&2
        exit 2
    fi
    fingerprint="$(tr -d '[:space:]' < "$fp_file")"
fi

if [[ ! -f "$module" ]]; then
    echo "verify-module: module not found: $module" >&2
    exit 2
fi

exec java -cp /opt/tools/classes VerifyModuleSignature "$module" "$fingerprint"
