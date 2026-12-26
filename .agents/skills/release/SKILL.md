---
name: release
description: Prepare, verify and tag a new project version on main (version bump, changelog, artifacts, checks, Release PR develop -> main, merge commit, v<version> tag and sync back into develop) without publishing externally. Use when the user invokes /release or $release (optionally with a version) or asks to cut or prepare a release.
---

# Release

Cut and verify a versioned release anchored to an immutable tag `v<version>` on `main` — strictly **without** uploading or publishing anything externally. `AGENTS.md`, `PROJECT_GUIDE.md` and `.wiki/repository-rules.md` take precedence over these steps.

## Workflow

1. **Scope and inputs.** Ensure `AGENTS.md` and `PROJECT_GUIDE.md` rules are active. Read `.wiki/development.md` (sections `Checks` and `Release`), `.wiki/repository-rules.md#branches-and-releases`, `.wiki/publication-checks.md`, and `.agents/extensions/release.md` if present. Confirm the target `<version>` (from the argument or by asking if unclear) and verify the checkout is on `develop`.
2. **Prepare the candidate on `develop`.**
   - Raise the version where `PROJECT_GUIDE.md` specifies.
   - Finalize `CHANGELOG.md` (`## <version>`, concise user-visible summary) and `.wiki/current-work.md`.
   - Run the project-specific release preparation steps in `.wiki/development.md#release` and `.agents/extensions/release.md` (e.g., building release artifacts/packages/masters, updating store *What's new* entries when the `store-listings` module is enabled, running trial checks). Do not upload or publish externally.
3. **Verify and audit.** Run the checks in `.wiki/development.md#checks`. For public repositories, source exports or configured scanners, also run `.wiki/publication-checks.md` (file inventory, Gitleaks history and tree scans, review for personal state). Report exact results and scope, including any scanner that is unavailable; stop if a check fails.
4. **Confirmation gate (before Git release actions).** Summarize `v<version>`, changelog entry, prepared artifacts, verification results, and every push URL of the target remote (`git remote get-url --push --all <remote>`). Wait for explicit user confirmation before committing, pushing, opening/merging the PR or tagging.
5. **Cut the release (only after confirmation).**
   - Commit the release preparation on `develop` and push (`git push <remote> develop:develop`).
   - Open pull request `develop` → `main` titled `Release <version>` with the changelog entry as body (`gh pr create --base main --head develop --title "Release <version>"`).
   - Merge with a merge commit (`gh pr merge --merge`), fetch `main`, create annotated tag `v<version>` on the merge commit, and push the tag.
   - Sync the merge commit back into `develop` (`git merge --ff-only <remote>/main`, or plain merge if `develop` moved) and push `develop`.
6. **Stop before publishing.** Report the tag `v<version>`, merge commit and prepared artifacts. Do not upload to websites, stores, package registries, GitHub Releases or external distributors; offer `/publish` as the separate next step.

## Safety

- Never commit directly to `main`, skip publication checks, or proceed past the confirmation gate without explicit approval.
- Never publish externally from `release`; preparing or tagging a release does not authorize publishing.
