#!/usr/bin/env bash
# Tests for scripts/update-bundled-sdk-core.sh. `curl` is replaced by a fake server that answers
# from files, so no network is needed, except for the first case: it checks the real committed
# bundled copy against its source commit on GitHub.
# Run: scripts/tests/update-bundled-sdk-core-test.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../update-bundled-sdk-core.sh"
failures=0
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

check() {
  local name="$1" expected="$2" actual="$3"
  if [[ "$expected" == "$actual" ]]; then
    echo "ok - $name"
  else
    echo "not ok - $name: expected '$expected', got '$actual'"
    failures=$((failures + 1))
  fi
}

# The fake server: $work/server/routes has "<url> <file>" lines; every URL asked for is logged.
mkdir -p "$work/server"
cat >"$work/curl" <<EOF
#!/usr/bin/env bash
out=""; url=""
while (( \$# )); do
  case "\$1" in
    --output) out="\$2"; shift 2 ;;
    --proto | --max-time) shift 2 ;;
    -*) shift ;;
    *) url="\$1"; shift ;;
  esac
done
echo "\$url" >>"$work/server/requests"
file="\$(awk -v url="\$url" '\$1 == url { print \$2 }' "$work/server/routes")"
[[ -n "\$file" ]] || exit 22
cp "\$file" "\$out"
EOF
chmod +x "$work/curl"

sha256_of() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# Serves a manifest at $1 naming the file $2 under the url $3, with the sha256 $4 (the file's own by
# default), and the file at $5 (the url resolved by hand). Clears the request log and the output.
serve() {
  local manifest_url="$1" file="$2" url="$3" sha256="${4:-$(sha256_of "$2")}" file_url="$5"
  jq -n --arg url "$url" --arg sha256 "$sha256" \
    '{copies: [{protocol: 2, version: "2.0.0", sha256: "0000", url: "x"}, {protocol: 1, version: "1.3.0", sha256: $sha256, url: $url}]}' \
    >"$work/server/manifest.json"
  printf '%s %s\n%s %s\n' "$manifest_url" "$work/server/manifest.json" "$file_url" "$file" >"$work/server/routes"
  : >"$work/server/requests"
  rm -rf "$work/out"
}

run() {
  BUNDLED_DIR="$work/out" CURL="$work/curl" "$script" "$@" >/dev/null 2>&1 && echo pass || echo fail
}

# Updates with the source commit $commit, which publish() serves.
update() { run --commit "$commit" "$@"; }

check_dir() {
  BUNDLED_DIR="$1" CURL="$work/curl" "$script" --check >/dev/null 2>&1 && echo pass || echo fail
}

# Serves formbricks/formbricks' packages/sdk-core/mobile-build.json at commit $1 as {version: $2, sha256: $3}.
publish() {
  jq -n --arg version "$2" --arg sha256 "$3" '{version: $version, sha256: $sha256}' >"$work/server/source-$1.json"
  printf '%s %s\n' "https://raw.githubusercontent.com/formbricks/formbricks/$1/packages/sdk-core/mobile-build.json" \
    "$work/server/source-$1.json" >>"$work/server/routes"
}

printf 'var formbricksSdkCore = { createSdkCore: function () {} };\n' >"$work/server/core.cjs"
core_sha="$(sha256_of "$work/server/core.cjs")"
manifest="https://app.formbricks.test/js/sdk/mobile.json"
file_url="https://app.formbricks.test/js/sdk/mobile.umd.cjs?v=${core_sha:0:12}"
commit="$(printf 'c%.0s' {1..40})"
other_commit="$(printf 'd%.0s' {1..40})"
source_url="https://raw.githubusercontent.com/formbricks/formbricks/$commit/packages/sdk-core/mobile-build.json"

# --check

# The real committed copy, checked against its real source commit on GitHub (needs the network).
check "the committed bundled copy matches its recorded hash and source commit" pass \
  "$("$script" --check >/dev/null 2>&1 && echo pass || echo fail)"

mkdir -p "$work/tampered"
cp "$here/../../android/src/main/assets/formbricks/sdk-core/"* "$work/tampered/"
printf '// edited by hand\n' >>"$work/tampered/mobile.umd.cjs"
check "--check fails on a file that no longer matches" fail \
  "$(BUNDLED_DIR="$work/tampered" "$script" --check >/dev/null 2>&1 && echo pass || echo fail)"

# Updating

