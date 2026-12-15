#!/usr/bin/env bash
# Copyright 2008-2026 Async-IO.org
#
# Licensed under the Apache License, Version 2.0 (the "License"); you may not
# use this file except in compliance with the License. You may obtain a copy of
# the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
# WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
# License for the specific language governing permissions and limitations under
# the License.
#
# ---------------------------------------------------------------------------
# Proves how scripts/validate-blog-claims.sh --artifacts-only reads Maven
# Central's answers. The release job once failed a claim as "artifact not on
# Maven Central (HTTP 429)" while the pom was published: a throttle is not an
# answer. A stub curl on PATH replays a scripted sequence of HTTP codes (with
# an optional Retry-After) and a stub sleep records each wait, so nothing
# touches the network or really waits.
#
#   429, 429, 200          -> PASS, exit 0
#   429 forever            -> INCONCLUSIVE, exit 3, every attempt used
#   Retry-After: 7         -> the wait is 7 s; a huge Retry-After is capped,
#                             an absurd one ignored, 0 still waits CENTRAL_DELAY
#   503 / no answer, 200   -> retried, PASS
#   404 forever            -> FAIL, exit 1 (the gate still bites)
#   404, 200               -> PASS (publish-propagation lag)
#   one 404 + one 429      -> FAIL wins, exit 1
#
# Usage: scripts/test-validate-blog-claims.sh
#   VALIDATE_BLOG_CLAIMS=/path/to/validate-blog-claims.sh overrides the script
#   under test (to show these cases fail on an older copy).
# ---------------------------------------------------------------------------
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCRIPT="${VALIDATE_BLOG_CLAIMS:-$ROOT/scripts/validate-blog-claims.sh}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

failures=0
pass() { echo "  PASS  $1"; }
fail() { echo "  FAIL  $1"; failures=$((failures + 1)); }

mkdir -p "$WORK/bin"

# Stub curl: answers each call with the next line of $STUB_DIR/<artifactId>.seq
# ("<code>" or "<code> <retry-after>"; the last line repeats), writes the
# response headers to the -D file, and logs one line per call.
cat > "$WORK/bin/curl" <<'STUB'
#!/usr/bin/env bash
headers="" url=""
while [ $# -gt 0 ]; do
  case "$1" in
    -D) headers="$2"; shift ;;
    -o|-w|--max-time) shift ;;
    -*) ;;
    *) url="$1" ;;
  esac
  shift
