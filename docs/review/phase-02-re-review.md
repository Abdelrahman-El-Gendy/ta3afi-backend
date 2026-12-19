Verdict: APPROVE WITH FIXES

The fixes in commit 184b089 are real: 18 of the 20 items are fixed in code and covered by a test, one is partly fixed and one is waiting on a product decision. There are no High findings. One Medium remains: anyone can still keep a known account locked out (the "who exists" leak is fixed, the lockout is not). The rest are small Lows.

**Test run.** I ran `DOCKER_HOST=… TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=… TESTCONTAINERS_RYUK_DISABLED=true ./gradlew test --rerun` outside the sandbox. It finished with BUILD SUCCESSFUL, exit 0, in 24s: **76 tests, 0 failures, 0 errors, 0 skipped**:
- CrossBranch 2, ManagementAndPermissions 11, PatientAuthFlow 7, RateLimit 12, SecurityMatrix 3, StaffOnboarding 9
- InfrastructureUnit 4, RateLimiter 2, FoundationHardening 10, FoundationIntegration 11, ManagerSeedIntegration 5

I searched the test output (`build/test-results/test/*.xml`) and found no OTPs, invitation codes, refresh tokens or passwords. The only ERROR line is the deliberate 500 test endpoint.

**Schema.** The V1..V5 migrations are unchanged: `git log -- src/main/resources/db` shows only f2ec22a and the working tree is clean.

### The 20 fix-list items
| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Signup answers the same for an existing email | Fixed | `AuthService.kt:70-77`: the password is hashed first, the existing owner gets an "already-registered" email, and the answer is 201 with a random id and PENDING. Test `PatientAuthFlowTest` "signup answers the same…" (lines 74-89): same status and body fields, no second row, the owner is emailed. Only a lost race on the unique index still answers 409 (ADR-028). |
| 2 | A locked account answers like a wrong password | Fixed (lockout itself remains, see N1) | `AuthService.kt:187-192`: the password is checked first, a lock answers 401 `invalid-credentials` and adds no more failures. Tests at `PatientAuthFlowTest:111-134` (lock looks like wrong password; lock is not extended). |
| 3 | Suspended or removed users refused at once | Fixed (small holes, see N4) | `CurrentUserService.kt:18` requires VERIFIED and not deleted. `Ta3afiPermissionEvaluator.kt:34` reads role and status from the database (`PermissionService.activeRole`). Test `ManagementAndPermissionsTest` "a suspended manager loses manager rights at once…" (160-172): 401 on users and invitations, 403 on the permission probe. |
| 4 | Refresh-token cleanup deletes whole chains | Fixed | `RefreshToken.kt:45-52` (cut the links, then delete) and `AuthJobs.kt:28-33` (both in one transaction). Test "cleanup deletes a whole expired rotation chain…" (143-158). |
| 5 | Approval survives a stale doctor link | Fixed, one gap | `ApprovalService.kt:90-99` plus the `assistantLink` field in the approve response. Test `StaffOnboardingTest:213-238` covers "doctor got another assistant" and "doctor removed", and checks the audit details. Not tested: a suspended doctor. Also a race can still turn the approval into a 500 (see N3). |
| 6 | Device-token endpoints and push to managers | Fixed | `DeviceController.kt` (POST/DELETE `/api/v1/me/devices`) and `CapturedPush` in `TestBeans.kt`. Test `StaffOnboardingTest:175-201`: push is sent, invalid platform answers 400, registering twice is harmless, only the owner can unregister, no push after unregistering. |
| 7 | Public `GET /api/v1/specialties` | Fixed | `SpecialtyController.kt` and `SecurityConfig` (GET only is public). Tests at `SecurityMatrixTest:88-89` and `StaffOnboardingTest:163-173`. |
| 8 | Promotion only for staff; closes links and grants; ADR-021 flagged | Fixed | `UserAdminService.kt:61-73`; ADR-021 now says it bends design rule 1 and needs sign-off. Test "only doctors and assistants can be promoted…" (174-192). |
| 9 | Branch check before reading another user's permissions | Fixed | `PermissionService.grantedTo` at `PermissionService.kt:35-38`. Test `CrossBranchTest:37` (404 from another branch's manager). |
| 10 | Tighter role matrix; staff signup with a `role` field | Fixed | `SecurityMatrixTest:23,73` (allowed roles must get 200/201/204/400/404/409). Staff signup with `"role":"MANAGER"` is tested at `StaffOnboardingTest:203-211`. |
| 11 | Rate-limit tests per IP and per account | Fixed | `RateLimitTest`: signup, staff signup, verify, resend, login, refresh/logout and invitation create, each checked at limit+1 with 429 and Retry-After. |
| 12 | `@PreAuthorize("permitAll()")` on AuthController | Fixed | `AuthController.kt:20` |
| 13 | Rate limit on refresh and logout | Fixed | `AuthService.kt:166-174`; test `RateLimitTest:57-62` |
| 14 | 400 `invalid-otp` instead of 429 `otp-attempts` | Fixed | `OtpService.kt:36-39`; test `PatientAuthFlowTest:96-103`, including an unknown email |
| 15 | Lock the doctor row before the one-assistant check | Fixed (not tested under concurrency) | `AssistantLinkService.kt:53`, `UserRepositories.kt:16-18` (`lockById`, a row lock) |
| 16 | `forward-headers-strategy` in staging and prod | Fixed | `application-staging.yml` and `application-prod.yml`: `server.forward-headers-strategy: native` |
| 17 | One 12-character password minimum | Fixed | `AuthDto.kt:17` (`PASSWORD_MIN`), used in `UserController.kt:29` and `ManagerSeed.kt:36`. Test "manager passwords need 12 characters" checks 11 vs 12. Signup only tests a 5-character password, not the 11/12 edge. |
| 18 | IP on refresh tokens; before/after audit details | Fixed | `TokenService.kt:84`, `AuditAspect.kt` now `@Around` with `AuditDetails`. Tests at `PatientAuthFlowTest:136-141` and `ManagementAndPermissionsTest:186-202`. |
| 19 | Sign-off on ADR-020 (QR on demand vs at signup) | Not fixed (open, needs a product decision) | `docs/decisions.md:67` marks it "needs product sign-off". The behaviour still differs from the phase file ("QR identifier at signup"). |
| 20 | README: Colima / Testcontainers settings | Fixed | `README.md:28-33` |

