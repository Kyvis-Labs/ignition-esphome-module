#!/usr/bin/env bash
# Create the self-signed module signing identity in $KEY_DIR (default /keys, a bind mount of the
# private key folder on the host). Run once; refuses to overwrite an existing identity.
#
# The keystore password is read by keytool's own prompt, or from $SIGNING_PASSWORD via
# -storepass:env (never as a command-line value).
#
# Output in $KEY_DIR:
#   lokomoti-signing.p12     PRIVATE  PKCS12 keystore (alias "lokomoti"); never commit or share
#   lokomoti-signing.crt     public   PEM certificate
#   lokomoti-signing.p7b     public   DER PKCS#7 chain used by the module signer
#   lokomoti-signing.sha256  public   certificate SHA-256 fingerprint
set -euo pipefail

KEY_DIR="${KEY_DIR:-/keys}"
NAME="${SIGNING_NAME:-lokomoti-signing}"
ALIAS="${SIGNING_ALIAS:-lokomoti}"
DNAME="${SIGNING_DNAME:-CN=lokomoti}"
VALIDITY_DAYS="${VALIDITY_DAYS:-825}"

p12="$KEY_DIR/$NAME.p12"
crt="$KEY_DIR/$NAME.crt"
p7b="$KEY_DIR/$NAME.p7b"
sha="$KEY_DIR/$NAME.sha256"

if [[ ! -d "$KEY_DIR" ]]; then
    echo "create-signing-identity: key folder $KEY_DIR is not mounted" >&2
    exit 2
fi
for f in "$p12" "$crt" "$p7b" "$sha"; do
    if [[ -e "$f" ]]; then
        echo "create-signing-identity: $f already exists; refusing to overwrite an identity." >&2
        exit 1
    fi
done

umask 077

storepass=()
if [[ -n "${SIGNING_PASSWORD:-}" ]]; then
    export SIGNING_PASSWORD
    storepass=(-storepass:env SIGNING_PASSWORD)
else
    echo "Choose a strong keystore password. You will need it for every signing run."
fi

keytool -genkeypair \
    -alias "$ALIAS" \
    -keystore "$p12" -storetype PKCS12 "${storepass[@]}" \
    -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity "$VALIDITY_DAYS" \
    -dname "$DNAME" -ext KU=digitalSignature -ext EKU=codeSigning

keytool -exportcert -rfc -alias "$ALIAS" \
    -keystore "$p12" -storetype PKCS12 "${storepass[@]}" \
    -file "$crt"

openssl crl2pkcs7 -nocrl -certfile "$crt" -outform DER -out "$p7b"
openssl pkcs7 -inform DER -in "$p7b" -print_certs -noout >/dev/null

openssl x509 -in "$crt" -noout -fingerprint -sha256 | cut -d= -f2 > "$sha"

echo
echo "Created signing identity in $KEY_DIR:"
echo "  PRIVATE  $NAME.p12  (back it up encrypted; never commit or sync it)"
echo "  public   $NAME.crt, $NAME.p7b, $NAME.sha256"
echo
openssl x509 -in "$crt" -noout -subject -enddate
echo "SHA-256 fingerprint: $(cat "$sha")"
