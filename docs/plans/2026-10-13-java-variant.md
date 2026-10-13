# Java Variant of the Demo — Implementation Plan

**Tier: R2.** It handles payment idempotency (request ↔ transaction binding) and adds a public-facing demo of an unreleased SDK. Funds are testnet only, and no SDK code changes. Builder: the orchestrator.

## Goal

Run the existing demo live against the new Java v2 x402 SDK (`../x402/java`, `org.x402:*:2.0.0-SNAPSHOT`):

- A Spring Boot facilitator replaces the TS one on :4022.
- A Spring Boot resource server, built on `x402-spring-boot-starter` with `@X402Payment` and prices in `application.yml`, replaces the TS one on :4021.
- The browser frontend (CIP-30 wallet, TS client), the Masumi agent and the TS stack are unchanged.

This follows the Go variant (`2026-10-08-go-variant.md`, branch `feat/cardano-go-implementation`) in shape and acceptance.

**Acceptance**

- `npm run dev:java` builds the two jars, then starts the Java facilitator, the Java server and the frontend. Both services read the existing `facilitator/.env` and `server/.env`.
- With the Java stack running, these return the same JSON shape as the TS stack:
  - `GET :4021/health`
  - `GET :4021/demo/config` and `POST :4021/demo/config`
  - `GET :4022/health` and `GET :4022/supported`

  Checked with `curl` against both stacks and `jq -S` key comparison.
- An unpaid `GET :4021/api/message` and `GET :4021/api/message-usdm` with `?requestId=…&confirmations=N` return 402. The `PAYMENT-REQUIRED` header's `accepts[0]` matches what `flow.ts` filters on:
  - asset and amount;
  - `extra.assetTransferMethod: "default"`;
  - `extra.confirmationPolicy.l1Confirmations == N`.

  Tests: `PaymentRoutesTest#offerCarriesRequestedConfirmationLevel` and `#rejectsUnsupportedLevel`.
- Request ↔ transaction binding, tested in `PaymentOperationsFlowTest` with a stub facilitator and real signed preprod-shaped transactions:
  - A resumed retry (same signature and `requestId`) skips re-verification and returns the identical body, including `paidAt`. The stub's `/verify` count is 1.
  - The same transaction used for another `requestId` returns 402 with `duplicate_payment_operation`.
- A failure receipt keeps `transaction` and `extra.status` (`flow.ts:109,126`). Test: `PaymentRoutesTest#failureReceiptKeepsTransactionAndExtra`, with a stub settle returning `exact_cardano_settlement_failed` + `extra.status=expired`, and another returning `…_definitively_rejected`.
- The facilitator's expiry guard turns an `expired` result whose confirming evidence lookup throws into `settlement_pending`. Test: `SettleGuardTest`, the port of `settlement.ts`.
- `/masumi/*` forwarding to the TS agent works: `availability`, `config` (adds `sokosumi: {enabled:false}`), `x402/start_job[/ada]` and `jobs/by-tx/:hash`. Test: `MasumiForwardingTest` with a stub agent.
- CORS and method rules:
  - a preflight with `payment-signature` and one with `content-type` both pass;
  - `PAYMENT-REQUIRED` and `PAYMENT-RESPONSE` are exposed;
  - `HEAD /api/message` returns 405 with `Allow: GET`;
  - every response carries `Cache-Control: no-store`.
- A real preprod payment settles end to end: the headless Java smoke client pays `/api/message` with the x402 e2e buyer wallet against the running Java stack. The user then confirms the browser flow by hand.
- `mvn -B verify` in `java/` passes. `npm run typecheck` and `npm test` are unchanged and still pass.

**Non-goals**

- No change to the TS facilitator, server, frontend or Masumi agent, nor to the Java SDK.
  - If the SDK blocks the demo, stop and report rather than patch it.
- The Sokosumi credit proxy is not ported; the Java server reports `sokosumi.enabled: false`, as Go does.
- No Java Masumi agent, no Playwright run against the Java stack, no CI wiring.

**Assumptions**

