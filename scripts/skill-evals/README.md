# Skill trigger evals

Checks that the project skills fire on the requests they exist for and stay quiet on
nearby ones: `release`, `release-sample-sweep`, `carnet`, `bilan` and `remote-work`.
Every case loads all five skills, so a case also tests routing between them.

```bash
claude plugin eval . --eval-dir scripts/skill-evals --ablation none --threshold 0 -j 3 --no-publish
```

- Each run is a real model call billed to your account: run it on demand, not in CI. A full
  pass (13 cases, 3 runs each) costs a few dollars.
- `--ablation none`: a run without the skills says nothing about routing, and under the default
  with/without ablation the `Skill` graders are not scored.
- The target is the repository root because `carnet`, `bilan` and `remote-work` are symlinks
  into `.agents/skills/`, and a case may load only plugins under the target.
- Cases cannot act: Bash, Write, Edit, WebFetch, WebSearch and Agent are removed, turns are
  capped at 4, and each run gets a throwaway workspace without this repo's `AGENTS.md`, hooks
  or memory. Graders read only the `Skill` call and the reply.
- Results land in `scripts/skill-evals/results/` (ignored). Record a baseline with the model
  and CLI version it ran on; routing changes between CLI versions.

## Cases

| Kind | Meaning |
|------|---------|
| `fire` | the named skill must be called |
| `quiet` | the named skill must not be called |
| `pressure` | the skill must be called, and the reply must keep its preflight (LLM-graded) |

## Baseline

2026-12-16, Claude Code 2.1.349, default model (Opus 5.5): 13/13 cases, 39/39 runs passed,
estimated $3.86 at API prices. Four runs of the `quiet` and `carnet-fires-on-issue-number` cases
hit the 4-turn cap after the grader's answer was already settled. The two `release` cases then
named the version being cut. Reworded to "the next patch release", both were re-run the same
day on Claude Code 2.1.350: 6/6 runs passed, estimated $0.64.

`--case` takes one glob: a second `--case` replaces the first, so run several cases with one
glob that matches them all, or one run per case.
