**Verdict: APPROVE WITH FIXES**

The phase 02 flows are built, the V1..V5 migrations are untouched, and all 51 tests pass on a real Postgres and Redis. Verification data (OTPs, invitation codes, refresh tokens and QR tokens) is stored only as keyed hashes. There are no High findings, but four Medium issues should be fixed before phase 03: signup reveals which emails exist, a suspended or removed manager keeps full rights for up to 15 minutes, old refresh tokens are effectively never cleaned up, and an assistant's approval can get stuck.

**Test run.** The first runs failed because the test process could not find Docker; nothing was wrong with the code. Docker here runs through Colima. I reran with `DOCKER_HOST=unix:///Users/abdelrahmanelgendy/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock TESTCONTAINERS_RYUK_DISABLED=true ./gradlew test --rerun`, outside the sandbox, and it was green: 51 tests, 0 failures, 19 of them in the four new `src/test/kotlin/com/ta3afi/auth/*` classes. Nothing secret appeared in the test log.

---

### Done correctly
- **Schema unchanged.** `git log -- src/main/resources/db` shows only f2ec22a and there are no working-tree changes. Hibernate's schema check passed against Postgres 16 in the tests.
- **Signup can never pick a role.**
  - `PatientSignupRequest` has no role field (`/Users/abdelrahmanelgendy/AndroidStudioProjects/KMP/Ta3afi/Ta3afi-Backend/Ta3afi-Backend-App/src/main/kotlin/com/ta3afi/auth/AuthDto.kt:18-31`).
  - Staff role and branch come from the invitation (`AuthService.kt:83-90`).
  - Creating an invitation rejects MANAGER and PATIENT (`InvitationService.kt:43`); test `StaffOnboardingTest.invitation role validation`.
  - A `role:MANAGER` field in a patient signup is ignored (`PatientAuthFlowTest:30-33`). Design rule 13 is met.
- **Keyed hashing.** `HashService.kt` (HMAC-SHA256 with a key of at least 32 characters) is used for OTPs (`OtpService.kt:28`), invitation codes (`InvitationService.kt:64`), refresh tokens (`TokenService.kt:79`) and QR tokens (`QrService.kt:41`). Tests check that the plain value is not in the database (`StaffOnboardingTest:69`, `PatientAuthFlowTest:66`, `ManagementAndPermissionsTest:104`).
- **OTP.** 8 characters with no look-alike letters, stored in Redis under `otp:{userId}:{purpose}` with a TTL, 5 attempts, deleted on success (`OtpService.kt:26-45`). Tests: `too many wrong OTPs destroy the code`, single use at `PatientAuthFlowTest:48`.
- **Invitations.** Single use (the row is locked while it is checked and marked used, `Invitation.kt:38`), expiring (`isOpen`), bound to the email (`AuthService.kt:84`), revocable (`InvitationService.kt:80-89`); used ones cannot be revoked. Tests are in `StaffOnboardingTest`.
- **Refresh tokens.** A new token is issued on every refresh, and reusing an old one revokes the whole family (`TokenService.kt:38-52`); there is a test at `PatientAuthFlowTest:59-63`. Suspending a user revokes their sessions (`UserAdminService.kt:70`); test `suspend ends sessions...`.
- **Staff states.** PENDING, then APPROVED, then VERIFIED, with an emailed link that carries the OTP (`ApprovalService.kt:71-90`). A decline needs a reason (`DeclineRequest` plus the database CHECK). Tests `doctor invitation...` and `decline needs a reason...`.
- **One assistant per doctor (design rule 2)** is checked at `AssistantLinkService.kt:53`; test `assistant invited for a doctor is linked on approval...`.
- **Profile rows (design rule 1) at signup:** patients get only `patient_profiles` (`AuthService.kt:72`), staff get only `staff_profiles` (`AuthService.kt:92`).
- **Permissions.** Checked by the custom `PermissionEvaluator`, which reads the database on every call, so a revoke takes effect at once (`Ta3afiPermissionEvaluator.kt`); test `granted permissions work...`.
- **Scheduled jobs** run under ShedLock (`AuthJobs.kt:19-32`).
- **Audit rows** for approve, decline, invite, revoke, promote, suspend, remove, grant and link. `AuditAspect.kt` stores no method arguments, so the password in create-manager never reaches `audit_log`.
- **Logs** contain no OTPs, codes or tokens. The mail failure log prints only the exception class (`NotificationInbox.kt:27`) and the fake push hides the device token.
- **Errors** use RFC 7807 everywhere; the catch-all hides internals (`GlobalExceptionHandler.kt:84-89`). English and Arabic message keys match one to one.
- **`HASH_KEY`** is required in docker-compose and blocked by `StartupGuard` if it still holds the placeholder.