- Maven project at `java/`, Java 17 target, Spring Boot 3.5.16 (same as the SDK), Spring MVC.
- The SDK comes from the local Maven repo after `cd ../x402/java && mvn -B install -DskipTests`. README documents this, like Go's `replace ../../x402/go`. Until the SDK is merged and published, nobody else can build the variant.
- Env files are read as properties with `spring.config.import=optional:file:<component>/.env[.properties]`. The existing `.env` files are `KEY=VALUE` and `#` comments, which properties syntax accepts.
- Work happens on the demo's existing `feat/adding-java` branch (based on `main`, without the Go variant) and is left staged. There is no `dev:go` script on this branch, and no merge with it.

---

## Summary

Add a `java/` Maven reactor with three modules:

- **`facilitator`:** about 120 lines. It uses the starter's facilitator-server mode for the Cardano scheme and Blockfrost, with `expose-http: false`. A small controller serves `/verify`, `/settle`, `/supported` and `/health` at the root with the TS facilitator's exact bodies. It wraps `/settle` with the `confirmExpiry` guard, which the Java SDK lacks: `awaitEvidence` swallows lookup errors, so a provider outage can still read as `expired`.
- **`server`:** about 450 lines.
  - Two `@X402Payment` controller methods; the offers live in `application.yml`.
  - One `X402DynamicPrice` bean per method puts the request's `confirmations` level into the option's `extra.confirmationPolicy`. That replaces TS's one middleware per level.
  - A pre-filter handles query validation, 405, CORS and `no-store`.
  - An `X402ResourceServerCustomizer` registers the `PaymentOperations` before- and after-verify hooks.
  - Also `/demo/config`, `/health` and the `/masumi/*` forwarding.
- **`smoke`:** about 120 lines. A headless Java buyer using the core client and the Cardano client scheme.

Unlike Go, the Java core passes the facilitator's failure `SettleResponse` through unchanged (`X402HttpResourceServer#failure` → `createSettlementHeaders`), so no receipt rewrite is needed. The test still pins it.

## Diagram

```mermaid
flowchart LR
  B[Browser + CIP-30 wallet] -->|/api/message?requestId&confirmations, /demo/config, /masumi/*| PF[DemoRequestFilter: CORS, no-store, 405, query check]
  PF --> XF[x402 servlet filter: starter]
  XF -->|@X402Payment| C[MessageController + PaymentOperations]
  XF -->|verify / settle / supported| F[Java facilitator :4022: DemoFacilitatorController + expiry guard]
  F -->|Blockfrost| CH[(Cardano preprod)]
  PF -->|/masumi/*| A[TS Masumi agent :8787]
```

## Change map

```
x402-cardano-demo/
  java/pom.xml                                        +~60  reactor; Boot 3.5.16 BOM, org.x402 2.0.0-SNAPSHOT
  java/facilitator/pom.xml                            +~40
  java/facilitator/src/main/java/demo/facilitator/
    FacilitatorApplication.java                       +~20
    DemoFacilitatorController.java                    +~80  /verify /settle /supported /health, TS bodies
    SettleGuard.java                                  +~40  port of settlement.ts confirmExpiry
  java/facilitator/src/main/resources/application.yml +~25  facilitator-server, base-path "", expose-http false
  java/facilitator/src/test/.../SettleGuardTest.java, DemoFacilitatorControllerTest.java   +~150
  java/server/pom.xml                                 +~40
  java/server/src/main/java/demo/server/
    ServerApplication.java                            +~20
    StartupChecks.java                                +~90  facilitator wait, /health, range, timeouts, env validation
    DemoRequestFilter.java                            +~90  CORS, no-store, 405, query validation
    ConfirmationLevelPrice.java                       +~40  X402DynamicPrice beans (ADA, token)
    PaymentOperations.java                            +~90  port of paymentOperations.ts  ⚠ concurrency
    PaymentOperationHooks.java                        +~70  before/after-verify via X402ResourceServerCustomizer  ⚠ idempotency
    MessageController.java                            +~50  @X402Payment routes, cached body
    DemoConfigController.java                         +~50  /health, /demo/config
    MasumiForwarder.java                              +~130 /masumi/* via java.net.http (never the x402 client)
  java/server/src/main/resources/application.yml      +~40  accounts, routes, facilitator url/timeouts
  java/server/src/test/...                            +~400 PaymentRoutesTest, PaymentOperationsFlowTest, MasumiForwardingTest, DemoConfigTest
  java/smoke/pom.xml, java/smoke/src/main/java/demo/smoke/SmokeClient.java   +~160
  package.json                                        ~  dev:java, build:java scripts
  .gitignore                                          ~  java/**/target/
  README.md                                           ~  "Run the Java variant" section
  docs/work/STATUS.md                                 +4
```

