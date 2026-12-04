#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Tests scripts/remote-build.sh with a fake Maven: the build must outlive the
# command that started it, a second run of the same command must attach to it
# (one build, not two), a run after it finished must replay its result, and a
# failing build's exit code must come through.
# ----------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

FAILS=0
pass() { echo "  ✅ $1"; }
fail() { echo "  ❌ $1"; FAILS=$((FAILS + 1)); }

git init -q "$WORK/repo"
cd "$WORK/repo"
git config user.email test@example.invalid
git config user.name test
git config commit.gpgsign false
mkdir scripts
cp "$ROOT/scripts/remote-build.sh" scripts/
git add -A && git commit -q -m base

# A fake mvn: counts its tested passes, takes a few seconds, fails on demand.
cat > "$WORK/mvn" <<EOF
#!/usr/bin/env bash
case " \$* " in *" -Pfastinstall "*) ;; *) echo pass >> "$WORK/passes" ;; esac
echo "fake mvn \$*"
sleep "\${FAKE_MVN_SECONDS:-3}"
case " \$* " in *" -Pfastinstall "*) ;; *) [ -z "\${FAKE_MVN_FAIL:-}" ] || exit "\$FAKE_MVN_FAIL" ;; esac
echo "[INFO] BUILD SUCCESS"
EOF
chmod +x "$WORK/mvn"
export REMOTE_BUILD_MVN="$WORK/mvn" REMOTE_BUILD_STATE_DIR="$WORK/state"
mkdir -p "$REMOTE_BUILD_STATE_DIR"

echo "remote-build.sh"

# 1. Stopped mid-build, then run again: it attaches to the one build.
FAKE_MVN_SECONDS=4 scripts/remote-build.sh incremental modules/a > "$WORK/first.out" 2>&1 &
FIRST=$!
sleep 2
kill "$FIRST" 2>/dev/null || true
pkill -P "$FIRST" 2>/dev/null || true
status=0
scripts/remote-build.sh incremental modules/a > "$WORK/second.out" 2>&1 || status=$?
if grep -q 'Attaching to the build already running' "$WORK/second.out"; then pass "a second run attaches to the build"; else fail "a second run attaches to the build"; fi
if [ "$status" -eq 0 ] && grep -q 'BUILD SUCCESS' "$WORK/second.out"; then pass "the attached run ends with the build's success"; else fail "the attached run ends with the build's success (exit $status)"; fi
if [ "$(wc -l < "$WORK/passes" | tr -d ' ')" = 1 ]; then pass "the tested pass ran once"; else fail "the tested pass ran once ($(wc -l < "$WORK/passes") passes)"; fi

# 2. Run again after it finished: the result is replayed, nothing runs.
status=0
scripts/remote-build.sh incremental modules/a > "$WORK/third.out" 2>&1 || status=$?
if [ "$status" -eq 0 ] && grep -q 'already finished' "$WORK/third.out"; then pass "a finished build is replayed"; else fail "a finished build is replayed"; fi
if [ "$(wc -l < "$WORK/passes" | tr -d ' ')" = 1 ]; then pass "a replay runs nothing"; else fail "a replay runs nothing"; fi

# 3. Another change is another build, and a failure's exit code comes through.
echo change > file.txt
status=0
FAKE_MVN_FAIL=3 FAKE_MVN_SECONDS=1 scripts/remote-build.sh incremental modules/a > "$WORK/fail.out" 2>&1 || status=$?
if [ "$status" -ne 0 ]; then pass "a failing build fails the command"; else fail "a failing build fails the command"; fi
if [ "$(wc -l < "$WORK/passes" | tr -d ' ')" = 2 ]; then pass "a new change starts a new build"; else fail "a new change starts a new build"; fi

# 4. A build longer than one wait: the command stops waiting with exit 75 and the
#    build runs on; run again, it attaches, and one tested pass produces the result.
echo longer > file.txt
status=0
FAKE_MVN_SECONDS=8 REMOTE_BUILD_ATTACH_SECONDS=2 scripts/remote-build.sh incremental modules/a > "$WORK/wait1.out" 2>&1 || status=$?
if [ "$status" -eq 75 ] && grep -q 'NOT FINISHED' "$WORK/wait1.out"; then pass "a wait past its limit stops with 75, not a result"; else fail "a wait past its limit stops with 75 (exit $status)"; fi
status=0
REMOTE_BUILD_ATTACH_SECONDS=60 scripts/remote-build.sh incremental modules/a > "$WORK/wait2.out" 2>&1 || status=$?
if [ "$status" -eq 0 ] && grep -q 'Attaching to the build already running' "$WORK/wait2.out" && grep -q 'BUILD SUCCESS' "$WORK/wait2.out"; then pass "the next run attaches to the build that kept running"; else fail "the next run attaches (exit $status)"; fi
if [ "$(wc -l < "$WORK/passes" | tr -d ' ')" = 3 ]; then pass "the build that outlived the wait ran once"; else fail "the build that outlived the wait ran once ($(wc -l < "$WORK/passes") passes)"; fi

echo ""
if [ "$FAILS" -ne 0 ]; then
    echo "❌ test-remote-build.sh: $FAILS case(s) failed"
    exit 1
fi
echo "✅ test-remote-build.sh: every case passed"
