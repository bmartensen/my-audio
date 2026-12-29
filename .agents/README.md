# Shared skills

`AGENTS.md` is the shared policy and says when each skill applies; `PROJECT_GUIDE.md` holds project specifics. The canonical workflows are in `.agents/skills/<name>/SKILL.md`, project-owned additions in `.agents/extensions/<skill>.md`. Version and ownership: [harness](harness.md).

| Client | Policy | Skill discovery | Invocation |
|---|---|---|---|
| Claude Code | `CLAUDE.md` imports `AGENTS.md` and `PROJECT_GUIDE.md` | `.claude/skills/` adapters delegate here | `/ticket`, `/decide`, `/wrap`, `/release` |
| OpenAI Codex | Reads `AGENTS.md` | `.agents/skills/` | `$ticket`, `$decide`, `$wrap`, `$release` or `/skills` |
| Antigravity | Reads `AGENTS.md` | `.agents/skills/` | `/ticket`, `/decide`, `/wrap`, `/release` |
| Other clients | Read `AGENTS.md` explicitly | — | Read and follow the desired `SKILL.md` |

| Skill | Does | Does not |
|---|---|---|
| `ticket` | Creates or picks up an issue, implements it locally (optionally in a worktree) and verifies it; alone, lists open work | Commit or push |
| `decide` | Investigates a question, interviews concisely, records decisions in `.wiki/` and opens issues | Implement, commit or push |
| `wrap` | Verifies, scans, commits and pushes `develop`; merges and removes ticket worktrees | Touch `main` or release |
| `release` | Prepares and tags a version, then offers the project's publish targets, each with its own confirmation | Start without an explicit call |

`release` never starts on its own: `disable-model-invocation` in the Claude Code adapter and `agents/openai.yaml` for Codex block it. Antigravity documents no such setting, so there the rule in `AGENTS.md` applies.

Claude Code adapters repeat the canonical `name` and `description`; update them together. `CLAUDE.md` stays because Claude Code cannot read `AGENTS.md` directly in every session.

Client documentation: [Claude Code memory](https://code.claude.com/docs/en/memory) and [skills](https://code.claude.com/docs/en/skills), [Codex AGENTS.md](https://developers.openai.com/codex/guides/agents-md) and [skills](https://learn.chatgpt.com/docs/build-skills), [Antigravity rules](https://antigravity.google/docs/rules) and [skills](https://antigravity.google/docs/skills). Problems found in use become issues in the harness repository.