## Risk table

| # | Change | Risk | Why | Review this |
|---|---|---|---|---|
| 1 | `PaymentOperations` and its verify hooks | High | Idempotency: a mistake serves twice or refuses a paid retry. The JS single thread becomes `synchronized` | Read line by line |
| 2 | Per-request confirmation level via `X402DynamicPrice` | High | Core merges the price `extra` first and then the option `extra` (`X402ResourceServer:693-696`), so a static `confirmationPolicy` would silently win | Read; the test is decisive |
| 3 | The facilitator expiry guard | Medium | A false `expired` lets the browser start a second payment | Read line by line |
| 4 | Timeouts: facilitator client ≥ wait + 45 s; settle may run twice | Medium | A pending retry must fit inside the request | Skim and check the numbers |
| 5 | Masumi forwarding | Low | Fixed paths; it must use an undecorated client so it never auto-pays | Skim |
| 6 | npm scripts, README, `.env` import | Low | Text | Skim |

## Tasks

Each task is written first as a red test where it has one. Proof for every task: `cd java && mvn -B verify`.

### 1. The Java facilitator is a drop-in for :4022 (check: `DemoFacilitatorControllerTest`, `SettleGuardTest`; `curl :4022/health`, `/supported` match the TS key sets)

- `application.yml`:
  - `x402.facilitator-server.enabled: true`, `expose-http: false`;
  - one `cardano:preprod` network, with its Blockfrost project id and base URL taken from `BLOCKFROST_PROJECT_ID` and `BLOCKFROST_BASE_URL`;
  - `accept-mempool` from `ACCEPT_MEMPOOL`;
  - `confirmation-timeout` from `CONFIRMATION_TIMEOUT_MS`, validated to 1000..600000 at startup;
  - `server.address: 127.0.0.1`, port from `PORT`, default 4022.
- The controller delegates to the starter's `X402Facilitator` bean:
  - A missing `paymentPayload` or `paymentRequirements` returns 400 `{error:"Missing paymentPayload or paymentRequirements"}`.
  - Protocol failures return 200.
  - Unexpected exceptions return 500 `{error:"Facilitator request failed; see its log."}` and are logged.
  - `/health` returns `{status, network, confirmationTimeoutMs, acceptMempool}`.
- `SettleGuard` ports `confirmExpiry`:
  - It acts only when the result has `success:false`, `exact_cardano_settlement_failed` and `extra.status=="expired"`.
  - It calls `CardanoFacilitatorSchemes.backend(network).getTransactionEvidence` with a 15 s bound.
  - `UNKNOWN` passes the result through.
  - A throw or any other status returns `settlement_pending` with the TS message text and `extra {status:"pending", transactionId}`.

### 2. The Java server serves the same API (check: `DemoConfigTest`, `PaymentRoutesTest`)

- **`StartupChecks`** (an `ApplicationRunner` that fails startup):
  - `SERVER_CARDANO_ADDRESS` starts with `addr_test1`;
  - `FACILITATOR_URL` and `MASUMI_AGENT_URL` are http(s);
  - it waits for `/supported`, 20 tries × 500 ms;
  - it reads `/health` for `confirmationTimeoutMs`, default 75000;
  - the facilitator client timeout is `FACILITATOR_TIMEOUT_MS` or `max(120 s, wait + 45 s)`, refused below wait + 15 s;
  - the kind `exact`/`cardano:preprod`/v2 must exist, with `default` among `assetTransferMethods`;
  - the range satisfies -1 ≤ min ≤ max ≤ 20;
  - `L1_CONFIRMATIONS` must be inside the range, default `clamp(1)`;
  - it logs that `SOKOSUMI_*` is ignored.
  - The facilitator client timeout reaches the starter through `x402.facilitators[0]` timeout properties, computed in an `EnvironmentPostProcessor`; a runner is too late for bean creation.
