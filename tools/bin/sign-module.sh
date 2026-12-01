#!/usr/bin/env bash
# Sign the unsigned .modl with Inductive Automation's module-signer, then verify the result.
# Fails closed: the signed module only appears at MODULE_OUT after verification passes.
#
# Environment (all optional):
#   KEY_DIR              private key folder mount (default /keys)
#   SIGNING_KEYSTORE     keystore (default $KEY_DIR/lokomoti-signing.p12)
#   SIGNING_ALIAS        key alias (default lokomoti)
#   SIGNING_CHAIN        PKCS#7 chain (default signing/lokomoti-signing.p7b, else $KEY_DIR/...)
#   EXPECTED_CERT_SHA256 expected certificate fingerprint (default signing/lokomoti-signing.sha256,
#                        else $KEY_DIR/...)
#   SIGNING_PASSWORD     keystore password; prompted for if unset and a terminal is attached
#   MODULE_IN            default esphome-device-build/target/ESP-Home-device-driver-unsigned.modl
#   MODULE_OUT           default esphome-device-build/target/ESP-Home-device-driver-signed.modl
set -euo pipefail
set +x

KEY_DIR="${KEY_DIR:-/keys}"
NAME="${SIGNING_NAME:-lokomoti-signing}"
ALIAS="${SIGNING_ALIAS:-lokomoti}"
KEYSTORE="${SIGNING_KEYSTORE:-$KEY_DIR/$NAME.p12}"
MODULE_IN="${MODULE_IN:-esphome-device-build/target/ESP-Home-device-driver-unsigned.modl}"
MODULE_OUT="${MODULE_OUT:-esphome-device-build/target/ESP-Home-device-driver-signed.modl}"
SIGNER_JAR="${MODULE_SIGNER_JAR:-/opt/module-signer/module-signer.jar}"

fail() { echo "sign-module: $*" >&2; exit 1; }

first_existing() {
    for f in "$@"; do
        if [[ -f "$f" ]]; then echo "$f"; return 0; fi
    done
    return 1
}

CHAIN="${SIGNING_CHAIN:-$(first_existing "signing/$NAME.p7b" "$KEY_DIR/$NAME.p7b" || true)}"
if [[ -z "${EXPECTED_CERT_SHA256:-}" ]]; then
    fp_file="$(first_existing "signing/$NAME.sha256" "$KEY_DIR/$NAME.sha256" || true)"
    [[ -n "$fp_file" ]] || fail "no expected certificate fingerprint (signing/$NAME.sha256 or EXPECTED_CERT_SHA256)"
    EXPECTED_CERT_SHA256="$(tr -d '[:space:]' < "$fp_file")"
fi

[[ -f "$SIGNER_JAR" ]] || fail "module signer not found: $SIGNER_JAR"
[[ -f "$KEYSTORE" ]]   || fail "keystore not found: $KEYSTORE (is the key folder mounted?)"
[[ -n "$CHAIN" && -f "$CHAIN" ]] || fail "certificate chain not found (signing/$NAME.p7b or $KEY_DIR/$NAME.p7b)"
[[ -f "$MODULE_IN" ]]  || fail "unsigned module not found: $MODULE_IN (build it first)"

in_real="$(realpath -m "$MODULE_IN")"
out_real="$(realpath -m "$MODULE_OUT")"
[[ "$in_real" != "$out_real" ]] || fail "MODULE_OUT must differ from MODULE_IN"

# The chain must match the fingerprint we will verify against.
chain_fp="$(openssl pkcs7 -inform DER -in "$CHAIN" -print_certs \
    | openssl x509 -noout -fingerprint -sha256 | cut -d= -f2 | tr -d ':' | tr 'A-F' 'a-f')"
want_fp="$(echo "$EXPECTED_CERT_SHA256" | sed -E 's/^[^=]*=//' | tr -d ': ' | tr 'A-F' 'a-f')"
[[ "$chain_fp" == "$want_fp" ]] || fail "chain $CHAIN does not match the expected fingerprint"

if [[ -z "${SIGNING_PASSWORD:-}" ]]; then
    [[ -t 0 ]] || fail "SIGNING_PASSWORD is not set and no terminal is attached to prompt for it"
    read -r -s -p "Signing keystore password: " SIGNING_PASSWORD
    echo
fi
[[ -n "$SIGNING_PASSWORD" ]] || fail "empty keystore password"

tmp_out="$(mktemp --suffix=.modl "$(dirname "$out_real")/.signing.XXXXXX")"
trap 'rm -f "$tmp_out"' EXIT
rm -f "$MODULE_OUT"

# module-signer only accepts passwords as arguments; they are visible to processes inside this
# short-lived container only.
java -jar "$SIGNER_JAR" \
    "--keystore=$KEYSTORE" \
    "--keystore-pwd=$SIGNING_PASSWORD" \
    "--alias=$ALIAS" \
    "--alias-pwd=$SIGNING_PASSWORD" \
    "--chain=$CHAIN" \
    "--module-in=$MODULE_IN" \
    "--module-out=$tmp_out"
unset SIGNING_PASSWORD

java -cp /opt/tools/classes VerifyModuleSignature "$tmp_out" "$EXPECTED_CERT_SHA256" >/dev/null \
    || fail "signed module failed verification; nothing written to $MODULE_OUT"

mv "$tmp_out" "$MODULE_OUT"
trap - EXIT
java -cp /opt/tools/classes VerifyModuleSignature "$MODULE_OUT" "$EXPECTED_CERT_SHA256"
echo "  file sha256:      $(sha256sum "$MODULE_OUT" | cut -d' ' -f1)"
