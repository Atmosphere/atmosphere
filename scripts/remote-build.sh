#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# The reactor build a cloud session runs in place of scripts/pre-push-validate.sh's
# Tier 2 build (the remote-work skill; see scripts/remote-build-verdict.sh).
#
#   scripts/remote-build.sh full
#   scripts/remote-build.sh incremental <comma-separated -pl list>
#
# It runs the exact Maven command pre-push-validate.sh would run for that mode,
# preceded by an install without tests or checks. A fresh sandbox has no
# Atmosphere artifact in ~/.m2, and a Quarkus *-deployment module's tests resolve
# their own extension jar from ~/.m2, so a single tested pass fails there; CI
# primes the same way (install -DskipTests, then the tests). The second pass is
# the one that counts: it runs every test and every check pre-push would.
#
# Keep the commands in step with run_full and run_incremental_scoped in
# scripts/pre-push-validate.sh.
# ----------------------------------------------------------------------------
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

TEST_GROUPS='-Dgroups=!flaky'

# The Maven wrapper downloads its distribution with wget through the sandbox's
# egress proxy, and that fetch has failed in a sandbox restored from a cached
# setup. The cloud image ships Maven on the PATH: use it when the wrapper
# cannot start, and say so in the log.
MVN=./mvnw
if ! ./mvnw -q -v >/dev/null 2>&1; then
    if command -v mvn >/dev/null 2>&1; then
        MVN=mvn
        echo "The Maven wrapper could not start; using $(command -v mvn): $(mvn -v 2>/dev/null | head -1)"
    else
        echo "The Maven wrapper could not start and no mvn is on the PATH." >&2
        exit 1
    fi
fi

case "${1:-}" in
    full)
        echo "Priming: $MVN -B -ntp -q install -Pfastinstall"
        "$MVN" -B -ntp -q install -Pfastinstall
        echo "Running: $MVN install -B -ntp $TEST_GROUPS"
        "$MVN" install -B -ntp "$TEST_GROUPS"
        ;;
    incremental)
        pl="${2:?usage: remote-build.sh incremental <-pl list>}"
        echo "Priming: $MVN -B -ntp -q install -Pfastinstall -pl $pl -am"
        "$MVN" -B -ntp -q install -Pfastinstall -pl "$pl" -am
        echo "Running: $MVN install -B -ntp -pl $pl -am $TEST_GROUPS"
        "$MVN" install -B -ntp -pl "$pl" -am "$TEST_GROUPS"
        ;;
    *)
        sed -n '6,7p' "$0" | sed 's/^# \{0,1\}//'
        exit 2
        ;;
esac
