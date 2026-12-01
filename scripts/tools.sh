#!/usr/bin/env bash
# Run this repository's tooling in the shared Docker image (Linux/macOS twin of scripts/tools.ps1).
#
# Usage: scripts/tools.sh <command> [args]
#   image | test [args] | build [args] | shell | lint | create-identity | sign | verify [file] | tamper-test [file]
#
# The private key folder defaults to ~/.ignition-signing (override with IGNITION_SIGNING_DIR). It is
# only mounted for create-identity and sign, which run with no network, and must not be inside the
# repository or a synced folder.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
image="lokomoti/esphome-tools:local"
m2_volume="lokomoti-esphome-tools-m2"
key_dir="${IGNITION_SIGNING_DIR:-$HOME/.ignition-signing}"

cmd="${1:-test}"
shift || true

build_image() { docker build -t "$image" "$repo/tools"; }

ensure_image() {
    docker image inspect "$image" >/dev/null 2>&1 || { echo "Tooling image $image not found; building it first."; build_image; }
}

assert_safe_key_dir() {
    local abs
    abs="$(cd "$(dirname "$key_dir")" 2>/dev/null && pwd)/$(basename "$key_dir")" || abs="$key_dir"
    case "$abs" in
        *OneDrive*|*Dropbox*|*"Google Drive"*|*iCloud*) echo "Key folder $abs looks like a synced folder; refusing." >&2; exit 1 ;;
        "$repo"|"$repo"/*) echo "Key folder $abs is inside the repository; refusing." >&2; exit 1 ;;
    esac
}

run_tools() {
    # run_tools <interactive:0|1> <network:0|1> [docker args...] -- <command...>
    local interactive="$1" network="$2"; shift 2
    local args=(run --rm -v "$repo:/work" -w /work)
    if [[ "$interactive" == 1 ]]; then
        if [[ -t 0 && -t 1 ]]; then args+=(-it); else args+=(-i); fi
    fi
    [[ "$network" == 1 ]] || args+=(--network none)
    [[ -z "${SIGNING_PASSWORD:-}" ]] || args+=(-e SIGNING_PASSWORD)
    while [[ $# -gt 0 && "$1" != "--" ]]; do args+=("$1"); shift; done
    shift
    ensure_image
    docker "${args[@]}" "$image" "$@"
}

case "$cmd" in
    image) build_image ;;
    test)  run_tools 0 1 -v "$m2_volume:/root/.m2" -- mvn -B -ntp test "$@" ;;
    build) run_tools 0 1 -v "$m2_volume:/root/.m2" -- mvn -B -ntp package "$@" ;;
    shell) run_tools 1 1 -v "$m2_volume:/root/.m2" -- bash ;;
    lint)  run_tools 0 0 -- bash -c 'actionlint && shellcheck tools/bin/*.sh scripts/*.sh && echo "lint: ok"' ;;
    create-identity)
        assert_safe_key_dir
        mkdir -p "$key_dir"; chmod 700 "$key_dir"
        run_tools 1 0 -v "$key_dir:/keys" -- create-signing-identity.sh ;;
    sign)
        assert_safe_key_dir
        [[ -f "$key_dir/lokomoti-signing.p12" ]] || { echo "No keystore at $key_dir/lokomoti-signing.p12; run create-identity first." >&2; exit 1; }
        run_tools 1 0 -v "$key_dir:/keys:ro" -- sign-module.sh ;;
    verify)      run_tools 0 0 -- verify-module.sh "$@" ;;
    tamper-test) run_tools 0 0 -- tamper-test.sh "$@" ;;
    *) echo "unknown command: $cmd" >&2; exit 2 ;;
esac
