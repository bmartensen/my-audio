# Shared skills

`AGENTS.md` is the shared Core policy and `PROJECT_GUIDE.md` holds project specifics, enabled optional modules and explicit deviations (`CLAUDE.md` and `GEMINI.md` import both). `.wiki/` is the project memory, `.wiki/development.md` holds project `Checks`, `Release` and `Publish` runbooks, and `.agents/skills/<name>/SKILL.md` holds the canonical workflows. Optional project-owned skill hooks live in `.agents/extensions/<skill>.md`. Version and ownership: [harness](harness.md).

| Client | Policy | Skill discovery | Invocation |
|---|---|---|---|
| Antigravity | Reads `AGENTS.md` directly (plus `PROJECT_GUIDE.md`) | `.agents/skills/` | `/start`, `/decide <question>`, `/wrap`, `/release`, `/publish` |
| Gemini CLI | `GEMINI.md` imports `AGENTS.md` and `PROJECT_GUIDE.md` | `.agents/skills/` (workspace alias) | Ask for the skill by name; `/skills list` shows discovery |
| OpenAI Codex | Reads `AGENTS.md` directly (plus `PROJECT_GUIDE.md`) | `.agents/skills/` | `$start`, `$decide <question>`, `$wrap`, `$release`, `$publish` or `/skills` |
| Claude Code | `CLAUDE.md` imports `AGENTS.md` and `PROJECT_GUIDE.md` | `.claude/skills/` adapters delegate here | `/start`, `/decide <question>`, `/wrap`, `/release`, `/publish` |
| Other clients | Read `AGENTS.md` and `PROJECT_GUIDE.md` explicitly | — | Read and follow the desired `SKILL.md` |

Claude Code adapters repeat the canonical `name` and `description`; update them when a description changes. No symlinks, credentials or global configuration are required.

| Skill | Does | Does not |
|---|---|---|
| `start` | Gives a compact delta briefing (Git state, open PRs/issues, focus) or orients on a specific `#issue`/topic | Recite static boilerplate, edit files or change issues |
| `decide` | Investigates a named question, interviews concisely, records decisions in `.wiki/` and opens execution-ready issues | Implement, commit or push |
| `wrap` | Verifies and saves work on `develop` proportionally (full wrap or `/wrap checkpoint`), pushing only if authorized | Commit to `main`, open release PRs or override no-commit/no-push instructions |
| `release` | Prepares version, changelog, wiki and release artifacts on `develop`, runs checks, merges `Release <version>` into `main`, tags `v<version>` and syncs back into `develop` (with explicit confirmation gates) | Upload or publish anything externally |
| `publish` | Distributes an already-tagged `v<version>` to project-defined targets in `.wiki/development.md#publish` (CLI commands or guided manual checklists), with explicit confirmation before every external action | Publish untagged/unverified work or bypass confirmation |

Discovery paths were verified against client documentation: [Antigravity skills](https://antigravity.google/docs/skills), [Antigravity rules](https://antigravity.google/docs/rules), [Gemini CLI skills](https://geminicli.com/docs/cli/skills/), [Gemini CLI context](https://geminicli.com/docs/cli/gemini-md/), [Codex skills](https://developers.openai.com/codex/skills). Problems found in use become issues in the harness repository.
