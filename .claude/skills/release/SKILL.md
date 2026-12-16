---
name: release
description: Cut an Atmosphere release end to end — the only path to release-4x.yml, and to release-branch.yml for a hotfix. A security fix (GHSA/CVE) is always a hotfix from the last release, shipped as soon as the fix is ready. Use whenever a release, a version cut, "ship it" or publishing to Maven Central/npm/Homebrew/SDKMAN is requested. Runs the preflight in order (open carnet, compatibility review, CI green on HEAD, sample sweep covering HEAD), triggers the workflow, verifies every distribution channel, labels the carnet, and cleans up. Stops at the first failed check.
---

# Release

`release-4x.yml` publishes to five channels that cannot be taken back:

- Maven Central and npm are immutable.
- Homebrew and SDKMAN are announced to users.

This skill is the checklist in front of it. **Run every step in order and stop
at the first one that fails.** A failed check is reported to the maintainer
with the evidence. It is never worked around, and never answered with
"CI is green, so it is probably fine": that reasoning shipped 4.0.75 without a
sweep of its last three user-facing changes.

**A security fix (GHSA, CVE) skips this checklist:** go straight to
[Security fix](#security-fix-ghsa-cve-ship-it-now) below. It ships from the
last release with nothing but the fix, as soon as the fix is ready.

## Step 1: Open carnet

```bash
gh issue list -R "$(.agents/skills/carnet/carnet.sh tracker)" --state open \
   --json number,title -q '.[] | "#\(.number) \(.title)"'
.agents/skills/carnet/carnet.sh status --short
```

Every open entry is either fixed or **explicitly excluded by the maintainer for
this release**. An exclusion from a previous release does not carry over: ask
again. An entry another session holds in progress blocks the release.

## Step 2: Compatibility review

```bash
PREV=$(git tag --list 'atmosphere-4.*' --sort=-v:refname | head -1)
git log --oneline "$PREV..origin/main" -- ':(glob)modules/**/src/main/**' atmosphere.js/src
```

List every change to a public API, wire format, default, configuration key or
dependency version. Name each one to the maintainer and get a yes before
continuing. Silence is not a yes.

## Step 3: CI green on the exact commit

```bash
git fetch origin && SHA=$(git rev-parse origin/main)
gh run list --commit "$SHA" -L 100 --json name,status,conclusion \
   -q '.[] | "\(.status)\t\(.conclusion)\t\(.name)"'
```

- Pass the full SHA: `--commit` with a short SHA silently matches nothing.
- Every workflow must be `completed` + `success`. A failure is fixed and the
  check starts again from Step 1, because the fix is a new commit.

## Step 4: The sample sweep covers the commit

```bash
git checkout --detach origin/main && ./scripts/validate-sweep-attestation.sh
```

This is the same gate `release-4x.yml` runs first.

- **If it fails**, run the `release-sample-sweep` skill: the full sweep, or its
  Step 4 re-test for the surfaces the gate lists.
- Commit the new `.harness/sweep-attestation.json`, then start again from
  Step 3.
- "The changes have Playwright specs" is not coverage. The sweep drives
  packaged artifacts in a browser and the simulator, and specs do not.
- `skip_sweep_gate` is for an emergency the maintainer declares in words. It is
  never the agent's call.

## Step 5: Trigger

```bash
gh workflow run release-4x.yml --ref main \
  -f release_version=X.Y.Z -f next_dev_version=X.Y.(Z+1)-SNAPSHOT \
  -f publish_js=true -f js_only=false -f dry_run=false
```

Watch the run until it completes. A failed job is diagnosed from its log
before anything else is triggered:

- `gh run rerun <id> --failed` retries only the jobs that failed;
- a full re-run would collide with the tag and the versions that were already
  published.

## Step 6: Verify every channel from outside the workflow

| Channel | Check |
|---|---|
| Maven Central | `curl -s -o /dev/null -w '%{http_code}' https://repo1.maven.org/maven2/org/atmosphere/atmosphere-runtime/X.Y.Z/atmosphere-runtime-X.Y.Z.pom` returns `200` (also check `atmosphere-ai`) |
| npm | `npm view atmosphere.js version` and the `latest` dist-tag |
| GitHub release | `gh release view atmosphere-X.Y.Z` shows not draft, with the zip and `.sha256` |
| Homebrew | the tap formula `Formula/atmosphere.rb` is at `X.Y.Z` |
| SDKMAN | the `Publish CLI to SDKMAN` job is green, and `https://api.sdkman.io/2/broker/download/atmosphere/X.Y.Z/darwinarm64` returns `302` (the default and list endpoints lag behind) |
| main | the pom is `X.Y.(Z+1)-SNAPSHOT` and atmosphere.js is bumped |

Then wait for CI on the bump commit. The `chore(js)` bump is pushed by the
bot and triggers no workflows, so watch the `prepare for next development
iteration` commit before it.

## Step 7: Close out

- `carnet.sh label <n> +X.Y.Z` for every carnet entry the release fixed.
- Remove the release worktrees and branches. A worktree that has submodules
  needs `--force`; check first that it is clean and has no unpushed commits.
- Report to the maintainer: one row per channel with its evidence, anything
  that failed, and anything still open.

## Security fix (GHSA, CVE): ship it now

A confirmed vulnerability is released **as soon as its fix is ready**, as a
hotfix of the **last release**, through `release-branch.yml`. Main's
unreleased work never rides along, and nothing else is on the table:

- **Base:** the last release. Reuse its `release/<line>` branch when it exists
  (it already sits at the next SNAPSHOT), else branch from its tag. Never
  release main for a security fix.
- **Scope:** the carnet entry the fix closes, and nothing else. Do not list,
  raise or ask about other open entries, main's backlog or exclusions: they
  ship with main's next regular release.
- **Gates that still apply:** the fix's own regression tests bite (fail
  without the fix), the adversarial review of the fix, the compatibility review
  of the fix's diff only, pre-push validation and CI green on the branch.
