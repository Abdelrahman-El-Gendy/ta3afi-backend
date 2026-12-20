#!/usr/bin/env bash
# Scripted merge gate for pull requests: the rules that can be checked without reading code.
# The reading part (requirements, security, test quality) is done by the `pr-reviewer` agent
# against docs/review/pr-criteria.md and reported as the commit status `claude/pr-review`.
# Env: BASE_REF (target branch), HEAD_REF (source branch).
set -uo pipefail

base="origin/${BASE_REF:?}"
head_ref="${HEAD_REF:?}"
fail=0
err() { echo "::error::$1"; fail=1; }
ok() { echo "ok: $1"; }

# --- Rules for every pull request ---------------------------------------------------------------------------------

forbidden=$(git ls-files | grep -E '(^|/)\.env$|\.(pem|p12|jks)$|(^|/)id_rsa$' || true)
[ -z "$forbidden" ] && ok "no .env, key or keystore files are tracked" || err "tracked secret-like files: $forbidden"

# Added lines only, so old text is never re-reported.
hits=$(git diff "$base"...HEAD -U0 | grep -E '^\+' | grep -vE '^\+\+\+' \
  | grep -E 'AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY|ghp_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{30,}|sk-[A-Za-z0-9]{32,}|xox[bp]-[A-Za-z0-9-]{10,}|AIza[0-9A-Za-z_-]{30,}' || true)
[ -z "$hits" ] && ok "no secret-looking strings in added lines" || err "secret-looking strings in added lines (values hidden); inspect the diff"

# An applied Flyway migration is never edited, renamed or deleted; new versions may be added.
changed=$(git diff --name-status "$base"...HEAD -- src/main/resources/db/migration | grep -vE '^A\s' || true)
[ -z "$changed" ] && ok "no existing migration was modified, renamed or deleted" || err "applied migrations must never change:\n$changed"

# --- Rules for phase pull requests (branch phase-N-...) -----------------------------------------------------------

if [[ "$head_ref" =~ ^phase-([0-9]+)- ]]; then
  p=$(printf '%02d' "$((10#${BASH_REMATCH[1]}))")
  echo "Phase pull request: phase $p"

  ls docs/requirements/${p}-phase-*.md >/dev/null 2>&1 && ok "requirement file for phase $p exists" || err "no docs/requirements/${p}-phase-*.md"
  [ -f "docs/review/phase-${p}-review.md" ] && ok "review report phase-${p}-review.md is present" || err "missing docs/review/phase-${p}-review.md (run the reviewer before opening the PR)"

  if [ -f docs/review/status.json ]; then
    if jq -e --arg p "$p" '.phase == $p and .state == "done" and .reviewed == true' docs/review/status.json >/dev/null; then
      ok "docs/review/status.json: phase $p done and reviewed"
    else
      err "docs/review/status.json must say phase \"$p\", state \"done\", reviewed true"
    fi
  fi

  git diff --name-only "$base"...HEAD | grep -qx 'docs/decisions.md' && ok "docs/decisions.md was updated" || err "docs/decisions.md has no change in this PR (record the phase's decisions)"
  git diff --name-only "$base"...HEAD | grep -q '^src/test/' && ok "the PR adds or changes tests" || err "no test files changed in a phase PR"
else
  echo "Not a phase branch (phase-N-...): only the general rules apply."
fi

exit $fail
