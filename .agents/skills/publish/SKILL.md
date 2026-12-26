---
name: publish
description: Distribute an already-tagged release (v<version>) to one or more external targets defined in .wiki/development.md#publish (automated CLI deploys/uploads or guided manual checklists), with explicit confirmation before every external or irreversible action. Use when the user invokes /publish or $publish (optionally with target and/or version) or asks to publish or deploy a release.
---

# Publish

Make an already-tagged release (`v<version>`) publicly or externally available through the targets defined by the project. `AGENTS.md`, `PROJECT_GUIDE.md` and `.wiki/publication-checks.md` take precedence over these steps.

## Workflow

1. **Verify the tagged release.** Ensure `AGENTS.md` and `PROJECT_GUIDE.md` rules are active. Read `.wiki/development.md` (section `Publish`), `.wiki/publication-checks.md`, and `.agents/extensions/publish.md` if present. Identify `v<version>` (from the argument or the latest tag on `main`) and verify the tag exists on `main` and matches the artifacts to be published. **Never publish an untagged, dirty or unverified state.**
2. **Select target(s).** Read the publish targets from `.wiki/development.md#publish` (e.g., GitHub Release, website deploy, package registry, app store, media distributor).
   - If the user named a target (`/publish <target>`), scope strictly to that target.
   - If multiple targets exist and none was specified, list them and ask which target(s) to publish before doing anything.
   - If no publish procedure is documented for the requested target, stop, ask how it should be published, and offer to document it in `.wiki/development.md#publish`.
3. **Pre-flight and explicit confirmation gate (per target).** Before every external or irreversible action, present:
   - Target version/tag (`v<version>`) and destination channel or URL.
   - Exact artifacts, files or listing texts to upload/submit (verified free of secrets or credentials).
   - Exact commands to run (for automated targets) **or** the step-by-step checklist with copy-ready inputs (for manual targets).
   - Wait for explicit user confirmation for that target.
4. **Execute or guide.**
   - *Automated target (CLI/API):* run only the confirmed command(s) and capture output and resulting URLs.
   - *Manual target (web console, app store, distributor):* guide the user step by step with copy-ready texts, metadata and artifact paths (from `.wiki/development.md#publish` and any enabled module pages such as store listings), and wait for confirmation when done.
   - Apply any project-specific additions from `.agents/extensions/publish.md`.
5. **Post-publish verification and optional follow-up.** Run any post-publish check documented in `.wiki/development.md#publish` (e.g. verifying a live URL or release assets). If content published from `main` needs post-release links (such as download links pointing to the finished release assets), propose a `Follow-up <version>: <change>` pull request per `.wiki/repository-rules.md#branches-and-releases` and wait for explicit approval.
6. **Report.** Summarize published targets, live URLs/results, remaining unpublished targets, and any follow-up actions.

## Safety

- Preparing or tagging a release never grants permission to publish.
- Never bypass per-target confirmation, publish unverified artifacts, or expose signing keys or credentials.
