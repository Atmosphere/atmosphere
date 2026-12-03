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

case "${1:-}" in
    full)
        echo "Priming: ./mvnw -B -ntp -q install -Pfastinstall"
        ./mvnw -B -ntp -q install -Pfastinstall
        echo "Running: ./mvnw install -B -ntp $TEST_GROUPS"
        ./mvnw install -B -ntp "$TEST_GROUPS"
        ;;
    incremental)
        pl="${2:?usage: remote-build.sh incremental <-pl list>}"
        echo "Priming: ./mvnw -B -ntp -q install -Pfastinstall -pl $pl -am"
        ./mvnw -B -ntp -q install -Pfastinstall -pl "$pl" -am
        echo "Running: ./mvnw install -B -ntp -pl $pl -am $TEST_GROUPS"
        ./mvnw install -B -ntp -pl "$pl" -am "$TEST_GROUPS"
        ;;
    *)
        sed -n '6,7p' "$0" | sed 's/^# \{0,1\}//'
        exit 2
        ;;
esac
