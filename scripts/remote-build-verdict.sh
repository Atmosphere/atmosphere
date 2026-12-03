#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# What a cloud reactor build checked, and the record that lets
# scripts/pre-push-validate.sh trust it instead of building on this machine.
#
# The reactor build a push needs runs in a Claude Code on the web session (the
# remote-work skill), not on the Mac. A shell cannot reach that session, so
# pre-push-validate.sh cannot ask it anything. Instead, the agent that read the
# run's VERDICT: CLEAN records it here, pinned to the git TREE that was built and
# to the exact command (scope) the cloud ran. pre-push-validate.sh skips its
# local reactor build only when HEAD's tree is that tree and the recorded scope
# covers the build it would run. A tree id is equal exactly when the content is
# equal, so an edit after the run, an untracked file the run saw and the commit
# did not, or a verdict for another branch all fall back to the local build.
# Nothing here weakens the gate: no record, or any mismatch, means the local
# build runs as before.
#
# Ported from dravr-platform's scripts/ci/remote-clippy-verdict.sh (the same
# mechanism for cargo clippy), with Maven scopes instead of clippy scopes.
#
#   remote-build-verdict.sh patch <base>              the diff the cloud applies: tracked
#                                                     changes against <base> plus every
#                                                     untracked file
#   remote-build-verdict.sh tree                      tree id of the working state (the
#                                                     index is not touched)
#   remote-build-verdict.sh sent <patch-sha> <scope>  remote-work.sh prepare notes which
#                                                     scope it sent with which patch
#   remote-build-verdict.sh record <patch-sha> <scope>
#                                                     after VERDICT: CLEAN; refuses a patch
#                                                     sha that is not this checkout's patch,
#                                                     or a scope never sent with that patch
#   remote-build-verdict.sh check <scope>             exit 0 when a CLEAN covers HEAD's tree
#                                                     and <scope>
#
# A scope is the command the cloud ran: "scripts/remote-build.sh full" or
# "scripts/remote-build.sh incremental <-pl list>". A full CLEAN covers every
# scope; an incremental one covers only the identical command.
#
# The record lives in the per-worktree git dir, as <git-dir>/remote-build-verdict,
# and the sent ledger beside it as <git-dir>/remote-build-sent.
# ----------------------------------------------------------------------------
set -euo pipefail

die() { echo "remote-build-verdict: $*" >&2; exit 2; }

ROOT=$(git rev-parse --show-toplevel 2>/dev/null) || die "not inside a git checkout"
cd "$ROOT"
RECORD="$(git rev-parse --absolute-git-dir)/remote-build-verdict"
SENT="$(git rev-parse --absolute-git-dir)/remote-build-sent"
FULL_SCOPE="scripts/remote-build.sh full"

sha256() { if command -v sha256sum >/dev/null 2>&1; then sha256sum | cut -c1-64; else shasum -a 256 | cut -c1-64; fi; }

cmd_patch() {
    local base="${1:?usage: patch <base>}"
    # Each step fails loudly: record reads this through a command substitution, where
    # bash clears `set -e`, and a patch that silently lost a file would pin a tree
    # nobody built.
    # -C --find-copies-harder sends a new file that copies a tracked one (a module line
    # copied from its sibling) as "copy from/to" plus its delta, which keeps a large
    # change under remote-work's size limit; git apply rebuilds the same tree from it.
    git diff --binary -C --find-copies-harder "$base" || die "git diff against $base failed"
    # Untracked files reach the cloud as creations. `--no-index` exits 1 when files
    # differ, so 1 is the expected status; anything above it is git failing. The list
    # goes through a file, not `< <(...)`: a process substitution's exit status is lost.
    local f status untracked
    untracked=$(mktemp)
    git ls-files --others --exclude-standard -z >"$untracked" || { rm -f "$untracked"; die "git ls-files failed"; }
    while IFS= read -r -d '' f; do
        status=0
        git diff --no-index --binary /dev/null "$f" || status=$?
        [ "$status" -le 1 ] || { rm -f "$untracked"; die "git diff --no-index failed on $f (exit $status)"; }
    done <"$untracked"
    rm -f "$untracked"
}

