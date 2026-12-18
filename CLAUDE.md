## Review workflow
- When you finish a phase, update `docs/review/status.json`: set `phase`, `phase_file`, `state` to "done", and `reviewed` to false. Then stop.
- A Stop hook will then ask you to run the `reviewer` subagent and save its report to `docs/review/phase-XX-review.md`.
- Never fix review findings on your own. Wait for my decision.
- Never mark a phase done while tests fail.
