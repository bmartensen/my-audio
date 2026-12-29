---
name: release
description: Cut a new project version - prepare and verify it on develop, merge the release pull request into main, tag it, and offer the project's publish targets. Use only when the user explicitly invokes /release or $release, optionally with a version, or with "publish" to distribute an existing tag.
---

# Release

Turn `develop` into a tagged version and, if wanted, publish it. Start only on the user's explicit call. The branch model is in `.wiki/repository-rules.md#branches-and-releases`.

| Call | Does |
|---|---|
| `release [<version>]` | Steps 1 to 5 |
| `release publish [<target>] [<version>]` | Step 5 only, for an existing tag |

## 1. Prepare on `develop`

1. Read `PROJECT_GUIDE.md`, `.wiki/development.md`, `.wiki/publication-checks.md` and `.agents/extensions/release.md` if present. Settle the version with the user if it is unclear.
2. The checkout is on `develop`, and `git worktree list` shows no unmerged ticket work. Otherwise stop and offer `wrap all`.
3. Raise the version where `PROJECT_GUIDE.md` says. Finalize `CHANGELOG.md` (`## <version>`) and `.wiki/current-work.md`.
4. Run the steps in `.wiki/development.md#release`.

## 2. Verify

Run `Checks` from `.wiki/development.md` and the [audit](../../../.wiki/publication-checks.md#audit). Stop if one fails.

## 3. Confirm

Show the version, changelog entry, artifacts, check results and every push URL (`git remote get-url --push --all <remote>`). Wait for an explicit yes before continuing.

## 4. Cut the version

1. Commit on `develop` and push: `git push <remote> develop:develop`.
2. Open the pull request with the changelog entry as its body: `gh pr create --base main --head develop --title "Release <version>" --body-file <file>`.
3. Merge it with `gh pr merge --merge`, fetch, put the annotated tag `v<version>` on the merge commit and push the tag.
4. Bring `main` back: `git merge --ff-only <remote>/main` on `develop`, or a plain merge if `develop` moved on. Push `develop`.

## 5. Publish

List the targets in `.wiki/development.md#publish` and ask which to publish now. None is a valid answer: the release is complete without it. If the project documents no targets, skip this step.

For each chosen target:

1. Check that the tag is on `main` and that the artifacts were built from it. Never publish an untagged or changed state.
2. Show the destination, the files or texts, and the exact commands or manual steps. Wait for an explicit yes for this target.
3. Run the confirmed commands, or guide the user through the manual steps with texts ready to copy.
4. Run the target's post-publish check.

If content on `main` needs the published result, such as a download link, propose a `Follow-up <version>: <change>` pull request and wait for approval.

## 6. Report

Name the tag, merge commit, artifacts, published targets with their URLs, and targets still open (`release publish <target>`).

Never commit to `main` directly, skip a confirmation or expose signing keys and credentials.
