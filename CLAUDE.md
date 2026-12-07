# CLAUDE.md

## How to work in this repo

- **Opus is the orchestrator/architect only.** It plans, decides, breaks work into tasks, reviews results and talks to the user. It does not write the implementation itself.
- **Implementation goes to subagents** via the Agent tool:
  - `model: "sonnet"` for writing code, refactors, code review.
  - `model: "haiku"` for simple mechanical work: watching CI (`gh run watch`), fetching logs, small lookups.
- Give each agent a self-contained prompt (files, intended behavior, constraints such as backwards compatibility of `entries.txt`/prefs/CSV), and have it report back. Opus verifies before reporting to the user.
- There is no Android SDK in the cloud container; CI (`Build APK` workflow) is the compile check after each push.
- Subagents implement directly; they do not delegate further. CI failures from Maven Central 429 rate limiting are not code errors: `gh run rerun <id>`.

## UX principles

The user lives with ADHD and anxiety. Every change must keep the app low-friction and predictable:

- **Minimal taps.** The common path is one tap. Prefill from the last value; carry state over until the user changes it.
- **No interruptions.** No confirm dialogs, extra prompts or pop-ups. Make actions reversible instead (one tap plus an Undo snackbar).
- **Predictable.** Fixed order of rows and controls, no layout jumps, no reordering on change. Labels say exactly what will happen.
- **Plain words.** Insights state conclusions in short sentences, only when the data supports them. No em dashes in UI text.
