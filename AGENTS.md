# Agents Policy

Shared core policy of the [harness](.agents/harness.md); project specifics, enabled harness modules and explicit deviations live in `PROJECT_GUIDE.md` (read it before working). Project knowledge lives in `.wiki/` (start at `.wiki/README.md`), open work in GitHub Issues.

## Git, Branches and Safety
- **Branches:** `develop` is the default working branch; all work and contributor PRs land there (no feature branches unless `PROJECT_GUIDE.md` says otherwise). `main` holds released versions only and changes solely via `Release <version>` or `Follow-up <version>: <change>` merge-commit PRs (`.wiki/repository-rules.md`). Every project has a version. Never commit to or push `main` directly.
- **Explicit save & push:** Never commit, push, release or publish on your own initiative. `wrap` or an explicit request authorizes one commit/push; finishing work or "ok" does not. Before any push, verify every push URL of the remote (`git remote get-url --push --all <remote>`) against the intended destination and any push owners in `PROJECT_GUIDE.md`. Forks are supported.
- **No secrets or private data:** Never version signing keys, credentials, tokens, local configs, build artifacts, personal data or session transcripts. Preparing files does not authorize publishing; audit with `.wiki/publication-checks.md` before publishing source.

## Wiki-First and Issues
- **Single sources:** `.wiki/` holds current product state, agreed behavior (`app-requirements.md`) and durable decisions (`decisions.md`, newest dated group first, terse); GitHub Issues hold open work — never a wiki backlog. User-visible version history goes in `CHANGELOG.md`.
- **Public wiki:** Describe the product and repository, never contributors' personal test runs, devices, installations or session logs.
- **Ticket first:** Larger changes (new/changed behavior, dependencies/licenses, data format, build/release or cross-module work) start from a GitHub issue; close with `Closes #<n>` on `develop`. Small fixes (typos, wording, minor polish, one-liners) need no issue.

## Collaboration, Language and Engineering
- **Respect & credit:** Follow `.wiki/collaboration.md`. Credit third-party work, preserve copyright/license notices and update license inventories alongside changes.
- **Human responsibility:** Assistants are tools; keep code, docs and commit messages free of agent/model authorship credits or trailers.
- **Language:** Conversations may be in any language; keep code comments, docs, wiki, skills and commit messages in English (preserving deliberate product localizations and upstream notices).
- **Engineering:** Keep changes small and intentional; preserve unrelated user changes. Solve the stated problem directly without speculative abstractions or dead fallbacks; comments explain *why*, not *what*. Build, test, release and publish steps live in `.wiki/development.md` (do not assume tools on PATH or workstation paths). Report verification with its exact scope.
- **Documentation discipline:** Write short, complete, plain prose at the reader's level. Describe what is present rather than what is absent or what changed in minor polish; omit implementation details and small refinements that do not matter for the bigger picture.

## Harness, Skills and Extensibility
- **Skills:** Canonical workflows live in `.agents/skills/` (`start`, `decide`, `wrap`, `release`, `publish`); client entrypoints only delegate (`.agents/README.md`).
- **Ownership:** Harness-owned Core and enabled module files are listed in `.agents/harness.md`; never edit them locally in adopting repositories (propose improvements in the harness repo). Project-owned files (`PROJECT_GUIDE.md`, `.wiki/development.md`, `.agents/extensions/<skill>.md`, custom skills) are never overwritten by updates.