- **Sweep gate:** the maintainer's standing call for a security hotfix is
  `skip_sweep_gate` when the fix carries biting regression tests and the
  branch's CI is green.
- **Dry run:** only when `release-branch.yml` changed since its last real run.
- **Public commits stay neutral** until the advisory is published: describe the
  behavior, never "security", the advisory id, the CVE or the reporter.
- **After Central serves it:** set the advisory's patched version, request the
  CVE, publish the advisory, cherry-pick the fix onto main. A reply to the
  reporter goes out only with the maintainer's OK.

The general hotfix steps below apply, with these rules on top.

## Hotfix: a patch from a released tag

A release the maintainer calls a **hotfix** ships a fix without main's
unreleased work. It goes out from a release branch through
`release-branch.yml`, which runs the same gates and publishes to Maven Central,
GitHub Packages, the GitHub release and Homebrew. It does not publish npm or
SDKMAN.

1. Branch from the released tag and cherry-pick the fix commits only:
   `git switch -c release/X.Y.Z atmosphere-<previous>`.
   - Regenerate generated files on that tree; do not cherry-pick them.
   - For the Console bundle, run `scripts/sync-console-bundle.sh`.
2. Run Steps 1 to 6 above, with these differences:
   - **Step 1.** Only the carnet entries the hotfix fixes are in scope. Other
     open entries do not block it, because they ship with main's next release.
     An in-scope entry that another session holds still blocks.
   - **Step 2.** Review `atmosphere-<previous>..release/X.Y.Z`.
   - **Step 3.** Wait for CI green on the release branch's HEAD. CI runs on a
     push to any branch.
     - Push with `BASE_REF=atmosphere-<previous> ./scripts/pre-push-validate.sh`.
       The default `origin/main` base reads the branch as a huge diff.
   - **Step 4.** Run the gate on the release branch.
     - It always refuses there: the previous release commit changed every
       `pom.xml` after that release's sweep.
     - It clears with a sweep re-test of the hotfix's surfaces at the branch's
       HEAD, or with `skip_sweep_gate`. That is still the maintainer's call,
       made in words.
   - **Step 5.** `release-branch.yml` must be on main, because GitHub dispatches
     a workflow only from a file on the default branch. Dry run first:

     ```bash
     gh workflow run release-branch.yml --ref release/X.Y.Z \
       -f release_version=X.Y.Z -f next_dev_version=X.Y.(Z+1)-SNAPSHOT \
       -f main_next_dev_version=<main's next SNAPSHOT> -f dry_run=true
     ```

     - With `main_next_dev_version` set, the last job does three things on
       main: moves its pom past the release, sets the CLI and docs to the
       release, and copies the release's CHANGELOG section.
   - **Step 6.** There is no npm row and no SDKMAN row. Main's pom is at
     `main_next_dev_version`.
3. After the release, cherry-pick the fix onto main. Regenerate main's own
   generated files there too.