### Missing or different
| requirement | status | evidence | suggested fix |
|---|---|---|---|
| "Every user gets a QR identifier at signup" | Different | ADR-020; `MeController.kt:22-24` issues QR tokens only when asked | Get product sign-off on ADR-020, or create the first QR row at signup / first login. |
| Manager gets a **push** for each pending request | Partial | `AuthService.kt:103-105` writes the inbox row and pushes to `device_tokens`, but nothing in the code writes `device_tokens` (a grep found no endpoint), so a push can never be sent. The test only checks the inbox row (`StaffOnboardingTest:86`) | Add `POST/DELETE /api/v1/me/devices`, plus a test that captures the push. |
| Doctor signup with "one or more specialties" | Partial | Specialty IDs are required (`AuthService.kt:109-117`), but no endpoint lists the specialties, so the app cannot know the IDs | Add a public, read-only `GET /api/v1/specialties`. |
| Design rule 1 (`staff_profiles` only for DOCTOR/ASSISTANT, `patient_profiles` only for PATIENT) | Different | ADR-021 keeps profile rows on promotion; `UserAdminService.kt:56-61` also lets a **PATIENT** be promoted to MANAGER | Allow promotion only from DOCTOR/ASSISTANT; record that ADR-021 bends rule 1 and get it signed off (or move the profile into history). |
| Assistant linked on approval to the invited doctor | Partial | `ApprovalService.kt:78-82`: if the doctor got another assistant, or was removed or suspended since the invitation, `link` or `inMyBranch` throws 409/404 and the assistant can never be approved | Approve without the link when it fails, tell the manager, and test it. |
| Manager promotes users / adds managers | Partial | A promoted doctor keeps an active `doctor_assistants` row and grants in `user_permissions` (`UserAdminService.kt:56-61`) | On promotion, unlink assistant links and revoke the user's grants. |
| "Clean up expired refresh tokens" | Partial (bug) | `RefreshToken.kt:42-47` deletes only rows that no other row points to. In a rotation chain t1→t2→t3 only the oldest row qualifies per run, so **one token per family per day** is removed while active users create about 96 a day. The table grows without bound. The test (`ManagementAndPermissionsTest:135-139`) uses unrelated tokens, not a chain | In the same transaction, first set `replaced_by_id = NULL` on expired rows, then delete; add a chained test. |
| `@PreAuthorize` on every endpoint (core rules section 3) | Partial | `AuthController.kt` has none; it relies only on `permitAll` in `SecurityConfig.kt:54` | Add `@PreAuthorize("permitAll()")` to `AuthController` so the rule is explicit. |
| Paginated lists | Partial (low) | `/api/v1/permissions` and `/users/{id}/permissions` return plain lists | Fine for small lookups; add a one-line note in the ADRs. |

