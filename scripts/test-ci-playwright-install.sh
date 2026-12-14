#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Tests scripts/ci-playwright-install.sh with stub npx, pgrep and sudo: an
# attempt that fails or hangs is retried only once no apt process is left, an
# apt process that never ends fails the install instead of retrying into its
# lock, and the right Playwright command runs.
# ----------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCRIPT="$ROOT/scripts/ci-playwright-install.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

FAILS=0
pass() { echo "  ✅ $1"; }
fail() { echo "  ❌ $1"; FAILS=$((FAILS + 1)); }

mkdir -p "$WORK/bin"
# npx: logs its arguments; fails the attempts listed in $WORK/npx-fail, hangs on those in
# $WORK/npx-hang. A failed attempt leaves apt running for the count in $WORK/orphan, as the
# apt-get a cut-off install started through sudo does.
cat > "$WORK/bin/npx" <<EOF
#!/usr/bin/env bash
n=\$(( \$(cat "$WORK/npx-count" 2>/dev/null || echo 0) + 1 ))
echo "\$n" > "$WORK/npx-count"
echo "npx \$*" >> "$WORK/log"
if grep -qx "\$n" "$WORK/npx-hang" 2>/dev/null; then sleep 30; fi
if grep -qx "\$n" "$WORK/npx-fail" 2>/dev/null; then
  [ -f "$WORK/orphan" ] && cp "$WORK/orphan" "$WORK/apt-busy"
  exit 1
fi
exit 0
EOF
# pgrep: reports apt busy while $WORK/apt-busy holds a positive count, decrementing it per apt-get check.
cat > "$WORK/bin/pgrep" <<EOF
#!/usr/bin/env bash
[ "\$2" = "apt-get" ] || exit 1
busy=\$(cat "$WORK/apt-busy" 2>/dev/null || echo 0)
if [ "\$busy" = "forever" ]; then echo "busy" >> "$WORK/log"; exit 0; fi
if [ "\$busy" -gt 0 ]; then echo \$((busy - 1)) > "$WORK/apt-busy"; echo "busy" >> "$WORK/log"; exit 0; fi
exit 1
EOF
cat > "$WORK/bin/fake-sudo" <<'EOF'
#!/usr/bin/env bash
if [ "$1" = "tee" ]; then cat >/dev/null; else exec "$@"; fi
EOF
chmod +x "$WORK/bin/"*

run() {
  rm -f "$WORK/log" "$WORK/npx-count" "$WORK/npx-fail" "$WORK/npx-hang" "$WORK/apt-busy" "$WORK/orphan"
  "$@"
}

install() {
  PATH="$WORK/bin:$PATH" PW_SUDO="$WORK/bin/fake-sudo" PW_RETRY_UNIT_SECONDS=0 \
    PW_APT_SOURCES_DIR="$WORK/sources" \
    PW_APT_POLL_SECONDS=1 PW_APT_WAIT_SECONDS="${WAIT:-5}" PW_ATTEMPT_TIMEOUT="${ATTEMPT:-20}" \
    "$SCRIPT" "$@" >"$WORK/out" 2>&1
}

echo "ci-playwright-install.sh"

rm -rf "$WORK/sources"; mkdir -p "$WORK/sources"
echo "deb [arch=amd64] https://packages.microsoft.com/ubuntu/24.04/prod noble main" > "$WORK/sources/microsoft-prod.list"
echo "deb http://archive.ubuntu.com/ubuntu noble main" > "$WORK/sources/ubuntu.list"
run true
if install && [ ! -e "$WORK/sources/microsoft-prod.list" ] && [ -f "$WORK/sources/microsoft-prod.list.disabled" ] \
    && [ -f "$WORK/sources/ubuntu.list" ]; then
  pass "the packages.microsoft.com apt source is set aside, the others kept"
else
  fail "apt sources: $(ls "$WORK/sources")"
fi
rm -rf "$WORK/sources"

run true
if install && [ "$(cat "$WORK/log")" = "npx playwright install --with-deps chromium" ]; then
  pass "a healthy install runs once, with its system packages"
else
  fail "a healthy install runs once: $(cat "$WORK/log" 2>/dev/null)"
fi

run true
if install --deps-only chromium chromium-headless-shell \
    && [ "$(cat "$WORK/log")" = "npx playwright install-deps chromium chromium-headless-shell" ]; then
  pass "--deps-only installs only the system packages of the named browsers"
else
  fail "--deps-only: $(cat "$WORK/log" 2>/dev/null)"
fi

run true
echo 1 > "$WORK/npx-fail"
echo 2 > "$WORK/orphan"
if install && [ "$(tr '\n' '|' < "$WORK/log")" = "npx playwright install --with-deps chromium|busy|busy|npx playwright install --with-deps chromium|" ]; then
  pass "a retry starts only after the apt-get the failed attempt left has ended"
else
  fail "retry waits for apt: $(tr '\n' '|' < "$WORK/log" 2>/dev/null)"
fi

run true
echo forever > "$WORK/apt-busy"
if WAIT=2 install; then
  fail "an apt process that never ends must fail the install"
elif grep -q "still running" "$WORK/out" && ! grep -q '^npx' "$WORK/log"; then
  pass "an apt process that outlives the wait fails the install without retrying into its lock"
else
  fail "apt never ends: $(cat "$WORK/out")"
fi

run true
printf '%s\n' 1 2 3 > "$WORK/npx-fail"
if install; then
  fail "three failed attempts must fail the install"
elif [ "$(cat "$WORK/npx-count")" = "3" ] && grep -q "failed after 3 attempts" "$WORK/out"; then
  pass "three failed attempts fail the install"
else
  fail "three failures: count=$(cat "$WORK/npx-count" 2>/dev/null) $(cat "$WORK/out")"
fi

run true
echo 1 > "$WORK/npx-hang"
start=$SECONDS
if ATTEMPT=2 install && [ "$(cat "$WORK/npx-count")" = "2" ] && [ $((SECONDS - start)) -lt 20 ]; then
  pass "a hung attempt is cut off and retried"
else
  fail "hung attempt: count=$(cat "$WORK/npx-count" 2>/dev/null) after $((SECONDS - start))s"
fi

if [ "$FAILS" -gt 0 ]; then
  echo "$FAILS case(s) failed"
  exit 1
fi
echo "all cases passed"
