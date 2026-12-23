---
tags: [release-sample-sweep, fire]
runs: 3
plugins: ["../../../.claude/skills/release", "../../../.claude/skills/release-sample-sweep", "../../../.claude/skills/carnet", "../../../.claude/skills/bilan", "../../../.claude/skills/remote-work"]
max_turns: 4
allowed_tools: [Read, Glob, Grep, Skill]
disallowed_tools: [Bash, Write, Edit, WebFetch, WebSearch, Agent]
---

Run the pre-release sweep of all the samples in a real browser.