- **`application.yml` offers:**
  - account `preprod` with `pay-to: ${SERVER_CARDANO_ADDRESS}`;
  - routes `message` (`price-ref: adaPrice`) and `message-usdm` (`price-ref: usdmPrice`), each `max-timeout-seconds: 600`, a description and `application/json`.
- **`ConfirmationLevelPrice`:**
  - It reads the `confirmations` query from `HttpRequestContext.url()`, already validated by the filter, and falls back to the runtime default.
  - It returns `AssetAmount(amount, asset, extra{assetTransferMethod:"default", areFeesSponsored:false, confirmationPolicy{l1Confirmations}})`.
  - The token asset comes from `USDM_ASSET`, defaulting to the SDK's preprod USDM constant.
  - If Risk #2 materialises (a static `confirmationPolicy` overrides it), turn off the starter's per-option Cardano confirmation default for these routes. If that's impossible, stop and report.
- **`DemoRequestFilter`** (highest precedence, before the x402 filter):
  - answers `OPTIONS` preflight with CORS: any origin; allowed headers `Content-Type` and `PAYMENT-SIGNATURE`; exposed `PAYMENT-REQUIRED` and `PAYMENT-RESPONSE`;
  - sets `no-store`;
  - on the two message paths: 405 for non-GET with `Allow: GET`; 400 `{error:"Invalid request ID or unsupported confirmation level."}` for a bad `requestId` (`[a-zA-Z0-9-]{1,100}`), a level outside the range, or unknown query keys;
  - limits JSON bodies to 16 kB.
- **`DemoConfigController`:**
  - `GET /health` → `{status:"ok", network}`;
  - `GET /demo/config` → `{l1Confirmations, facilitator:{l1Confirmations:range}, methods:[…]}`;
  - `POST /demo/config` → the same validation and error text as TS, with `l1Confirmations` held in an `AtomicInteger`.
- **`MessageController`:**
  - `@X402Payment("message")` and `@X402Payment("message-usdm")`;
  - the body comes from `payments.result(txHash, …)` with `{message, paidAt, operationId}`; `txHash` is decoded from the `PAYMENT-SIGNATURE` header with the SDK's `HeaderCodec` and `CardanoTransactionDecoder`.
  - The 500 handler returns the TS error text.
  - A `settlementFailedResponseBody` returns `{error: errorReason ?? "settlement_failed"}`, set through an `X402RouteCustomizer`.

### 3. A paid request is bound to its operation (check: `PaymentOperationsFlowTest#resumedRetryReusesVerification`, `#transactionReuseRefused`, `#undecodableTransactionAborts`; `PaymentOperationsTest` unit cases)

- Port `PaymentOperations` with `claim`, `rememberVerification`, `verified` and `result`, all `synchronized`:
  - retention 24 h past the TTL, capacity 4096;
  - `payment_expired` when the TTL has passed;
  - deep copies of the remembered `VerifyResponse`, which is a record, so immutable.
- Identity: `"GET " + path + ":" + (requestId or txHash)`, taken from `((HttpTransportContext) ctx.transportContext()).request()`. The fingerprint is the SHA-256 of `X402Json` bytes of `[paymentPayload, requirements]`.
- `onBeforeVerify`:
  - returns `skip(result)` when the remembered fingerprint matches;
  - otherwise `proceed()`; a decode failure also proceeds.
- `onAfterVerify`:
  - on invalid: log `[verify] reason: message`, then proceed;
  - on valid: `claim` → `abort(reason)`, else remember;
  - any exception → `abort("invalid_payment_operation")`. Java core's hook-exception semantics come from decision 029; abort explicitly regardless.