**Other changes I checked:**
- **Audit aspect now `@Around`.** It still runs inside the business transaction: `@Order(LOWEST_PRECEDENCE)` plus `TransactionOrderConfig`, and the rollback test in `FoundationHardeningTest` still passes. A failed method still writes no audit row. Nested scopes are handled by `AuditDetails.open/close`.
- **Approve response shape changed.** It now returns `{user, assistantLink}` instead of the plain user. That is fine because phase 2 is not released, but the apps must follow the new shape.
- **Earlier review table, not in the fix list:** the one-line ADR note on unpaginated lists was never written (grep of `docs/decisions.md`). `/specialties` is now one more plain list.

### New findings by severity
| Severity | Issue | Evidence | Fix |
|---|---|---|---|
| Medium | Anyone who knows an email can still keep that account locked. Five wrong passwords lock it for 15 minutes; the attacker repeats after each lock ends. The per-account login limit (10 per 15 min, keyed only on the email) also answers 429 to the real user. The fix hid which accounts exist, but not the lockout. | `AuthService.kt:180, 193-199`; ADR-029 | Use growing delays (or a CAPTCHA) instead of a hard lock, or key the account lock on account plus IP. At least, let the lock answer only failures from IPs that have not logged in successfully before. |
| Low | `ClientIp` checks the address with `[0-9a-fA-F:.]+`, so values like `abc` or `1.2.3` pass and then fail the `?::inet` cast. That turns login, refresh and every audited action into a 500. With `forward-headers-strategy: native` the value can come from `X-Forwarded-For` when every hop is a private address. | `ClientIp.kt:20`, `TokenService.kt:84`, `AuditLogWriter.kt:24` | Check with `InetAddresses`/`InetAddress` literal parsing (no DNS lookup) and return null if it fails. |
| Low | Approval can still return 500 in a race. If `links.saveAndFlush` hits the unique index, the repository's transaction marks the outer approve transaction as rollback-only (and Postgres aborts it). `approve` catches the exception but the commit then fails. | `AssistantLinkService.kt:56-60`, `ApprovalService.kt:92-97` | Check `assistant-already-linked` with the lock already held (it is), and drop the catch for this path; or run the link in `REQUIRES_NEW` / a savepoint. |
| Low | ADR-030 says every service call checks the live user, but some endpoints still trust the token alone: `GET /me/permissions` (`PermissionController.kt:30`), `POST /me/qr` (`QrService.kt:37`) and `GET /permissions` (the catalog). A suspended user can still read their grants and create QR rows for up to 15 minutes. It does no harm today (resolving a QR checks VERIFIED), but the ADR claim is wrong. | listed files | Use `current.user()` in these three. |
| Low | Controllers hold SQL and business logic, which breaks the "controller, service, repository" rule. They also have no audit. | `DeviceController.kt:38-58`, `SpecialtyController.kt:24-26` | Move the code into a `DeviceService` / `SpecialtyService`. |
| Low | Removing or suspending a user does not revoke their device tokens. Registering a token takes it over from another user silently. | `UserAdminService.kt:102-110`, `DeviceController.kt:39-47` | Revoke `device_tokens` when a user is removed; consider it on suspend too. |
| Low | The English "already-registered" email tells the user to "reset your password", but there is no password reset. The Arabic text does not say this. | `messages.properties:67` vs `messages_ar.properties:67` | Remove the reset hint until reset exists. |
| Low | ADR-016 still says a suspended user keeps API access for up to 15 minutes, which ADR-030 now contradicts. The unused message keys `account-locked` and `otp-attempts` are left over. | `docs/decisions.md:53`; `messages*.properties:20-27` | Update ADR-016; delete the dead keys. |

