# Simplify the Java demo server — Plan

**Tier: R1.** It shrinks demo code. The payment binding is kept and stays covered by its tests. Builder: the orchestrator.

## Goal

The Java demo server shrinks to what the page needs:

- about 3 Java files, with the configuration in `application.yml`;
- it keeps the transaction binding, CORS, `/demo/config` and a minimal Masumi forwarder.

This follows the user's answers: keep a minimal Masumi forwarder, and "just what the page needs".

**Acceptance**

- The server's main code is `DemoServer.java`, `PaymentBinding.java` and `MasumiForwarder.java`, at about 350 lines in total. Today it is about 1,100 lines in 11 files plus the dotenv module.
- These tests pass with the stub facilitator and the test buyer:
  - `offerCarriesRequestedConfirmationLevel` for levels 0 and 3, on both routes;
  - `resumedRetryReusesVerification`: the verify count is 1 and the body is the same;
  - `transactionReuseRefused`: `duplicate_payment_operation`;
  - `failureReceiptKeepsTransactionAndExtra`: expired and rejected;
  - `corsAllowsThePaymentHeaderAndExposesTheReceipts`;
  - `configListsMethodsAndRange`: GET, and a valid POST;
  - `MasumiForwardingTest#relaysTheAgentsAnswers` and `#forwardsThePaidJobWithItsSignature`.
- `cd java && mvn -B verify` exits 0.
- The live smoke payment settles on preprod, and `npm run dev:java` serves the page.

**Non-goals**

- TS error-text parity.
- The strict query, 405 and path-variant rules.
- The startup facilitator wait and timeout sizing, and the env checks with TS messages.
- Sokosumi.
- Any change to the TS stack or the SDK.

**Assumptions**

- **No startup wait.** The starter already re-syncs in the background when the facilitator isn't up yet (`X402ServerLifecycle` → `AWAITING_FACILITATORS`). `/demo/config` reads the range per request from the synced server (`getSupportedKind`); before the sync it answers 503.
- **Timeouts:** fixed in YAML at 120 s for both settle and verify. That is TS's default for a 75 s wait.
- **`.env` files:** read with Spring's plain `.env[.properties]` import, so the `dotenv` module goes, for the facilitator too. A comment after a value is no longer stripped; README says to put comments on their own line.
- **Tests:** the tests for removed features are deleted with them. That is the user's decision in this turn.
- **An invalid `?confirmations`:** the price throws, so the starter answers 500. The page only sends levels from the advertised range.

## Change map

```
java/pom.xml                                   ~  drop dotenv module
java/dotenv/                                   −  deleted
java/facilitator/.../FacilitatorEnvironmentCheck.java  ~  no Dotenv.load
java/facilitator/src/main/resources/application.yml    ~  spring.config.import plain .env
java/server/src/main/java/demo/server/
  DemoServer.java          +~150  app, CORS, prices, /health, /demo/config, paid routes
  PaymentBinding.java      +~110  store + before/after-verify hooks  (idempotency)
  MasumiForwarder.java     ~~70   fixed paths, JDK client, relay
  (8 other files)          −  deleted
java/server/src/main/resources/application.yml ~  facilitators[0] url/timeouts, .env import
java/server/src/test/...                       ~  keep listed tests; delete FacilitatorDiscoveryTest,
                                                  PaymentOperationsTest, strict-rule tests
README.md                                      ~  Java section: .env comment note, fewer files
docs/plans/2026-10-13-java-variant.md          ~  pointer to this plan
```

## Risk table

| # | Change | Risk | Review this |
|---|---|---|---|
| 1 | `PaymentBinding` (compacted) | High | Line by line against `paymentOperations.ts` and `app.ts` hooks |
| 2 | Range read per request instead of at startup | Low | Skim |
| 3 | Plain `.env` import | Low | README note |

## Tasks