### Security findings
| severity | issue | evidence | fix |
|---|---|---|---|
| Medium | Patient signup reveals whether an email exists | `AuthService.kt:120` throws 409 `email-taken`, and the test locks this in (`PatientAuthFlowTest:78-79`) | Always return the same 201/202. If the email exists, send the owner an "already registered" email instead. |
| Medium | Anyone can lock any account, and the lock reveals that the account exists | `AuthService.kt:166` answers 403 `account-locked` before checking the password, while unknown emails get 401. Five wrong passwords lock an account for 15 minutes, and the per-account limit (10 per 15 minutes) lets an attacker keep it locked | Check the password first or answer locked accounts with 401 `invalid-credentials`; consider growing delays instead of a hard lock. |
| Medium | A suspended or removed manager keeps manager rights for up to 15 minutes | `CurrentUserService.kt:14` checks only `deletedAt`, not status. `Ta3afiPermissionEvaluator.kt:33` trusts the MANAGER role in the token. A suspended manager can still invite, approve and grant permissions until the token expires | In `CurrentUserService.user()`, require status VERIFIED (401 otherwise). Have the evaluator load the user and check status and deletion. |
| Low | A manager can read the permissions of a user in another branch | `PermissionController.kt:32-35` calls `service.granted(userId)` without `inMyBranch` | Call `current.inMyBranch(userId)` first. |
| Low | Per-IP limits will hit every client at once behind a proxy | `ClientIp.kt` uses `remoteAddr`. `server.forward-headers-strategy` is set in no profile (grep of `application*.yml`) | Set it in staging and prod, as ADR-023 itself says. |
| Low | A race can give one doctor two assistants | `AssistantLinkService.kt:53-56` checks then inserts with no lock; the database index protects only the assistant side | Lock the doctor's user row (`SELECT ... FOR UPDATE`) before the check. |
| Low | `refresh` and `logout` have no rate limit | `AuthController.kt:45-52` | Add a per-IP limit. |
| Low | OTP verify answers 429 `otp-attempts` only for accounts that exist and have a code | `OtpService.kt:38-40` vs `AuthService.kt:141-143` | Return 400 `invalid-otp` in both cases. |
| Low | `refresh_tokens.ip_address` is never filled; audit `details` is always `{}` | `RefreshToken.kt` maps no `ip_address` column; `AuditAspect.kt:36` | Record the IP; add before/after details for approvals, role changes and grants. |
| Low | Password rules disagree | The seed requires at least 12 characters (`ManagerSeedIntegrationTest`); create-manager and signup accept 10 (`UserController.kt:29`, `AuthDto.kt:21`) | Use one shared constant, at least 12 for managers. |

No hardcoded secrets were found: `hash-key: ${HASH_KEY}` has no default, and `.env.example` holds placeholders only.

### Test gaps
- **The role matrix is weak:** `SecurityMatrixTest:68` only checks that an allowed role does not get 403, so a 401 or 500 would also pass. Assert a status in {200, 201, 204, 400, 404, 409}.
- **Staff signup with a `role` field** in the body is never tested. The comment at `SecurityMatrixTest:79` says it is, but only a patient signup is sent.
- **Rate limits:** only login per IP is tested (`PatientAuthFlowTest:115`). Signup, staff signup, OTP verify and resend, invitation create, and every per-account limit are untested.
- **Push to managers:** no test captures it (`PushSender` is not faked in `TestBeans.kt`).
- **Cross-branch checks:** missing for invitation revoke, approve/decline, permission grant and assistant link (only suspend and QR are covered).
- **Assistant approval** when the invited doctor already has an assistant or was removed: untested.
- **Suspended manager** still using a valid access token: untested.
- **Refresh-token cleanup** with chains: untested, and the bug above shows it is needed.
- **Logs and error bodies** are never searched for OTPs or codes by any test (only the old 500 probe at `FoundationHardeningTest:85`).
- **Revoking an expired invitation** and **resend-otp for an unknown email** (should be 202): untested.

