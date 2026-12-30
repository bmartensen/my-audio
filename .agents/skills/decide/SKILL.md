---
name: decide
description: Interview the user to settle product or architectural decisions on a named question. Use when the user invokes /decide or $decide with a topic (e.g. "$decide how should sync work") or asks to be interviewed to settle a decision. Builds a grounded overview, asks focused radio/checkbox questions with recommended options first, records durable decisions in .wiki/ and opens execution-ready GitHub issues.
---

# Decide

The argument names the question. If none is given, ask for it in one sentence and wait. Answer in the user's language; record repository outcomes in English.

## 1. Overview (read-only)

1. Read `PROJECT_GUIDE.md` (and `AGENTS.md` if not already in context), wiki pages relevant to the question (`.wiki/app-requirements.md`, `.wiki/decisions.md`, `.wiki/current-work.md`, technical pages as needed), and `.agents/extensions/decide.md` if present. Search open issues on the topic (`gh issue list --search <terms>`) when `gh` is available.
2. Inspect code only as far as needed to know what exists and what options cost.
3. Research comparable products or established standards **only** when external UX or technology choices genuinely benefit from it. Keep facts and assumptions distinct.
4. Do not edit files, build, change Git state or touch issues in this phase.

Give a concise briefing (at most ~10 lines): current state, constraints, findings, and the key decisions to make (most consequential first).

## 2. Decision Rounds

- Prefer the client's structured question tool when available. Otherwise use compact Markdown radio `(a)` (single choice) or checkbox `[ ] (a)` (multiple choices) lists so the user can answer compactly (e.g. `1a, 2a+b`).
- Ask at most 4 questions per round, each with 2–4 options and one short trade-off per option.
- List recommended option(s) first and mark them with a localized `(recommended)` label. Mention once that free-text answers are welcome.
- Decide obvious defaults yourself and state them in the summary instead of asking. Match depth to scope: one round is enough for small, clear questions. Adapt later rounds to answers and stop once settled or when the user wants to stop.

## 3. Record and Close

- Summarize agreed decisions, open points and deliberately deferred options.
- **Wiki-first:** update agreed scope in `.wiki/app-requirements.md` and terse durable decisions with rationale in the newest dated group of `.wiki/decisions.md` (create today's group if needed); fold or remove superseded entries and answered questions. Follow `.wiki/repository-rules.md#wiki-pages` for every page you add or change.
- **Execution-ready GitHub issues (`gh issue create`):** open one issue per independently deliverable change worth tracking (never a test-only task), using labels from `.wiki/repository-rules.md#issues` and `PROJECT_GUIDE.md` plus the agreed milestone. Each issue states **Goal**, **References** (links to requirements/decisions instead of repeating them), **Scope** (in-scope / out-of-scope) and **Acceptance criteria** so any contributor or assistant can implement it without guessing. Update existing issues instead of duplicating; close obsolete ones with a short reason. Keep private content out of public issues.
- Apply any project-specific additions from `.agents/extensions/decide.md`. Do not implement, commit or push from `decide`; offer to continue with `ticket #<n>`.