No hardcoded secrets were found. Every endpoint has an explicit `@PreAuthorize` rule. Role is never taken from the client at signup.

### Test gaps
- Approving an assistant whose invited doctor is suspended (gives `invalid-link-target`) is not tested.
- The race in `link()` (two links for one doctor at once) is not tested.
- The test "approve and suspend audit rows carry before and after status" only checks the suspend row, not the approve row's status fields.
- Signup is not tested at the 11/12-character password edge.
- No test checks that logs and error bodies are free of OTPs and codes; this gap was open from the first review and is still open.
- Nothing tests that the forwarded-header setting resolves the real client IP, or that a bad remote address does not cause a 500.

### Could not verify
- Whether the staging/prod proxy uses a private address, which `native` needs in order to trust it. If it uses a public address, every client will share one per-IP limit. This depends on the host.
- `docker compose up` for the whole system: read-only scope, so I started no containers.
- CI: there is no remote, so the workflow has never run.

### Fix list
1. Stop the lockout abuse (N1): replace the hard 15-minute lock with growing delays or account-plus-IP keying, and make sure the per-account login limit cannot lock out the real user; add a test.
2. Check `ClientIp.currentOrNull` with a strict IP-literal parser and return null if it fails; add a test that a bad remote address does not give a 500.
3. Make sure a unique-index clash during approval cannot mark the transaction rollback-only (savepoint/`REQUIRES_NEW`, or rely on the doctor row lock and pre-checks); add a test for approving with a suspended doctor.
4. Use `current.user()` in `PermissionController.mine`, `PermissionService.catalog` path and `QrService.issue`, so ADR-030 is true.
5. Move the SQL from `DeviceController` and `SpecialtyController` into services.
6. Revoke device tokens when a user is removed (and decide on suspend).
7. Remove the "reset your password" hint from `email.already-registered.body` in `messages.properties`.
8. Update ADR-016 to match ADR-030; delete the unused `account-locked` and `otp-attempts` message keys; add the one-line ADR note on unpaginated lookup lists (`/permissions`, `/users/{id}/permissions`, `/specialties`).
9. Add tests: approve-row audit details, signup with an 11-character password, and a search of logs and error bodies for OTPs and codes.
10. Get the product owner's decision on ADR-020 (QR at signup) and ADR-021 (rule 1 bend).
