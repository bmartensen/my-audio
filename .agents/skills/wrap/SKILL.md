---
name: wrap
description: Save finished work on develop - verify, update wiki and changelog, scan for secrets, commit, merge and remove ticket worktrees, push. Use only when the user invokes /wrap or $wrap (optionally with "checkpoint", "all" or issue numbers) or explicitly asks to commit, save or wrap up the work.
---

# Wrap

Bring work into `develop`. Calling `wrap` authorizes the commits, the merge of ticket worktrees and one push for this run. A no-commit or no-push instruction limits it accordingly.

| Call | Does |
|---|---|
| `wrap` | Saves the current checkout. In a ticket worktree it also merges it into `develop` and removes it. |
| `wrap #<n>` | The same for the worktree of that ticket. |
| `wrap all` | Saves the main checkout, then every ticket worktree one after another, so that only `develop` remains. |
| `wrap checkpoint` | Saves an interim state: checks, scan and commit, without changelog and wiki review. A worktree is kept and its branch is not pushed. |

## 1. Prepare

1. Read `PROJECT_GUIDE.md` and `.agents/extensions/wrap.md` if present.
2. Run `git status --short --branch` and `git worktree list`. The main checkout must be on `develop`; otherwise stop and ask.

## 2. Save the checkout

1. **Documents.** Match the effort to the change: a typo needs none of this. Update requirements, current work and `CHANGELOG.md` where the change affects them. Add durable decisions to `.wiki/decisions.md`, and fold or remove the entries they supersede. Check added and changed pages against [wiki pages](../../../.wiki/repository-rules.md#wiki-pages).
2. **Checks.** Run `Checks` from `.wiki/development.md`. Report a check that cannot run, with the reason.
3. **Review.** Read the full diff and stage only intended files. Leave unrelated changes alone and mention them. In an adopting repository, flag edits to harness-owned files.
4. **Scan.** Follow [before every push](../../../.wiki/publication-checks.md#before-every-push) for the staged changes. A finding stops the run.
5. **Commit.** Write a short English message with `Closes #<n>` for completed issues, one commit per ticket where the changes can be separated. No assistant credits or trailers, no tags.

## 3. Merge a ticket worktree

After its commit, for each worktree in this run:

1. In the worktree, run `git rebase develop`. This branch was never pushed, so rebasing it is safe. Resolve conflicts by keeping the intent of both changes; if that is unclear, run `git rebase --abort`, keep the worktree and ask. If the rebase moved the branch, run the checks again.
2. In the main checkout, run `git merge --ff-only <branch>`. If uncommitted changes there block it, keep the worktree and report it; never stash or commit them for this purpose.
3. Check `git status --short --ignored` in the worktree and save ignored files that are still needed, such as release artifacts. Leave the worktree, using the client's exit function if it has one, and run in the main checkout:

   ```sh
   git worktree remove <path>
   git branch -d <branch>
   git worktree prune
   ```

   Never force these commands. A lock or an open file means that another session may be using the worktree: report it. Once it is free, the next `wrap all` finishes the removal.

With `wrap all`, skip worktrees whose work is incomplete or fails its checks, and name them. Leave worktrees and branches alone that do not belong to ticket work.

## 4. Push

1. Check every URL from `git remote get-url --push --all <remote>` against the intended destination and the push owners in `PROJECT_GUIDE.md`. If it is unclear, stop and ask.
2. Scan the commits that are not pushed yet ([before every push](../../../.wiki/publication-checks.md#before-every-push)). In a public repository, a finding or a missing scanner stops the push.
3. Run `git push <remote> develop:develop`. If the remote moved on, fetch, merge it into `develop`, repeat checks and scan, and push again. Never force.

## 5. Report

Name commits, merged tickets, check and scan results, push target and closed issues. List every worktree that remains with its reason, and offer `wrap all` if finished work is waiting.

`wrap` never touches `main`, opens a release pull request or publishes a release; that is `release`.
