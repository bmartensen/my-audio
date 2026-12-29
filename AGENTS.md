# Agents Policy

Shared policy of the [harness](.agents/harness.md). Read `PROJECT_GUIDE.md` before working; it holds project rules, enabled modules and deviations.

## Orientation and Skills
Check the Git state, then read only the wiki pages (index: `.wiki/index.md`) and issues the task needs. Workflows live in `.agents/skills/<name>/SKILL.md`; read the file in full when its case applies.

| Skill | Use when |
|---|---|
| `ticket` | A bug or feature is to be tracked and implemented, or the user asks what is open |
| `decide` | Product direction or architecture is open |
| `wrap` | The user asks to commit, save or push |
| `release` | Only when the user calls it by name to release or publish a version |

## Git and Safety
- **Permission:** Never commit, push, release or publish on your own initiative. Calling `wrap`, or an explicit request, authorizes one commit and push; finishing work or "ok" does not.
- **Branches:** Work lands on `develop`. `main` holds released versions and changes only through release pull requests; never commit to or push it directly.
- **Worktrees:** Allowed for parallel tickets, never required. Only one assistant works in a checkout at a time. Ticket branches stay local; `wrap` merges and removes them.
- **Before every push:** Run the [secret scan and review](.wiki/publication-checks.md#before-every-push) and check every push URL (`git remote get-url --push --all <remote>`) against the intended destination.
- **Private data:** Never version or post in issues any keys, credentials, personal data, local configuration, build artifacts or session transcripts.

## Wiki and Issues
- `.wiki/` describes the current product, agreed behavior and decisions still in force, never personal test runs or devices. Open work lives only in GitHub Issues, user-visible history in `CHANGELOG.md`.
- **Format:** the wiki is an Open Knowledge Format bundle. Pages start with front matter and are listed in the index ([wiki pages](.wiki/repository-rules.md#wiki-pages)).
- **Ticket first:** Larger changes (behavior, dependencies, data formats, build or release, several modules) start from an issue. Small fixes need none.

## Working Style
- Keep changes small, preserve unrelated user changes, and report verification with its exact scope. Commands are in `.wiki/development.md`.
- Write repository content in English, except deliberate localizations; conversations may use any language. Write short, plain prose about what is present, and leave out minor refinements.
- Credit third-party work and keep its license notices ([collaboration](.wiki/collaboration.md)). Add no assistant or model credits to code, docs or commits.
- Harness-owned files are listed in `.agents/harness.md`. Do not edit them in adopting repositories; propose changes in the harness repository.
