# Harness

**Harness version: 3.1**

This repository uses the shared assistant harness from [github.com/bmartensen/harness](https://github.com/bmartensen/harness): one lean Core policy for several assistant clients, five canonical skills (`start`, `decide`, `wrap`, `release`, `publish`), optional harness modules, update-safe project extensibility, a public wiki as the only project memory, GitHub Issues as the only list of open work, and releases from `develop` to `main` through pull requests. The harness is copied in at a tagged version; the line above records which one. This file is harness-owned, so an update replaces it and with it the recorded version.

## Who owns which file

**Harness-owned Core** files are the same in every repository at a given version. An update replaces them; local edits would be lost, so do not edit them locally. Propose improvements as an issue in the harness repository (or in the fork the project adopts from).

```text
AGENTS.md CLAUDE.md GEMINI.md .agents/README.md .agents/harness.md .agents/skills/start .agents/skills/decide .agents/skills/wrap .agents/skills/release .agents/skills/publish .claude/skills/start .claude/skills/decide .claude/skills/wrap .claude/skills/release .claude/skills/publish .wiki/collaboration.md .wiki/repository-rules.md .wiki/publication-checks.md
```

**Optional harness modules** are also harness-owned, but opt-in per repository. Enable only the modules the project needs, list them in `PROJECT_GUIDE.md` under `## Harness`, and include their paths when adopting or updating:

| Module | Harness-owned path | Optional starters | Use when |
|---|---|---|---|
| `interface-text` | `.wiki/interface-text.md` | — | Project has a multi-language or menu/dialog UI |
| `store-listings` | `.wiki/store-listings.md` | `skeleton-modules/store-listings/.wiki/` | Project publishes to Microsoft Store or Google Play |
| `signing-and-devices` | `.wiki/signing-and-devices.md` | — | Project signs release packages or installs builds on devices |

**Project-owned** files describe and extend the project. Adoption copies Core starters from `skeleton/` only where the file does not exist yet; an update never touches project-owned files.

| File | Holds |
|---|---|
| `PROJECT_GUIDE.md` | Product direction, enabled harness modules, issue labels, repository visibility and push owners, version location, extra rules and deliberate deviations from `AGENTS.md` |
| `.wiki/development.md` | Standardized project runbooks (`Checks`, `Release`, `Publish`) read by `wrap`, `release` and `publish` |
| `.agents/extensions/<skill>.md` | Optional project-specific hooks for `start`, `decide`, `wrap`, `release` or `publish`, read automatically by each harness skill |
| `.agents/skills/<custom>/` | Optional project-specific custom skills (plus `.claude/skills/<custom>/` adapters if using Claude Code) |
| `CHANGELOG.md` | User-visible changes per released version |
| `README.md` | The repository's front page |
| `.wiki/README.md` | Index of the wiki, including Core and any enabled module pages |
| `.wiki/current-work.md`, `.wiki/app-requirements.md`, `.wiki/decisions.md` | Current state, agreed behavior, durable decisions |
| `.wiki/microsoft-store.md`, `.wiki/google-play.md` | Store listings, only when opting into `store-listings` |
| `.github/ISSUE_TEMPLATE/*` | Issue forms worded for the project |
| `.claude/settings.json` | Claude Code settings shared by the project; the starter turns off commit and pull request attribution |
| everything else | Code, other wiki pages and project tooling |

## Adopting the harness

Run these steps on `develop` in a clean working tree, from Git Bash, a POSIX shell or PowerShell. Replace the URL by a fork's when adopting from a fork, and `v3.1` by the version to adopt. Nothing is committed until the result has been reviewed.

1. Fetch the tagged version without adding a remote or tags:

   ```sh
   git fetch https://github.com/bmartensen/harness refs/tags/v3.1
   ```

2. Copy the Core harness-owned files (and any optional module paths from the table above). This overwrites files of the same name, so move any existing project-specific rules into `PROJECT_GUIDE.md` in step 4:

   ```sh
   git checkout FETCH_HEAD -- AGENTS.md CLAUDE.md GEMINI.md .agents/README.md .agents/harness.md .agents/skills/start .agents/skills/decide .agents/skills/wrap .agents/skills/release .agents/skills/publish .claude/skills/start .claude/skills/decide .claude/skills/wrap .claude/skills/release .claude/skills/publish .wiki/collaboration.md .wiki/repository-rules.md .wiki/publication-checks.md
   ```

   If opting into modules, also check out their paths, e.g.:

   ```sh
   git checkout FETCH_HEAD -- .wiki/interface-text.md .wiki/store-listings.md .wiki/signing-and-devices.md
   ```

3. Copy the Core project-owned starters, keeping every file that already exists (`-k`). Windows `tar` keeps them silently; GNU `tar` reports each kept file as an error and exits with status 2, which is expected:

   ```sh
   git archive -o harness-skeleton.tar FETCH_HEAD skeleton
   tar -xkf harness-skeleton.tar --strip-components=1
   ```

   Delete `harness-skeleton.tar`. If opting into `store-listings`, copy any needed store starters from `skeleton-modules/store-listings/.wiki/` in `FETCH_HEAD` (e.g. `git archive -o harness-mod.tar FETCH_HEAD skeleton-modules/store-listings` and extract with `--strip-components=2`, then delete the unneeded store page and `harness-mod.tar`).

4. Fill in the project-owned files, replacing every `<placeholder>`:
   - `PROJECT_GUIDE.md`: product direction, enabled harness modules, labels, Repository section (visibility, branch protection, push owners), version location, and any project rules or explicit deviations from `AGENTS.md`.
   - `.wiki/development.md`: `Checks`, `Release` and `Publish` runbooks for the project.
   - `.wiki/README.md`: list the project's pages alongside the Core and enabled module pages.
   - Merge any existing wiki page that covers a starter under another name (e.g. `product-requirements.md` → `app-requirements.md`) and delete the duplicate; move any wiki backlog to GitHub Issues and delete the backlog page.
   - Add optional `.agents/extensions/<skill>.md` hooks only where a skill genuinely needs project-specific steps beyond `.wiki/development.md`.
5. Set up GitHub as in [repository rules](../.wiki/repository-rules.md#repository-settings): `develop` as default branch, protection of `main` and `develop`, merge commits only, milestones, and [label sync](../.wiki/repository-rules.md#label-sync).
6. Review with `git status` and `git diff --staged`, stage the project-owned files, and commit on `develop` (through `wrap` or on explicit request), e.g. "Adopt harness 3.1".

## Updating to a newer version

1. Read the harness's `CHANGELOG.md` for the versions in between. It names every project action required beyond copying harness-owned files.
2. Fetch the new version (here `v3.2`) and inspect what an update would change for the Core list plus every optional module enabled in `PROJECT_GUIDE.md`:

   ```sh
   git fetch https://github.com/bmartensen/harness refs/tags/v3.2
   git show FETCH_HEAD:.agents/harness.md
   git diff HEAD FETCH_HEAD -- <Core list + enabled module paths>
   ```

3. Replace the Core files and enabled module files with `git checkout FETCH_HEAD -- <the same list>`. Remove files the changelog says the new version no longer has (`git rm <path>`).
4. Apply any project actions named in the changelog by hand; project-owned files (`PROJECT_GUIDE.md`, `.wiki/development.md`, `.agents/extensions/`, custom skills) are never overwritten.
5. Review with `git diff --staged` and commit on `develop`, e.g. "Update harness to 3.2".

## Credits

The harness was extracted from [My Audio](https://github.com/bmartensen/my-audio) by Björn Martensen, where it grew, and is published under the MIT license.
