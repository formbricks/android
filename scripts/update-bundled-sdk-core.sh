#!/usr/bin/env bash
# The bundled SDK Core: the copy that ships inside the SDK and runs whenever no downloaded copy can
# (spec section 5). It lives in android/src/main/assets/formbricks/sdk-core as mobile.umd.cjs, next to
# mobile-build.json: the {version, sha256} it was published with, and the formbricks/formbricks commit
# whose packages/sdk-core/mobile-build.json records the same two, so a reviewer can find its source.
#
#   scripts/update-bundled-sdk-core.sh --commit <sha> [manifest-url]
#     Reads a server's manifest (Formbricks Cloud's by default), downloads the copy it names for this
#     shell's protocol and checks its SHA-256. Then checks that formbricks/formbricks at <sha> (40
#     hex, pushed) records the same version and sha256, and writes the file and its
#     {version, sha256, commit}. Nothing is written unless every check passes. Commit both files
#     together.
#
#   scripts/update-bundled-sdk-core.sh --check
#     Fails unless the committed file matches its recorded sha256 and the recorded commit records the
#     same version and sha256 on GitHub. CI runs it through the script's tests, in the unit-tests job.
#
# Env: BUNDLED_DIR (default: the SDK's sdk-core assets folder), PROTOCOL (default 1, this shell's
#      protocol), CURL (default curl; tests swap in a fake server).
# Tests: scripts/tests/update-bundled-sdk-core-test.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
bundled_dir="${BUNDLED_DIR:-$here/../android/src/main/assets/formbricks/sdk-core}"
protocol="${PROTOCOL:-1}"
curl_cmd="${CURL:-curl}"
cloud_manifest="https://app.formbricks.com/js/sdk/mobile.json"

die() {
  echo "error: $*" >&2
  exit 1
}

# shasum on macOS, sha256sum on the Linux runners.
sha256_of() {
  if command -v sha256sum >/dev/null; then
    sha256sum "$1" | cut -d' ' -f1
  else
    shasum -a 256 "$1" | cut -d' ' -f1
  fi
}

# scheme://host[:port] of a URL, lower-cased.
origin_of() {
  sed -E 's#^([a-zA-Z][a-zA-Z0-9+.-]*://[^/?#]+).*#\1#' <<<"$1" | tr '[:upper:]' '[:lower:]'
}

# $2 resolved against the manifest URL $1, as the SDK's Loader resolves it.
resolve() {
  local base="${1%%[?#]*}" ref="$2"
  case "$ref" in
    *://*) echo "$ref" ;;
    //*) echo "${base%%://*}:$ref" ;;
    /*) echo "$(origin_of "$base")$ref" ;;
    *) echo "${base%/*}/$ref" ;;
  esac
}

# formbricks/formbricks' record of the SDK Core build at commit $1.
source_url() {
  echo "https://raw.githubusercontent.com/formbricks/formbricks/$1/packages/sdk-core/mobile-build.json"
}

# Fails unless commit $1 is 40 lower-case hex and records version $2 and sha256 $3.
check_source() {
  local commit="$1" version="$2" sha256="$3" work recorded
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || die "the source commit must be 40 lower-case hex: '$commit'"
  work="$(mktemp -d)"
  fetch "$(source_url "$commit")" "$work/source.json" || {
    rm -rf -- "$work"
    die "could not read packages/sdk-core/mobile-build.json at formbricks/formbricks $commit"
  }
  recorded="$(jq -r '"\(.version) \(.sha256)"' "$work/source.json" 2>/dev/null || true)"
  rm -rf -- "$work"
  [[ "$recorded" == "$version $sha256" ]] ||
    die "formbricks/formbricks $commit records SDK Core '$recorded', not '$version $sha256'"
}

fetch() {
  "$curl_cmd" --fail --silent --show-error --location --proto '=https' --max-time 60 --output "$2" "$1"
}

check() {
  local recorded actual version
  recorded="$(jq -er '.sha256' "$bundled_dir/mobile-build.json")"
  version="$(jq -er '.version' "$bundled_dir/mobile-build.json")"
  actual="$(sha256_of "$bundled_dir/mobile.umd.cjs")"
  if [[ "$recorded" != "$actual" ]]; then
    die "the bundled SDK Core does not match mobile-build.json: recorded $recorded, file is $actual." \
      "Run scripts/update-bundled-sdk-core.sh and commit both files."
  fi
  check_source "$(jq -r '.commit // empty' "$bundled_dir/mobile-build.json")" "$version" "$recorded"
  echo "The bundled SDK Core $version matches its recorded sha256 and source commit."
}

update() {
  local commit="$1" manifest_url="$2" work copy version sha256 url file_url actual
  [[ -n "$commit" ]] || die "pass --commit <the formbricks/formbricks commit this copy was built from>"
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || die "the source commit must be 40 lower-case hex: '$commit'"
  [[ "$manifest_url" == https://* ]] || die "the manifest URL must be https: $manifest_url"
  work="$(mktemp -d)"
  # shellcheck disable=SC2064 # expand now: the trap runs after this function returns.
  trap "rm -rf -- '$work'" EXIT

  fetch "$manifest_url" "$work/manifest.json" || die "could not read the manifest at $manifest_url"
  copy="$(jq -ec --argjson protocol "$protocol" \
    '[.copies[]? | select(.protocol == $protocol)][0] // empty' "$work/manifest.json")" \
    || die "the manifest names no copy for protocol $protocol"
  version="$(jq -er '.version' <<<"$copy")"
  sha256="$(jq -er '.sha256' <<<"$copy" | tr '[:upper:]' '[:lower:]')"
  url="$(jq -er '.url' <<<"$copy")"
  [[ "$sha256" =~ ^[0-9a-f]{64}$ ]] || die "the manifest's sha256 is not a SHA-256: $sha256"

  file_url="$(resolve "$manifest_url" "$url")"
  [[ "$(origin_of "$file_url")" == "$(origin_of "$manifest_url")" ]] \
    || die "refused $file_url: the file must be on the manifest's origin"

  fetch "$file_url" "$work/mobile.umd.cjs" || die "could not download $file_url"
  actual="$(sha256_of "$work/mobile.umd.cjs")"
  [[ "$actual" == "$sha256" ]] \
    || die "SDK Core $version failed the hash check: the manifest says $sha256, the download is $actual"

  check_source "$commit" "$version" "$sha256"

  jq -n --arg version "$version" --arg sha256 "$sha256" --arg commit "$commit" \
    '{version: $version, sha256: $sha256, commit: $commit}' >"$work/mobile-build.json"
  mkdir -p "$bundled_dir"
  cp "$work/mobile.umd.cjs" "$work/mobile-build.json" "$bundled_dir/"
  echo "Bundled SDK Core $version ($sha256) from $file_url"
}

case "${1:-}" in
  --check) check ;;
  -h | --help) sed -n '2,20p' "$0" ;;
  --commit) update "${2:-}" "${3:-$cloud_manifest}" ;;
  *) update "" "${1:-$cloud_manifest}" ;;
esac
