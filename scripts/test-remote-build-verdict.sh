#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Tests scripts/remote-build-verdict.sh on a throwaway git repository with an
# origin: a recorded cloud CLEAN must cover exactly the tree and scope it was
# recorded for, and nothing else, because pre-push-validate.sh skips its local
# reactor build on that answer.
# ----------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

FAILS=0
pass() { echo "  ✅ $1"; }
fail() { echo "  ❌ $1"; FAILS=$((FAILS + 1)); }
expect_ok() { local name="$1"; shift; if "$@" >/dev/null 2>&1; then pass "$name"; else fail "$name"; fi; }
expect_no() { local name="$1"; shift; if "$@" >/dev/null 2>&1; then fail "$name"; else pass "$name"; fi; }

git init -q --bare "$WORK/origin.git"
git clone -q "$WORK/origin.git" "$WORK/repo" 2>/dev/null
cd "$WORK/repo"
git config user.email test@example.invalid
git config user.name test
git config commit.gpgsign false
git checkout -q -b main
mkdir -p scripts
cp "$ROOT/scripts/remote-build-verdict.sh" scripts/
echo one > a.txt
git add -A && git commit -q -m base && git push -q origin main
git checkout -q -b feature

V=scripts/remote-build-verdict.sh
FULL="scripts/remote-build.sh full"
INCR="scripts/remote-build.sh incremental modules/coordinator"
sha() { if command -v sha256sum >/dev/null 2>&1; then sha256sum | cut -c1-64; else shasum -a 256 | cut -c1-64; fi; }

# The change: an edited file plus an untracked one, as prepare would send it.
echo two > a.txt
echo new > b.txt
BASE=$(git merge-base HEAD origin/main)
PATCH_SHA=$($V patch "$BASE" | sha)

echo "remote-build-verdict.sh"
expect_no "check with nothing recorded" $V check "$FULL"
expect_no "record refuses a scope never sent" $V record "$PATCH_SHA" "$INCR"
$V sent "$PATCH_SHA" "$INCR"
expect_no "record refuses another patch's sha" $V record "0000000000000000000000000000000000000000000000000000000000000000" "$INCR"
expect_ok "record accepts the sent patch and scope" $V record "$PATCH_SHA" "$INCR"
expect_no "an uncommitted working state is not HEAD's tree" $V check "$INCR"
git add -A && git commit -q -m change
expect_ok "an incremental CLEAN covers its own scope on the committed tree" $V check "$INCR"
expect_no "an incremental CLEAN does not cover the full build" $V check "$FULL"
expect_no "an incremental CLEAN does not cover another module list" $V check "scripts/remote-build.sh incremental modules/ai"

# A full CLEAN covers every scope.
BASE=$(git merge-base HEAD origin/main)
PATCH_SHA=$($V patch "$BASE" | sha)
$V sent "$PATCH_SHA" "$FULL"
expect_ok "record a full CLEAN" $V record "$PATCH_SHA" "$FULL"
expect_ok "a full CLEAN covers the full build" $V check "$FULL"
expect_ok "a full CLEAN covers an incremental build" $V check "$INCR"

# Any later edit invalidates the record.
echo three > a.txt
git commit -q -am edit
expect_no "an edit after the run is not covered" $V check "$FULL"
expect_no "record refuses a patch that changed since it was sent" $V record "$PATCH_SHA" "$FULL"

# A file copied from a tracked one travels as a copy, and the patch rebuilds the exact tree.
git checkout -q -b copies main
seq 1 400 > big.txt && git add big.txt && git commit -q -m big && git push -q origin copies
git fetch -q origin
cp big.txt big-copy.txt && echo extra >> big-copy.txt && git add -A && git commit -q -m copy
BASE=$(git rev-parse origin/copies)
$V patch "$BASE" > "$WORK/copy.patch"
if grep -q '^copy from big.txt' "$WORK/copy.patch"; then pass "a copied file travels as a copy"; else fail "a copied file travels as a copy"; fi
git worktree add -q --detach "$WORK/apply" "$BASE"
(cd "$WORK/apply" && git apply "$WORK/copy.patch" && git add -A)
if [ "$(git -C "$WORK/apply" write-tree)" = "$(git rev-parse 'HEAD^{tree}')" ]; then pass "the patch rebuilds HEAD's tree"; else fail "the patch rebuilds HEAD's tree"; fi

echo ""
if [ "$FAILS" -ne 0 ]; then
    echo "❌ test-remote-build-verdict.sh: $FAILS case(s) failed"
    exit 1
fi
echo "✅ test-remote-build-verdict.sh: every case passed"