### Could not verify
- **`docker compose up` running the full system:** I did not start containers (read-only scope).
- **That the migrations are byte-identical to the original design folder:** only the copy under `src/main/resources/db/migration` is in the repo. Git shows it unchanged since phase 1.
- **The full OpenAPI output for phase 2 endpoints:** the only OpenAPI test covers `/branches` (`FoundationHardeningTest:91`). Controllers do carry `@Operation` and `@Tag`.
- **CI:** there is no remote, so the workflow has never run (as `docs/decisions.md` also notes).
- **Testcontainers under Colima:** tests need `DOCKER_HOST` and the socket override, and the README (line 26) does not say so.

### ADRs
| ADR | Agree? | Bends a product decision? |
|---|---|---|
| 015 HMAC hashing | Yes | No |
| 016 Opaque rotating refresh tokens | Yes | No, but its "15-minute window" is the root of the suspended-manager finding |
| 017 OTP in Redis, 8 characters, 10 minutes, 5 attempts | Yes | No; the "expire OTPs" job is covered by the Redis expiry |
| 018 Staff verify after approval | Yes | No; matches the phase file |
| 019 Permissions checked in the database | Yes, but the manager shortcut trusts the token claim | No |
| 020 QR tokens on demand | Reasonable | **Yes**, the phase file says QR at signup; needs product sign-off |
| 021 Promotion keeps profile rows | No | **Yes**, it breaks design rule 1 and also allows a patient to be promoted |
| 022 Soft delete frees the email | Yes | No; matches the schema |
| 023 Client IP is the peer address | Yes | No, but the proxy setting it calls for is not configured anywhere |

### Fix list for the implementer
1. Make patient signup return the same response whether or not the email exists (`AuthService.kt:119-126` for the patient path), email the existing owner instead, and update `PatientAuthFlowTest:78-79`.
2. In `AuthService.login`, check the password before revealing a lock and answer locked accounts with 401 `invalid-credentials` (`AuthService.kt:166`).
3. Make `CurrentUserService.user()` require status VERIFIED, and make `Ta3afiPermissionEvaluator` load the user and refuse suspended or deleted accounts, including managers. Add a test showing a suspended manager's token is refused.
4. Fix `RefreshTokenRepository.deleteExpired`: in one transaction, null `replaced_by_id` on expired rows, then delete them. Add a test with a 3-token rotation chain.
5. In `ApprovalService.approve`, approve even when linking to the invited doctor fails (doctor taken, removed or not VERIFIED), tell the manager, and test it.
6. Add device-token registration (`POST/DELETE /api/v1/me/devices` writing `device_tokens`), plus a test with a captured `PushSender` showing managers get a push on staff signup.
7. Add a public `GET /api/v1/specialties` (active only) and include it in the security matrix.
8. Restrict promotion to DOCTOR/ASSISTANT; on promotion, unlink assistant links and revoke the user's grants. Update ADR-021 and flag that it bends design rule 1.
9. Add a `current.inMyBranch(userId)` check to `PermissionController.ofUser` / `PermissionService.granted` for other users.
10. Tighten `SecurityMatrixTest`: allowed roles must get a status in {200, 201, 204, 400, 404, 409}. Add a staff signup with `"role":"MANAGER"` in the body.
11. Add rate-limit tests for signup, staff signup, verify-otp, resend-otp and invitation create, both per IP and per account.
12. Add `@PreAuthorize("permitAll()")` to `AuthController`.
13. Add a per-IP rate limit to `/auth/refresh` and `/auth/logout`.
14. Return 400 `invalid-otp` instead of 429 `otp-attempts`, so verify does not reveal which accounts exist.
15. Lock the doctor row before the one-assistant check in `AssistantLinkService.link`.
16. Set `server.forward-headers-strategy` in `application-staging.yml` and `application-prod.yml`.
17. Use one password minimum (12) for signup, create-manager and the seed.
18. Store `ip_address` on refresh tokens, and add before/after `details` to audit rows for approvals, role changes and grants.
19. Get product sign-off on ADR-020 (QR on demand instead of at signup), or issue the first QR at signup.
20. Document in the README the `DOCKER_HOST` / `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` settings needed for Colima.
