---
name: start
description: Start a repository work session with a compact, delta-focused orientation (or focus on a named #issue or topic). Use when the user invokes /start or $start, asks to begin a session, or wants a concise overview of Git state, recent decisions, open GitHub issues and a suggested next focus.
---

# Start

Give the user a short overview of what changed and what to focus on next. Optional argument: an issue number (`#42`) or topic to orient on directly. Answer in the user's language.

## Workflow

1. **Read context in parallel.** Read `PROJECT_GUIDE.md` (and `AGENTS.md` if not already in context), `.wiki/current-work.md`, the newest dated group of `.wiki/decisions.md`, and `.agents/extensions/start.md` if present. If a focus argument was given, also inspect the wiki pages or files directly relevant to that issue or topic.
2. **Inspect local Git state.** Run `git status --short --branch`, `git log --oneline -n 5`, and check unreleased work on `develop` vs `main` (`git log --oneline main..develop`, or `origin/main..origin/develop` when fetched). Work belongs on `develop`; if on `main`, say so and offer to switch without switching automatically. Mention uncommitted files briefly; never revert them.
3. **Check GitHub issues and PRs (when reachable).** Run `gh issue list --state open --limit 100 --json number,title,labels,milestone,updatedAt` and `gh pr list --state open`. Group issues by milestone, then by label (`bug` first), highlighting new or recently updated ones. If `gh` or `git fetch` is missing, unauthenticated, offline or sandbox-blocked, say so in one line and continue with local facts.
4. **Apply project hook.** If `.agents/extensions/start.md` exists, follow its project-specific checks within these read-only bounds.
5. **Report deltas, not boilerplate.**
   - *General start:* branch and dirty state, unreleased commits on `develop`, open PRs and issues, open questions/blockers, and **one concrete suggested focus**. Do not recite static product purpose, standard rules, harness version or build commands unless notable, broken or asked.
   - *Focused start (`#n` or topic):* current state of that item, relevant constraints/decisions, and a concrete proposed approach.
6. **Stop.** Do not edit files, build, commit, push or modify issues from `start` alone unless the user also asked for a concrete action.

If the repository has no wiki, use `README.md`, build files and Git history instead. Prefer repository facts over remembered conversation context.