1. **Server is three files and the listed tests pass** (check: `mvn -B verify`).
2. **The dotenv module is gone and the facilitator still starts from `facilitator/.env`** (check: run the jar and `curl /health`).
3. **Still live** (check: smoke payment on preprod; `npm run dev:java`).

## Revision 1: spec-review resolutions (these supersede the text above)

1. **The binding keeps all its tests.**
   - `PaymentOperationsFlowTest` stays whole: resume, reuse, no requestId, undecodable → abort, changed signed bytes → re-verify.
   - From `PaymentOperationsTest`, these are ported to the `PaymentBinding` API: `anExpiredTransactionIsNotANewPurchase`, `theSameOperationMayResumeAndOthersAreRefused`, `onlyValidResultsAreRemembered`.
   - All of them are acceptance criteria.
2. **One rule for the default level, shared by `/demo/config` and the price:**
   - the level from the last valid `POST` when it is in the current range;
   - else `L1_CONFIRMATIONS` when it is in range;
   - else `clamp(1, min, max)`.

   The rule is a pure static function with a unit test. Within one running context the range can't narrow after the sync, so a context test couldn't reach the fallback.
3. **Facilitator timeout:** `${FACILITATOR_TIMEOUT_MS:120000}ms` for both `timeout` and `verify-timeout`. The README says to raise it with `CONFIRMATION_TIMEOUT_MS` (wait + 45 s).
4. **Masumi forwarder, fixed paths:** `GET /availability`, `GET /config` (→ agent `/demo/config`), `POST /x402/start_job`, `POST /x402/start_job/ada`, `GET /jobs/by-tx/{64 hex}`.
5. **Path variants:** never 200 without payment. `pathVariantsStayPaid` asserts that the status is not 200; Tomcat may answer some variants with 400 or 404 first.
6. **Change map additions:**
   - the dotenv dependency is removed from `java/server/pom.xml` and `java/facilitator/pom.xml`;
   - `java/server/src/main/resources/META-INF/spring.factories` is deleted, along with `ServerEnvironment`.
7. **README `.env` note:** comments go on their own line and values are not quoted, because Spring keeps both in the value.

## Implementation log (2026-10-13)

- **Server:** `DemoServer`, `PaymentBinding` and `MasumiForwarder` hold 343 lines of code, 511 with imports and comments. Before, it was 11 files and about 1,100 lines, plus the dotenv module.
- **CORS:** Spring's `CorsFilter`, registered at highest precedence. Spring MVC's own CORS support would run after the x402 filter, so the 402 would lack the headers.
- **Masumi body:** forwarded as raw bytes. Spring no longer re-serialises the JSON, and the 415 check is gone.
- **Removed with their features:** the tests for the strict query rules, the 405 rule, the path-variant 404, the TS error texts, the startup discovery and the Sokosumi override, as the user decided.
- **Kept:** the whole flow-level binding test class (`PaymentOperationsFlowTest`, 5 tests) and the store tests, ported to `PaymentBindingTest` (6 tests).
- **Bug the Masumi 504 test caught:** after the rewrite, the JDK client's own timeout arrived as an `ExecutionException` and became a 502. Fixed.
- `mvn -B verify`: facilitator 16 tests and server 27, exit 0.
- **Live check:** with your current `server/.env`, Spring's plain import keeps the inline comment, so the address is rejected. With the address passed as an environment variable, a smoke payment settled: tx `4e08ecaf41a4411aa9e9c7954622ce4ef7952213809d5d26b11940a95f1b30fe`.
- **Server started before the facilitator:** `/demo/config` and the paid routes answer 503, then work 4 s after the facilitator comes up.

## Assumed / Unsure / Skipped

- **Assumed:** the browser only sends levels from `/demo/config`'s range.
- **Unsure:** whether a first page load during the background sync shows a clear error (503 from `/demo/config`). The page already has a configuration retry button.
- **Skipped:** facilitator-side simplification beyond the dotenv removal (not asked).