# The working state as a tree, written through a throwaway index: the real index, the
# tree and every other session's staged work stay exactly as they were.
cmd_tree() {
    local idx
    idx=$(mktemp)
    rm -f "$idx"
    GIT_INDEX_FILE="$idx" git read-tree HEAD || die "git read-tree HEAD failed"
    GIT_INDEX_FILE="$idx" git add -A || die "git add into the throwaway index failed"
    GIT_INDEX_FILE="$idx" git write-tree || die "git write-tree failed"
    rm -f "$idx"
}

cmd_sent() {
    local sha="${1:?usage: sent <patch-sha> <scope>}" scope="${2:?usage: sent <patch-sha> <scope>}"
    printf '%s\t%s\n' "$sha" "$scope" >> "$SENT"
}

# The base prepare takes on a pushed branch: where HEAD meets its upstream, when that
# is at or past the merge-base with origin/main. Fails when there is no upstream.
upstream_base() {
    local main_base="$1" upstream up_base
    upstream=$(git rev-parse --abbrev-ref --symbolic-full-name '@{u}' 2>/dev/null) || return 1
    up_base=$(git merge-base HEAD "$upstream" 2>/dev/null) || return 1
    git merge-base --is-ancestor "$main_base" "$up_base" || return 1
    [ "$up_base" != "$main_base" ] || return 1
    printf '%s\n' "$up_base"
}

cmd_record() {
    local reported="${1:?usage: record <patch-sha> <scope>}" scope="${2:?usage: record <patch-sha> <scope>}"
    local base actual tree candidate
    git fetch -q origin main 2>/dev/null || true
    base=$(git merge-base HEAD origin/main) || die "no merge-base with origin/main"
    actual=$(cmd_patch "$base" | sha256)
    # prepare sends a pushed branch's unpushed delta only, from where HEAD meets its
    # upstream, so the report's patch is taken against that base too. Either base pins
    # the same tree: base + patch is this working state.
    if [ "$reported" != "$actual" ] && candidate=$(upstream_base "$base"); then
        base=$candidate
        actual=$(cmd_patch "$base" | sha256)
    fi
    [ "$reported" = "$actual" ] || die "the report's patch sha $reported is not this checkout's ($actual): the tree changed since the run, or the report is another run's. Nothing recorded."
    [ -f "$SENT" ] && grep -qxF -- "$(printf '%s\t%s' "$actual" "$scope")" "$SENT" \
        || die "no run with scope '$scope' was prepared for this patch ($actual): a CLEAN counts only for the command that produced it. Nothing recorded."
    tree=$(cmd_tree)
    printf 'verdict=CLEAN\nscope=%s\ntree=%s\nbase=%s\npatch_sha=%s\nrecorded=%s\n' \
        "$scope" "$tree" "$base" "$actual" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$RECORD"
    echo "recorded: CLEAN ($scope) for tree $tree"
}

field() { sed -n "s/^$1=//p" "$RECORD" | head -1; }

cmd_check() {
    local wanted="${1:?usage: check <scope>}"
    [ -f "$RECORD" ] || { echo "no cloud build verdict recorded"; return 1; }
    local verdict scope tree head
    verdict=$(field verdict); scope=$(field scope); tree=$(field tree)
    head=$(git rev-parse 'HEAD^{tree}')
    [ "$verdict" = "CLEAN" ] || { echo "recorded verdict is '$verdict', not CLEAN"; return 1; }
    [ "$scope" = "$wanted" ] || [ "$scope" = "$FULL_SCOPE" ] \
        || { echo "recorded scope '$scope' does not cover '$wanted'"; return 1; }
    [ "$tree" = "$head" ] || { echo "recorded tree $tree is not HEAD's tree $head"; return 1; }
    echo "cloud build CLEAN ($scope) covers HEAD's tree $head"
}

case "${1:-}" in
    patch) shift; cmd_patch "$@" ;;
    tree) cmd_tree ;;
    sent) shift; cmd_sent "$@" ;;
    record) shift; cmd_record "$@" ;;
    check) shift; cmd_check "$@" ;;
    *) sed -n '20,33p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
