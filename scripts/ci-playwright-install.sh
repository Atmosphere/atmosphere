#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Installs Playwright's browsers and their system packages on a CI runner, in
# the npm project of the current directory.
#
#   ci-playwright-install.sh [--deps-only] [browser...]   (default: chromium)
#
# --deps-only installs only the system packages (the browsers came from the
# actions/cache of ~/.cache/ms-playwright).
#
# Three bounded attempts. Each is cut off after PW_ATTEMPT_TIMEOUT seconds: a
# healthy install takes a minute or two, a stalled apt mirror hangs for hours.
# A cut-off attempt kills npx but not the apt-get it started through sudo; that
# orphan keeps downloading and holds /var/lib/apt/lists/lock, which
# DPkg::Lock::Timeout does not cover, so the next attempt failed at once with
# "Could not get lock". Before every attempt the script therefore waits, up to
# PW_APT_WAIT_SECONDS, until no apt-get, apt or dpkg process is left (the
# orphan, or the runner's own unattended upgrade), and fails if one outlives it.
# ----------------------------------------------------------------------------
set -euo pipefail

ATTEMPTS=3
ATTEMPT_TIMEOUT="${PW_ATTEMPT_TIMEOUT:-300}"
APT_WAIT_SECONDS="${PW_APT_WAIT_SECONDS:-600}"
RETRY_UNIT="${PW_RETRY_UNIT_SECONDS:-10}"
APT_POLL_SECONDS="${PW_APT_POLL_SECONDS:-5}"
SUDO="${PW_SUDO:-sudo}"

deps_only=false
browsers=()
for arg in "$@"; do
  case "$arg" in
    --deps-only) deps_only=true ;;
    -*) echo "unknown option: $arg" >&2; exit 2 ;;
    *) browsers+=("$arg") ;;
  esac
done
if [ "${#browsers[@]}" -eq 0 ]; then
  browsers=(chromium)
fi

if [ "$deps_only" = true ]; then
  cmd=(npx playwright install-deps "${browsers[@]}")
else
  cmd=(npx playwright install --with-deps "${browsers[@]}")
fi

apt_busy() {
  pgrep -x apt-get >/dev/null 2>&1 || pgrep -x apt >/dev/null 2>&1 || pgrep -x dpkg >/dev/null 2>&1
}

wait_for_apt() {
  local waited=0
  while apt_busy; do
    if [ "$waited" -ge "$APT_WAIT_SECONDS" ]; then
      echo "apt is still running after ${APT_WAIT_SECONDS}s; giving up" >&2
      return 1
    fi
    if [ "$waited" -eq 0 ]; then
      echo "waiting for a running apt-get/dpkg to release its locks..." >&2
    fi
    sleep "$APT_POLL_SECONDS"
    waited=$((waited + APT_POLL_SECONDS))
  done
}

# dpkg's own lock waits instead of failing; the list lock is covered by wait_for_apt.
echo 'DPkg::Lock::Timeout "240";' | $SUDO tee /etc/apt/apt.conf.d/99-dpkg-lock-timeout >/dev/null

for attempt in $(seq 1 "$ATTEMPTS"); do
  wait_for_apt
  if timeout --kill-after=10 "$ATTEMPT_TIMEOUT" "${cmd[@]}"; then
    exit 0
  fi
  if [ "$attempt" -eq "$ATTEMPTS" ]; then
    echo "playwright install failed after $ATTEMPTS attempts" >&2
    exit 1
  fi
  echo "playwright install attempt $attempt failed, retrying in $((attempt * RETRY_UNIT))s..." >&2
  sleep "$((attempt * RETRY_UNIT))"
done