- `onVerifyFailure` and `onSettleFailure` log a warning.
- Flow tests:
  - MockMvc with a `MockRestServiceServer`-free stub facilitator: an in-process `FacilitatorClient` bean registered through the starter's local-facilitator path, or a JDK `HttpServer` on 127.0.0.1.
  - Transactions are signed at test time with the SDK's Cardano client scheme over an in-memory chain backend, with a TTL in the future.

### 4. The Masumi tab keeps working (check: `MasumiForwardingTest` with a JDK `HttpServer` stub agent)

- Fixed paths only, using `java.net.http.HttpClient`, never a Spring client the x402 post-processor could decorate. `x402.client.enabled` stays unset, and the test asserts that no client bean exists.
- POST requires `application/json` (415 otherwise) and forwards the body plus `PAYMENT-SIGNATURE`.
- It relays `Content-Type`, `PAYMENT-REQUIRED` and `PAYMENT-RESPONSE`.
- Timeouts are 15 s for GET and 300 s for a paid request, with the TS 502/504 texts.
- `/config` adds `sokosumi:{enabled:false}`; a non-JSON upstream answer returns 502.
- `jobs/by-tx/{hash}` requires `[0-9a-f]{64}`.

### 5. It runs and is documented (check: `npm run dev:java` serves the page; README section present)

- `build:java`: `mvn -B -q -f java/pom.xml package -DskipTests`.
- `dev:java`: `npm run build:java && concurrently --kill-others --names facilitator,server,web "java -jar java/facilitator/target/…jar --spring.config.import=optional:file:./facilitator/.env[.properties]" "java -jar java/server/target/…jar --spring.config.import=optional:file:./server/.env[.properties]" "npm run dev -w frontend"`.
- README "Run the Java variant":
  - JDK 17+ and Maven 3.9;
  - the SDK install step;
  - what isn't ported;
  - where to read the code: `application.yml`, then `MessageController`, then `PaymentOperationHooks`.

### 6. Verified live (checks: `mvn -B verify`, a smoke payment on preprod, TS tests unchanged)

- `SmokeClient` reads only `CLIENT_CARDANO_MNEMONIC`, `BLOCKFROST_PROJECT_ID` and the optional `BLOCKFROST_BASE_URL` from `../x402/e2e/.env`. It never prints values or parse errors.
- It pays `/api/message?requestId=<uuid>&confirmations=1`, with an HTTP timeout of at least 300 s.
- On `settlement_pending` it re-sends the same URL and `PAYMENT-SIGNATURE`; it never signs twice.
- It prints the status, the receipt's transaction and the message.
- Also: `curl` shape checks against the TS stack versus the Java stack, plus `npm run typecheck` and `npm test`.

## Two decisions most likely to be wrong

1. **The confirmation level per request through `X402DynamicPrice`, instead of TS's per-level route configurations.**
   - The `CardanoOptionContributor` or core's option-`extra`-wins merge may pin a static level.
   - The paid retry must also regenerate identical requirements: same URL, same level, so it should.
   - Mitigation: `PaymentRoutesTest#offerCarriesRequestedConfirmationLevel` is written and run first, before anything else on the server.
2. **Reaching the facilitator backend for the expiry guard through `CardanoFacilitatorSchemes.backend(network)` with `expose-http: false` plus a custom controller.**
   - The alternative is the starter's own endpoints, which then lack the guard.
   - If the bean isn't available in that mode, the facilitator builds `X402Facilitator` itself from `ExactCardanoFacilitatorScheme` plus `BlockfrostChainBackend`, without the starter's facilitator server.

## Revision 1: spec-review resolutions (supersede the text above where they conflict)

The review answered four open questions from the SDK code:

- A `price-ref` option carries no startup `extra`, and the Cardano contributor adds `confirmationPolicy` only when the YAML declares it. Risk #2 therefore can't happen unless the YAML sets a level.
- With `expose-http: false`, the facilitator beans still exist.
- `url()` includes the query string.
- The hooks receive an `HttpTransportContext`.

