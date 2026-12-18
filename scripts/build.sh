#!/usr/bin/env bash
# Builds the module into esphome-device-build/target/: ESP-Home-device-driver-unsigned.modl,
# plus ESP-Home-device-driver.modl signed with the Kyvis Labs key when it is available.
# SIGNING_DIR moves the key (module-signing.pfx, .crt, .password); without it, unsigned only.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
cd "$here"

keys="${SIGNING_DIR:-$HOME/data/kyvis}"
args=(package -B -q "$@")
if [ -f "$keys/module-signing.pfx" ]; then
  SIGNING_PASSWORD="$(cat "$keys/module-signing.password")"
  export SIGNING_PASSWORD
  args+=("-Dsigning.dir=$keys")
else
  echo "no signing key in $keys: building unsigned only" >&2
fi

mvn "${args[@]}"

target="$here/esphome-device-build/target"
jars=$(unzip -Z1 "$target/ESP-Home-device-driver-unsigned.modl" | grep '\.jar$')
echo "$jars" | grep -q '^esphome-device-gateway-' || { echo "ERROR: esphome-device-gateway jar missing from the module" >&2; exit 1; }
ls -1 "$target"/*.modl
