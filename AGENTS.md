# AGENTS.md: SwipeWise app

Repo-specific rules for AI agents working here. The usual working rules apply on top of these: think before
coding, keep changes simple and surgical, and verify before saying done.

## Repo rules

> **Nested repos carry their own rules.** A repo checked out inside this one has its own
> `AGENTS.md`/`CLAUDE.md` with operating rules this file deliberately does not duplicate (its
> pipeline, its commit conventions). **Before doing any work inside a nested
> repo, read that repo's agent file first** — a session started from the outer directory will not
> necessarily have loaded it, and its rules win inside its own tree.

* **Commits are allowed once the gates pass** (`./.claude/quality-check.sh`, `flutter test` on what changed, and the pre-commit hooks — never bypassed), **pushes once Gemini has approved too**. Batch related work into a few meaningful Conventional Commits; don't mix unrelated changes or spam pushes and branches. After pushing, watch the CI run to the end (`gh run watch <id> --exit-status`) and fix forward if it fails. Stop and ask the owner only when something is wrong that you can't fix.
* **Gemini must approve every change before it is pushed, published or released**, however small, fix-forward commits
  included (owner's rule). This is on top of any owner's OK that a rule asks for. Call the `ask_gemini` tool
  without asking the owner: give it the exact final diff and ask for MUST FIX / SHOULD FIX points and a last line
  "APPROVED" or "NOT APPROVED". Check each point; any later edit needs a new approval. Where you disagree, tell it why,
  with evidence; if you can't agree, ask the owner. If it doesn't answer, don't ship, and tell the owner.
* ⚠️ In some repos **a push IS a publish** (a workflow fires on push and rewrites live data). Check `on.push.paths` before pushing — see "Before a commit or publish" below.
* Search with `rg` (ripgrep); use `ast-grep` (`sg`) for structural / AST-aware search and refactors.
* Before committing, run `./.claude/quality-check.sh` — the auto-detected lint/analyze gate. Check only the files you changed where possible.
* Local secrets live outside the repo, in `~/.secrets/swipewise/`: `keys.debug.json` (App Check debug token) and `key.properties` (release signing; see `docs/setup.md`). `keys.free.json` is committed by design. Never commit any other key file.
* Local notes in `analysis/` (git-ignored): before editing `analysis/WALKIN.md`, read and follow the editing rules at its top. Keep it to decisions, open issues, rules, traps and one-line field history; no status tables, change logs, exports, logs or new evaluation files.

## Before a commit or publish

Before a push that publishes, or when the owner says "check the diff before I commit/publish", run a full
pre-publish review (the owner's `prepublish-review` skill, or `/ship-check`). In short, and in this order:

1. **What does a push do?** Read the workflows' `on.push.paths`; a matching diff is a release review. Check
   that each changed file is inside the path filter of the guard meant to check it.
2. **Run every gate locally:** `./.claude/quality-check.sh`, tests, `tool/verify_release_apk.py` for releases.
3. **Prove "pre-existing"** at clean `HEAD` (a throwaway worktree) before blaming old code.
4. **Count, don't trust:** check every "all N are X" or "currently the default" claim in nearby docs.
5. **Tests must be able to fail:** mutate the covered code once, confirm the failure, restore it.
6. **Guards fail loudly** when they can't run; no fixed-date fixtures against time-window code.
7. **Deletions and two-layer config:** nothing still routes through a deleted file; check both layers.
8. **Public-repo hygiene on added lines:** no secrets; no private repo or service names (use the public
   alias "backend engine" / "engine"); no debug leftovers or machine-local paths.
9. **Report** what you fixed, what needs the owner's decision, and what you checked and cleared. If nothing
   needs a decision and Gemini has approved, go ahead and commit and push.
