# Pull request criteria

Each phase lands as its own pull request, in order. A phase PR may be merged only when every criterion below holds.
The scripted ones (S) are enforced by `.github/workflows/pr-gate.yml` and `ci.yml`; the others (R) are checked by the
`pr-reviewer` agent, which reports them as the commit status `claude/pr-review`. `main` is protected: the PR, the
`build-test` and `pr-gate` checks and the `claude/pr-review` status are all required.

## Layout
- One branch per phase: `phase-N-<slug>`, one PR per branch.
- Phase PRs are stacked: phase 1 targets `main`; phase N targets the branch of phase N-1 until that one is merged
  (GitHub retargets it to `main` by itself).
- Merge with **merge commits** (squash and rebase are disabled): a squash would make the next stacked PR show the
  previous phase's commits again.
- Merge in phase order. Never merge phase N before N-1.

## Criteria
| id | kind | criterion |
|---|---|---|
| C1 | R | **Scope.** The PR contains only this phase's work: no code, endpoints or tables of a later phase, and nothing from an earlier phase that was not already merged. |
| C2 | R | **Requirements.** Every line of `docs/requirements/NN-phase-*.md` is Done, with code and a test. Anything Partial, Missing or Different is justified by an ADR and flagged for sign-off. |
| C3 | R | **Core rules.** `docs/requirements/00-core-rules.md` and the service-layer rules of `06-database-design.md` that belong to the phase are respected. |
| C4 | S+R | **Schema.** Applied migrations are untouched (S). Entities and queries match the tables, constraints and soft-delete rules; new schema comes only as a new `V<n>__` migration with an ADR (R). |
| C5 | R | **Security.** Every endpoint has an explicit authorization rule tested for each role and for no token; no client-chosen role; secrets, OTPs, codes and tokens hashed, single use, expiring, never logged; same answer for existing and unknown emails; RFC 7807 errors with no stack traces; no medical data leaks across roles. |
| C6 | S+R | **Tests.** CI `build-test` is green (S). The tests really assert what they claim: negative cases, concurrency where the rules need it, each role (R). |
| C7 | S | **No secrets in the repo.** No `.env`, keys or keystores tracked; no secret-looking strings in added lines. |
| C8 | S+R | **Docs.** `docs/decisions.md` records the phase's decisions (S); the phase review report `docs/review/phase-NN-review.md` exists and all its blocking findings are fixed or accepted in writing (S+R); `docs/review/status.json` says `done` and `reviewed` (S). |
| C9 | R | **Run.** The application image builds (CI `build-test` builds it) and the OpenAPI docs list the phase's endpoints. |
| C10 | R | **Open decisions.** Product decisions still waiting for sign-off are listed in the PR description. They do not block the merge unless the review says so. |

## Verdict thresholds
- `claude/pr-review` = **success** when the verdict is APPROVE, or APPROVE WITH FIXES with no High or Medium security
  finding and no requirement marked Missing.
- `claude/pr-review` = **failure** for BLOCK, for any High or Medium security finding left open, for a Missing
  requirement, or when the tests could not be verified.
- The agent never merges. The owner merges after all required checks are green.