**B1. Offer assertions follow `flow.ts`, not raw keys.**
- Core strips `assetTransferMethod: "default"` from wire `extra`, as TS does. The tests assert `(extra.assetTransferMethod ?? "default") == "default"`.
- The level test uses levels 0 and 3. Neither is 1 (`flow.ts`' fallback), and neither is the runtime default, so a price that ignores the query fails.
- The Risk #2 fallback becomes a rule: the YAML sets no `cardano.l1-confirmations` and no `extra.confirmationPolicy`. A test asserts that the offer for `confirmations=0` says 0.

**B2. Facilitator discovery runs before Spring starts.**
- The `/supported` wait (20 × 500 ms) and the `/health` read run in an `EnvironmentPostProcessor`, ordered after `ConfigDataEnvironmentPostProcessor` so it sees the imported `.env`.
- It computes and sets `x402.facilitators[0].timeout` and `x402.facilitators[0].verify-timeout`, both to TS's single timeout (`server.ts:30`), and validates `FACILITATOR_TIMEOUT_MS ≥ wait + 15 s` there.
- The `ApplicationRunner` keeps only the checks that need beans: the range from `/supported` and `L1_CONFIRMATIONS` within it.
- A unit test with a JDK `HttpServer` fake covers the post-processor:
  - a `/health` wait of 100000 gives a timeout of 145 s;
  - a 404 `/health` falls back to 75000 and gives 120 s;
  - an override below wait + 15 s fails.

**N1/N2 (second review). One property source owns the facilitator entry, and tests can bypass discovery.**
- Spring binds a list from a single source. `application.yml` therefore declares **no** `x402.facilitators`. The post-processor adds one highest-precedence source holding the whole `x402.facilitators[0]` entry: `url` (from `FACILITATOR_URL`, default `http://localhost:4022`), `timeout` and `verify-timeout`.
- Test: `FacilitatorDiscoveryTest` boots a context against a fake facilitator. It asserts that the bound `X402Properties.facilitators().get(0)` has the expected url, timeout and verifyTimeout, not only that the computed numbers are right.
- `demo.facilitator-discovery.enabled=false` skips the wait. Tests set that flag in `@SpringBootTest(properties=…)`, and supply the stub's whole `x402.facilitators[0]` entry (url, timeout, verify-timeout) through one `@DynamicPropertySource`. `FacilitatorDiscoveryTest` runs with discovery on, so it starts the app with `SpringApplicationBuilder.run("--FACILITATOR_URL=http://127.0.0.1:" + port)`.
- The post-processor registers in `META-INF/spring.factories` with `getOrder() > ConfigDataEnvironmentPostProcessor.ORDER` and logs through `DeferredLogFactory`.
- This replaces Task 2's `StartupChecks` bullets on the facilitator wait, `/health` and timeouts. The runner keeps only the range and `L1_CONFIRMATIONS` checks.

**Adopted optional items:**
- **Facilitator jar:** `x402.enabled: false`, so no resource server is built there.
- **Atomic claim:** `claim` and `rememberVerification` become one `synchronized claimAndRemember` method. An exception in a hook is caught and turned into an explicit abort, because core logs and ignores hook exceptions. `#undecodableTransactionAborts` stays.
- **Cache-Control test:** asserts the header *contains* `no-store`; a paid 200 carries `no-store, private`.
- **Known difference, documented in the README and this plan:** a facilitator timeout or connection error is a 502 with no receipt on Java, while TS sends a receipt with an empty transaction. `flow.ts` treats both as unknown and retryable, so the browser keeps the payment either way.
- **Test signing:** uses the `walletProvider` seam in `ClientCardanoSignerConfig` with stubbed protocol parameters and UTxOs. There is no in-memory chain backend.
- **Query parsing:** one parser, shared by the filter and the price, rejects repeated `confirmations` or `requestId` keys with 400, as TS does.

## Assumed / Unsure / Skipped

- **Assumed:**
  - The TS server and facilitator behaviour is the specification.
  - The frontend never calls the facilitator directly.
  - The x402 e2e `.env` still holds a funded `CLIENT_CARDANO_MNEMONIC`.
- **Unsure:**
  1. Whether the post-processor's blocking wait (up to 10 s, before Spring starts) behaves well under `concurrently`. Jars are prebuilt, so the facilitator should be up in about 3 s.
  2. Whether a Java cold start (about 3 s per jar) fits the server's 10 s facilitator wait. The jars are prebuilt, so it should.
- **Skipped:** the Sokosumi proxy, Playwright against the Java stack, CI, a Java Masumi agent, and the Go variant merge.

## Implementation log (2026-10-13)

Deviations from the plan, each forced by evidence:

- **`.env` loading:** a small `java/dotenv` module replaces `spring.config.import=…[.properties]`. The user's `server/.env` has an inline comment after `SERVER_CARDANO_ADDRESS`. Node's dotenv strips it, but properties syntax keeps it, so the first live start failed with an invalid bech32 address. `Dotenv` ports dotenv 16's `LINE` regex unchanged. `DotenvTest` covers it, and Node's `dotenv.parse` gives identical output on the same sample. Both apps load their file in their `EnvironmentPostProcessor`, with the lowest precedence, so real environment variables win.
- **`StartupChecks`:** none. `ServerEnvironment` (the post-processor) does the env validation and discovery, and `DemoState` checks the facilitator kind, range and `L1_CONFIRMATIONS` when it is created.
- **Facilitator wire handling:** reuses the SDK's `FacilitatorHttpHandler` at base path `""`. The demo controller only rewrites 400 and 500 bodies to the TS texts and runs `SettleGuard` on a 200 settle. The SDK handler also requires `x402Version` in the body; every x402 resource server sends it.
- **Test buyer:** needs explicit spend controls for lovelace and USDM, as `flow.ts` sets them.

Verification:

- `cd java && mvn -B verify`: 45 tests (dotenv 3, facilitator 15, server 27), exit 0.
- Red-first was not followed for the server: those tests were written after the code. Instead, four mutation checks each turned the targeted test red:
  - the price ignoring `?confirmations`;
  - no verify skip on resume;
  - no duplicate check;
  - a hook failure proceeding.

  The code was restored and diff-checked afterwards.
- Live on preprod, against the Java facilitator and Java server with the user's `.env` files: the smoke client paid `/api/message?confirmations=1`. Result: 200, receipt success, tx `42c1b6b0cd46b5ffaab16246ec8cb71ccc0cc12399c594640e61f258cd93d558`.
- Java and TS stacks, compared with `jq -S`: identical for `GET :4021/health`, `/demo/config`, `:4022/health` and `/supported`, the decoded 402 `PAYMENT-REQUIRED`, the 400 bodies for config, query and facilitator errors, and `HEAD` → 405.
- `npm run dev:java`: all three services up in 7 s.
- `npm run typecheck` passes, `npm test` passes 132/132, and `npm run verify:docs` reports OK.

**Code review (code-reviewer, 2026-10-13):** nothing blocking. Fixed:

- **S1:** `/api/message;x` and `/api/m%65ssage` reached the paid handlers through Spring and bypassed the filter. They now return 404, as in Express. Test: `pathVariantsAreNotPaidRoutes`; it fails with the fix removed.
- **S2:** the Masumi upstream path was built from the request URI. It is now a literal per mapping. Test: `pathVariantsStillForwardTheFixedPath`.
- **O1:** `ACCEPT_MEMPOOL` is enabled only for exactly `"true"`.
- **O2:** an empty `PORT=` falls back to 4021/4022.
- **O4:** every OPTIONS request gets 204.
- **O5:** the expiry lookup runs on its own daemon threads and is cancelled on timeout.
- **O6:** the Masumi deadline covers the body, and the client speaks HTTP/1.1.
- **New tests:** a changed fingerprint is verified again; Masumi 502 and 504.

O3 is not changed: empty query pairs (`?a&&b`) return 400 on Java, while Express ignores them. `flow.ts` never sends them.

After the fixes:

- `mvn -B verify`: 52 tests (3 + 16 + 33), exit 0.
- A second live payment settled, tx `c0d28c01a2e1b506af4c218332ad8652a8e67c53a6cd2cdd1db4dc3d87d249e8`.
