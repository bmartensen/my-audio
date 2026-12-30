---
type: Rules
title: Publication checks
description: What may be published, the scan before every push and the audit before a release.
---

# Publication checks

A push to a public repository publishes its content immediately, on `develop` as much as on `main`. This page belongs to the [harness](../.agents/harness.md); a project may add its own audit tooling in [development](development.md).

## What may be published

Source, build scripts, tests, public artwork, license texts, wiki and harness files (including `.claude/settings.json`). Never local IDE/SDK settings, signing material, credentials, personal data or recordings, analysis results, session transcripts or build artifacts. Public author/contact details and public product identifiers (application or package IDs) are intentional.

## Before every push

`wrap` and `release` run these steps with [Gitleaks](https://github.com/gitleaks/gitleaks). The commands work in PowerShell and a POSIX shell.

1. Scan the staged changes before committing:

   ```sh
   gitleaks git --redact --staged .
   ```

2. Scan the commits that are not on the remote yet. For the first push, leave out `--log-opts` to scan the whole history:

   ```sh
   gitleaks git --redact --log-opts="origin/develop..develop" .
   ```

3. Read the diff for personal data, private paths, names of private repositories, session content and build artifacts, and check the metadata of new images. A scanner does not find these.

Fix a finding before committing, and never suppress it without review. If it is already in a local commit, ask before rewriting that commit. A secret that was ever pushed is revoked and replaced, not only deleted. In a public repository, nothing is pushed while a finding is open or the scanner is missing; in a private repository, report a missing scanner.

## Audit

Run the full audit before a release, a new public repository or a fork's first export:

1. **Inventory.** `git ls-files` shows the tracked files, `git status --short --ignored` everything else. Every tracked file must be intended; look for local configuration, keys and certificates, archives, executables, logs, databases and symlinks. `.gitignore` does not protect files that are already tracked.
2. **Full scan** of history and working tree:

   ```sh
   gitleaks git --redact .
   gitleaks dir --redact .
   ```

3. **Review.** Read documentation and wiki for personal state. Repeat the audit after every change to the candidate.

A new public history starts from reviewed source; never import or force-push an older history to create it. Binary distribution can carry further obligations, such as providing the source of bundled components; the project documents them in [development](development.md).