serve "$manifest" "$work/server/core.cjs" "mobile.umd.cjs?v=${core_sha:0:12}" "" "$file_url"
publish "$commit" 1.3.0 "$core_sha"
check "downloads the copy for protocol 1" pass "$(update "$manifest")"
check "resolves the relative url against the manifest, then reads the source commit" \
  "$manifest $file_url $source_url" "$(paste -sd' ' "$work/server/requests")"
check "writes the file as served" "$core_sha" "$(sha256_of "$work/out/mobile.umd.cjs")"
check "records its version, sha256 and source commit" "1.3.0 $core_sha $commit" \
  "$(jq -r '"\(.version) \(.sha256) \(.commit)"' "$work/out/mobile-build.json")"
check "the written copy passes --check" pass "$(check_dir "$work/out")"

# --check on the source commit
mkdir -p "$work/no-commit" "$work/bad-commit" "$work/other-commit"
for dir in no-commit bad-commit other-commit; do cp "$work/out/mobile.umd.cjs" "$work/$dir/"; done
jq 'del(.commit)' "$work/out/mobile-build.json" >"$work/no-commit/mobile-build.json"
jq '.commit = "CCCC"' "$work/out/mobile-build.json" >"$work/bad-commit/mobile-build.json"
jq --arg c "$other_commit" '.commit = $c' "$work/out/mobile-build.json" >"$work/other-commit/mobile-build.json"
publish "$other_commit" 1.3.0 "$(printf 'b%.0s' {1..64})"
check "--check fails without a source commit" fail "$(check_dir "$work/no-commit")"
check "--check fails on a malformed source commit" fail "$(check_dir "$work/bad-commit")"
check "--check fails when the source commit recorded another sha256" fail "$(check_dir "$work/other-commit")"

# Updating: the source commit
serve "$manifest" "$work/server/core.cjs" "mobile.umd.cjs?v=${core_sha:0:12}" "" "$file_url"
check "refuses an update without --commit" fail "$(run "$manifest")"
check "a missing --commit fetches nothing" "" "$(paste -sd' ' "$work/server/requests")"
check "refuses a malformed --commit" fail "$(run --commit abc "$manifest")"

publish "$commit" 1.3.0 "$(printf 'b%.0s' {1..64})"
check "refuses a source commit that recorded another sha256" fail "$(update "$manifest")"
check "a source mismatch writes nothing" no "$([[ -e "$work/out" ]] && echo yes || echo no)"

serve "$manifest" "$work/server/core.cjs" "mobile.umd.cjs?v=${core_sha:0:12}" "" "$file_url"
publish "$commit" 9.9.9 "$core_sha"
check "refuses a source commit that recorded another version" fail "$(update "$manifest")"

serve "$manifest" "$work/server/core.cjs" "mobile.umd.cjs?v=${core_sha:0:12}" "" "$file_url"
check "refuses a source commit whose file can't be read" fail "$(update "$manifest")"

# Updating: the manifest and the file
serve "$manifest" "$work/server/core.cjs" "/js/sdk/core.cjs" "" "https://app.formbricks.test/js/sdk/core.cjs"
publish "$commit" 1.3.0 "$core_sha"
check "resolves a root-relative url" pass "$(update "$manifest")"

serve "$manifest" "$work/server/core.cjs" "mobile.umd.cjs?v=${core_sha:0:12}" "$(printf 'a%.0s' {1..64})" "$file_url"
check "a hash mismatch fails" fail "$(update "$manifest")"
check "a hash mismatch writes nothing" no "$([[ -e "$work/out" ]] && echo yes || echo no)"

for other in "https://cdn.test/mobile.umd.cjs" "//cdn.test/mobile.umd.cjs" "http://app.formbricks.test/mobile.umd.cjs"; do
  serve "$manifest" "$work/server/core.cjs" "$other" "" "$other"
  check "refuses a file on another origin: $other" fail "$(update "$manifest")"
  check "never fetches it: $other" "$manifest" "$(paste -sd' ' "$work/server/requests")"
done

serve "$manifest" "$work/server/core.cjs" "x" "" "$file_url"
check "fails when the file is missing" fail "$(update "$manifest")"
check "refuses an http manifest" fail "$(update "http://app.formbricks.test/js/sdk/mobile.json")"
check "fails when the manifest is missing" fail "$(update "https://app.formbricks.test/other.json")"
check "fails when no copy has the protocol" fail "$(PROTOCOL=3 update "$manifest")"

exit "$failures"
