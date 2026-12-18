#!/usr/bin/env python3
"""Stop hook: when a phase is marked done and not yet reviewed, ask Claude to run the reviewer subagent once."""
import json, os, sys

try:
    data = json.load(sys.stdin)
except Exception:
    sys.exit(0)

# Never loop: if this stop was already caused by a hook, let it end.
if data.get("stop_hook_active"):
    sys.exit(0)

root = os.environ.get("CLAUDE_PROJECT_DIR", os.getcwd())
status_path = os.path.join(root, "docs", "review", "status.json")
if not os.path.exists(status_path):
    sys.exit(0)

try:
    with open(status_path, encoding="utf-8") as f:
        s = json.load(f)
except Exception:
    sys.exit(0)

if s.get("state") != "done" or s.get("reviewed") is True:
    sys.exit(0)

phase = str(s.get("phase", "?"))
phase_file = s.get("phase_file", "")
report = f"docs/review/phase-{phase}-review.md"

reason = (
    f"Phase {phase} is marked done and has not been reviewed. Do these steps in order:\n"
    f"1. Invoke the `reviewer` subagent. Tell it: review phase {phase} against docs/requirements/00-core-rules.md, "
    f"docs/requirements/06-database-design.md, the V1..V5 migrations in src/main/resources/db/migration/, {phase_file}, docs/decisions.md and your phase report. "
    f"It must verify in code and run the tests, and must not edit anything.\n"
    f"2. Save the reviewer's report unchanged to {report}.\n"
    f"3. Set \"reviewed\": true in docs/review/status.json.\n"
    f"4. Reply to me with only the Verdict line and the Fix list, and the path of the report. "
    f"Do NOT fix anything yourself. Wait for my decision."
)
print(json.dumps({"decision": "block", "reason": reason}))
sys.exit(0)
