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
# The build outlives the command that starts it. A cloud session's tool stops a
# command after a time limit, and a full reactor with every test takes longer,
# so the build runs detached (its own session, its own log and exit-code file
# under /tmp). Running the same command again on the same change attaches to
# that build, or replays its result once it has finished, instead of starting
# over: a session told to re-run a command that timed out gets the one build.
#
# Keep the commands in step with run_full and run_incremental_scoped in
# scripts/pre-push-validate.sh.
# ----------------------------------------------------------------------------
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

TEST_GROUPS='-Dgroups=!flaky'

case "${1:-}" in
    full) ;;
    incremental) [ -n "${2:-}" ] || { echo "usage: remote-build.sh incremental <-pl list>" >&2; exit 2; } ;;
    __build) ;;
    *)
        sed -n '6,7p' "$0" | sed 's/^# \{0,1\}//'
        exit 2
        ;;
esac

# The build itself, run detached by the launcher below.
if [ "$1" = "__build" ]; then
    shift
    # The Maven wrapper downloads its distribution with wget through the sandbox's
    # egress proxy, and that fetch has failed in a sandbox restored from a cached
    # setup. The cloud image ships Maven on the PATH: use it when the wrapper
    # cannot start, and say so in the log.
    MVN="${REMOTE_BUILD_MVN:-./mvnw}"
    if [ "$MVN" = ./mvnw ] && ! ./mvnw -q -v >/dev/null 2>&1; then
        if command -v mvn >/dev/null 2>&1; then
            MVN=mvn
            echo "The Maven wrapper could not start; using $(command -v mvn): $(mvn -v 2>/dev/null | head -1)"
        else
            echo "The Maven wrapper could not start and no mvn is on the PATH." >&2
            exit 1
        fi
    fi
    case "$1" in
        full)
            echo "Priming: $MVN -B -ntp -q install -Pfastinstall"
            "$MVN" -B -ntp -q install -Pfastinstall
            echo "Running: $MVN install -B -ntp $TEST_GROUPS"
            "$MVN" install -B -ntp "$TEST_GROUPS"
            ;;
        incremental)
            echo "Priming: $MVN -B -ntp -q install -Pfastinstall -pl $2 -am"
            "$MVN" -B -ntp -q install -Pfastinstall -pl "$2" -am
            echo "Running: $MVN install -B -ntp -pl $2 -am $TEST_GROUPS"
            "$MVN" install -B -ntp -pl "$2" -am "$TEST_GROUPS"
            ;;
    esac
    exit 0
fi

# One build per command and per change: the key covers the arguments and the
# working state as a tree (tracked edits and the untracked files a patch
# created), written through a throwaway index so the real one is untouched.
sha1() { if command -v sha1sum >/dev/null 2>&1; then sha1sum | cut -c1-16; else shasum | cut -c1-16; fi; }
IDX=$(mktemp); rm -f "$IDX"
GIT_INDEX_FILE="$IDX" git read-tree HEAD
GIT_INDEX_FILE="$IDX" git add -A
TREE=$(GIT_INDEX_FILE="$IDX" git write-tree)
rm -f "$IDX"
KEY=$( { printf '%s\n' "$*"; echo "$TREE"; } | sha1 )
STATE="${REMOTE_BUILD_STATE_DIR:-/tmp}/remote-build-$KEY"

if [ -f "$STATE.exit" ]; then
    echo "This build already finished; its output follows."
    cat "$STATE.log"
    exit "$(cat "$STATE.exit")"
fi

if [ -f "$STATE.pid" ] && kill -0 "$(cat "$STATE.pid")" 2>/dev/null; then
    echo "Attaching to the build already running (pid $(cat "$STATE.pid"))."
else
    rm -f "$STATE.log" "$STATE.exit"
    # setsid puts the build in its own session, out of reach of whatever stops
    # this command; the exit code is written when the build ends.
    DETACH=(nohup)
    command -v setsid >/dev/null 2>&1 && DETACH=(setsid nohup)
    "${DETACH[@]}" bash -c '"$0" __build "$@" > "'"$STATE"'.log" 2>&1; echo $? > "'"$STATE"'.exit"' \
        "$0" "$@" < /dev/null > /dev/null 2>&1 &
    echo $! > "$STATE.pid"
    echo "Build started detached (pid $(cat "$STATE.pid")); log: $STATE.log"
fi

# Follow the log until the build ends, then exit with its code.
touch "$STATE.log"
tail -n +1 -F "$STATE.log" &
TAIL=$!
# A cloud session moves a command still running after 10 minutes to the
# background and kills it, build and all, 30 minutes later, so a full build
# (about 55 minutes) could never end inside one command. Waiting stops short of
# that limit instead: the detached build runs on, and the same command run again
# attaches to it.
ATTACH_SECONDS="${REMOTE_BUILD_ATTACH_SECONDS:-540}"
WAITED=0
while [ ! -f "$STATE.exit" ]; do
    if [ "$WAITED" -ge "$ATTACH_SECONDS" ]; then
        kill "$TAIL" 2>/dev/null || true
        echo ""
        echo "NOT FINISHED: the build is still running (pid $(cat "$STATE.pid")). This is not its result."
        echo "Run this exact command again to keep waiting: $0 $*"
        exit 75
    fi
    if ! kill -0 "$(cat "$STATE.pid")" 2>/dev/null && [ ! -f "$STATE.exit" ]; then
        sleep 2
        if [ ! -f "$STATE.exit" ]; then
            kill "$TAIL" 2>/dev/null || true
            echo "The build (pid $(cat "$STATE.pid")) ended without an exit code: it was killed." >&2
            exit 1
        fi
    fi
    sleep 5
    WAITED=$((WAITED + 5))
done
sleep 1
kill "$TAIL" 2>/dev/null || true
exit "$(cat "$STATE.exit")"
