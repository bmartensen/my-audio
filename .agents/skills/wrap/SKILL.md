---
name: wrap
description: Save a repository work session safely on develop, proportionally to what changed (full wrap or /wrap checkpoint). Use when the user invokes /wrap or $wrap, or asks to wrap up, checkpoint, save or back up work by checking wiki consistency, verifying changes, committing to develop and pushing only when authorized.
---

# Wrap

Save the session's work on `develop` proportionally to its scope: reconcile docs as needed, verify, commit and push only within the user's current authorization. `AGENTS.md`, `PROJECT_GUIDE.md` and `.wiki/repository-rules.md` take precedence over these steps.

## Workflow

1. **Scope and mode.** Ensure `AGENTS.md` and `PROJECT_GUIDE.md` rules are active (no need to re-read if already in context), and read `.agents/extensions/wrap.md` if present. Invoking `wrap` or explicitly asking to save authorizes committing (and pushing unless restricted) for this one run only. A no-commit, no-push or preparation-only instruction limits this workflow to documentation checks and verification. Never initialize Git or rewrite history.
   - **Checkpoint / small fix** (explicit `/wrap checkpoint`, mid-session WIP, or minor changes like typos, docs or one-liners): run checks, diff/secret review and commit/push; skip `CHANGELOG.md` and full wiki audit unless a wiki contradiction was introduced.
   - **Full wrap** (completed feature, behavior change or multi-file work): run full wiki, changelog and issue reconciliation below.
2. **Branch.** Commit on `develop`. If the checkout is on `main` or another branch, stop and ask; never commit to `main`.
3. **Wiki, changelog and issues (full wrap; targeted only for small fixes).**
   - Reconcile `.wiki/app-requirements.md` (agreed behavior), newest dated group of `.wiki/decisions.md` (durable choices) and `.wiki/current-work.md` (product state, verification coverage and known limits — public wiki: never personal test runs, device state or session logs).
   - Add user-visible changes to `CHANGELOG.md` and fix wiki contradictions.
   - Identify completed issues for `Closes #<n>`. If a larger change has no issue yet, note it briefly and offer to open one.
4. **Verify.** Run the relevant checks from `.wiki/development.md` (section `Checks`) plus any project hook steps from `.agents/extensions/wrap.md`. If a check cannot run, state exactly why.
5. **Review.** Inspect `git status --short` and the full diff. Mention unrelated pre-existing changes without reverting them. Flag unintended edits to harness-owned files (`.agents/harness.md`). Stage only intended files and check the staged list for secrets, personal data and build artifacts.
6. **Commit.** Write a concise English commit message with `Closes #<n>` lines where applicable. Include wiki updates in the same commit as the implementation they describe. Add no agent/model authorship credits or trailers. Never create version tags here.
7. **Push, if authorized.** Inspect every push URL from `git remote get-url --push --all <remote>`; each must match the intended destination and any push owners in `PROJECT_GUIDE.md`. Push with an explicit refspec (`git push <remote> develop:develop`). If the destination is unclear, stop after committing locally and ask. Never switch remotes or branches automatically.
8. **Report.** Summarize what was committed, verification results and scope, push target (or local-only), issues closed on push to `develop`, and remaining caveats.

## Safety

- Never commit to or push `main`, open/merge a release PR (use `release`), publish externally (use `publish`), override a no-push instruction or run destructive Git commands without explicit request.