done
artifact="$(basename "$(dirname "$(dirname "$url")")")"
seq="$STUB_DIR/$artifact.seq"
count="$STUB_DIR/$artifact.count"
n=$(( $(cat "$count" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$count"
echo "$artifact" >> "$STUB_DIR/curl.log"
line="$(sed -n "${n}p" "$seq")"
[ -n "$line" ] || line="$(tail -n 1 "$seq")"
code="${line%% *}"
retry_after=""
[ "$code" != "$line" ] && retry_after="${line#* }"
if [ "$code" = "000" ]; then
  printf '000'
  exit 28
fi
if [ -n "$headers" ]; then
  printf 'HTTP/1.1 %s\r\n' "$code" > "$headers"
  [ -n "$retry_after" ] && printf 'Retry-After: %s\r\n' "$retry_after" >> "$headers"
  printf '\r\n' >> "$headers"
fi
printf '%s' "$code"
STUB

cat > "$WORK/bin/sleep" <<'STUB'
#!/usr/bin/env bash
echo "$1" >> "$STUB_DIR/sleep.log"
STUB
chmod +x "$WORK/bin/curl" "$WORK/bin/sleep"

# run_case <name> <artifactId=sequence>... ; sequences use ',' between answers.
# Sets RC, OUT, CURLS (calls per artifact, total) and SLEEPS (space-separated).
run_case() {
  local name="$1"; shift
  export STUB_DIR="$WORK/$name"
  mkdir -p "$STUB_DIR"
  local manifest="$STUB_DIR/claims.json" spec artifact gavs=""
  for spec in "$@"; do
    artifact="${spec%%=*}"
    printf '%s\n' "${spec#*=}" | tr ',' '\n' > "$STUB_DIR/$artifact.seq"
    gavs="${gavs:+$gavs, }\"org.example:$artifact\""
  done
  printf '{"claims": [{"id": "%s", "claim": "the %s artifacts are on Central", "artifacts": [%s]}]}\n' \
    "$name" "$name" "$gavs" > "$manifest"
  OUT="$(cd "$ROOT" && PATH="$WORK/bin:$PATH" CENTRAL_ATTEMPTS=4 CENTRAL_DELAY=5 CENTRAL_MAX_DELAY=60 \
    "$SCRIPT" --manifest "$manifest" --artifacts-only 9.9.9 2>&1)"
  RC=$?
  CURLS="$(wc -l < "$STUB_DIR/curl.log" 2>/dev/null | tr -d ' ')"
  SLEEPS="$(tr '\n' ' ' < "$STUB_DIR/sleep.log" 2>/dev/null | sed 's/ $//')"
}

expect() { # <description> <shell condition, evaluated against RC/OUT/CURLS/SLEEPS>
  if eval "$2"; then pass "$1"; else fail "$1"; echo "$OUT" | sed 's/^/        | /'; fi
}
has() { printf '%s\n' "$OUT" | grep -qE -- "$1"; } # an output line matches the ERE

run_case throttled-then-ok "a=429,429,200"
expect "429, 429, 200 passes (exit $RC)" '[ "$RC" -eq 0 ] && has "^\[PASS\] throttled-then-ok"'

run_case throttled-forever "a=429"
expect "429 forever exits 3, not 0 or 1 (exit $RC)" '[ "$RC" -eq 3 ]'
expect "429 forever reports the claim INCONCLUSIVE" \
  'has "^\[INCONCLUSIVE\] throttled-forever" && has "^RESULT: INCONCLUSIVE"'
expect "429 forever never says the artifact is missing" \
  '! has "not on Maven Central" && ! has "^\[FAIL\]"'
expect "429 forever uses every attempt (4 curls, got $CURLS)" '[ "$CURLS" = "4" ]'
expect "429 with no Retry-After backs off 5 10 20 (got '$SLEEPS')" '[ "$SLEEPS" = "5 10 20" ]'

run_case retry-after "a=429 7,429 7,200"
expect "Retry-After: 7 is honoured (waits '$SLEEPS', exit $RC)" '[ "$RC" -eq 0 ] && [ "$SLEEPS" = "7 7" ]'

run_case retry-after-capped "a=503 3600,503 99999999999999999999,200"
expect "a Retry-After over CENTRAL_MAX_DELAY is capped at 60, an absurd one ignored (waits '$SLEEPS', exit $RC)" \
  '[ "$RC" -eq 0 ] && [ "$SLEEPS" = "60 5" ]'

run_case retry-after-zero "a=429 0,200"
expect "Retry-After: 0 still waits CENTRAL_DELAY (waits '$SLEEPS', exit $RC)" '[ "$RC" -eq 0 ] && [ "$SLEEPS" = "5" ]'

run_case unreachable-then-ok "a=000,502,200"
expect "no answer then 502 then 200 passes (exit $RC, $CURLS curls)" '[ "$RC" -eq 0 ] && [ "$CURLS" = "3" ]'

run_case missing "a=404"
expect "404 forever exits 1 (exit $RC)" '[ "$RC" -eq 1 ]'
expect "404 forever reports the artifact not on Maven Central (HTTP 404)" \
  'has "^\[FAIL\] missing" && has "not on Maven Central \(HTTP 404\)"'
expect "404 retries at the fixed CENTRAL_DELAY (waits '$SLEEPS')" '[ "$SLEEPS" = "5 5 5" ]'

run_case propagating "a=404,200"
expect "404 then 200 passes (exit $RC)" '[ "$RC" -eq 0 ]'

run_case mixed "a=404" "b=429"
expect "a missing artifact beside a throttled one fails with exit 1 (exit $RC)" \
  '[ "$RC" -eq 1 ] && has "^\[FAIL\] mixed" && has "INCONCLUSIVE .*org.example:b"'

if [ "$failures" -ne 0 ]; then
  echo "test-validate-blog-claims: $failures failure(s)"
  exit 1
fi
echo "test-validate-blog-claims: all checks passed"
