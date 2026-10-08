import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test, type TestContext } from "node:test";
import type { SupportedResponse } from "@x402/core/types";
import type { PaymentRequired, PaymentRequirements } from "@x402/core/types";
import { x402Facilitator } from "@x402/core/facilitator";
import { x402Client } from "@x402/core/client";
import { decodePaymentRequiredHeader, decodePaymentResponseHeader, encodePaymentSignatureHeader } from "@x402/core/http";
import { ExactCardanoScheme as FacilitatorScheme } from "@x402/cardano/exact/facilitator";
import { ExactCardanoScheme as ClientScheme } from "@x402/cardano/exact/client";
import { createResourceApp } from "../server/src/app.ts";
import { loadCardanoPaywall, toPaywallProvider, type CardanoPaywallHandler } from "../server/src/paywall.ts";
import { createFixture, seller } from "./fixtures.ts";

const BROWSER = { Accept: "text/html,application/xhtml+xml", "User-Agent": "Mozilla/5.0 (Macintosh) Test" };
const MISSING_PACKAGE = "@x402/does-not-exist/cardano";

function recordingHandler(supported = true) {
  const calls: { requirement: PaymentRequirements; paymentRequired: PaymentRequired; config: unknown }[] = [];
  const handler: CardanoPaywallHandler = {
    supports: () => supported,
    generateHtml(requirement, paymentRequired, config) { calls.push({ requirement, paymentRequired, config }); return "<html>fake cardano paywall</html>"; },
    prefetch: async () => {},
  };
  return { handler, calls };
}

async function setup(t: TestContext, paywall?: ReturnType<typeof toPaywallProvider>) {
  const fixture = await createFixture();
  const facilitator = new x402Facilitator().register("cardano:preprod", new FacilitatorScheme(fixture.chain, { confirmationTimeoutMs: 10, confirmationPollMs: 1 }));
  const app = await createResourceApp({ facilitator: { getSupported: async () => facilitator.getSupported() as SupportedResponse, verify: (p, r) => facilitator.verify(p, r), settle: (p, r) => facilitator.settle(p, r) }, payTo: seller.sellerAddress, paywall });
  const listener = app.listen(0, "127.0.0.1");
  await new Promise<void>(resolve => listener.once("listening", resolve));
  t.after(() => { listener.closeAllConnections(); listener.close(); });
  const origin = `http://127.0.0.1:${(listener.address() as { port: number }).port}`;
  const client = x402Client.fromConfig({ schemes: [{ network: "cardano:preprod", client: new ClientScheme(fixture.client) }], spendControls: { allowedAssets: [{ network: "cardano:preprod", asset: "lovelace", maxAmountPerPayment: "5000000" }] } });
  return { ...fixture, origin, client };
}

async function tempModule(t: TestContext, source: string) {
  const dir = await mkdtemp(join(tmpdir(), "paywall-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const path = join(dir, "index.mjs");
  await writeFile(path, source);
  return path;
}

test("loader: no package and no local copy disables the paywall", async () => {
  assert.equal(await loadCardanoPaywall({ packageSpecifier: MISSING_PACKAGE, localPath: join(tmpdir(), "no-such-paywall", "index.js") }), undefined);
});

test("loader: a package without the cardano export counts as absent", async () => {
  assert.equal(await loadCardanoPaywall({ packageSpecifier: "@x402/core/no-such-subpath", localPath: join(tmpdir(), "no-such-paywall", "index.js") }), undefined);
});

test("loader: a local build provides the paywall", async t => {
  const localPath = await tempModule(t, `export function createCardanoPaywall() {
    return { supports: () => true, generateHtml: () => "<html>local</html>", prefetch: async () => {} };
  }`);
  const loaded = await loadCardanoPaywall({ packageSpecifier: MISSING_PACKAGE, localPath });
  assert.equal(loaded?.source, "local build");
  assert.equal(loaded.provider.generateHtml({ x402Version: 2, accepts: [{} as PaymentRequirements], resource: { url: "x" } } as PaymentRequired), "<html>local</html>");
});

test("loader: a corrupt or wrong-shaped local build stops startup", async t => {
  const corrupt = await tempModule(t, "export const = broken");
  await assert.rejects(loadCardanoPaywall({ packageSpecifier: MISSING_PACKAGE, localPath: corrupt }), /Cannot load the local paywall build/);
  const wrongShape = await tempModule(t, "export const somethingElse = 1;");
  await assert.rejects(loadCardanoPaywall({ packageSpecifier: MISSING_PACKAGE, localPath: wrongShape }), /does not export a usable createCardanoPaywall/);
});

test("provider: with no supported offer it returns static HTML instead of throwing", () => {
  const { handler, calls } = recordingHandler(false);
  const html = toPaywallProvider(handler).generateHtml({ x402Version: 2, accepts: [{} as PaymentRequirements], resource: { url: "x" } } as PaymentRequired);
  assert.match(html, /no offer the Cardano browser paywall can pay/);
  assert.equal(calls.length, 0);
});

test("browsers get the Cardano page with the ADA offer; API clients get JSON 402", async t => {
  const { handler, calls } = recordingHandler();
  const ctx = await setup(t, toPaywallProvider(handler));
  const page = await fetch(ctx.origin + "/paywall/report", { headers: BROWSER });
  assert.equal(page.status, 402);
  assert.equal(await page.text(), "<html>fake cardano paywall</html>");
  assert.equal(calls.length, 1);
  const { requirement, config } = calls[0];
  assert.equal(requirement.network, "cardano:preprod");
  assert.equal(requirement.asset, "lovelace");
  assert.equal(requirement.amount, "2000000");
  assert.equal(requirement.maxTimeoutSeconds, 600);
  // The SDK omits the implicit default method; the paywall accepts absent or "default".
  assert.equal(requirement.extra?.assetTransferMethod ?? "default", "default");
  assert.equal(typeof config, "object");
  assert.ok(config);

  const api = await fetch(ctx.origin + "/paywall/report");
  assert.equal(api.status, 402);
  assert.equal(decodePaymentRequiredHeader(api.headers.get("PAYMENT-REQUIRED")!).accepts[0].amount, "2000000");
  assert.equal(calls.length, 1);

  // The other routes keep core's built-in page: the provider is scoped to /paywall/report.
  const other = await fetch(ctx.origin + "/api/message", { headers: BROWSER });
  assert.equal(other.status, 402);
  assert.doesNotMatch(await other.text(), /fake cardano paywall/);
  assert.equal(calls.length, 1);

  assert.equal((await (await fetch(ctx.origin + "/demo/config")).json()).paywall, true);
});

test("the paywall route follows the demo's routing rules", async t => {
  const ctx = await setup(t, toPaywallProvider(recordingHandler().handler));
  for (const method of ["HEAD", "POST"]) {
    const response = await fetch(ctx.origin + "/paywall/report", { method });
    assert.equal(response.status, 405, method);
    assert.equal(response.headers.get("Allow"), "GET");
  }
  for (const alias of ["/Paywall/report", "/paywall/report/"]) assert.equal((await fetch(ctx.origin + alias)).status, 404, alias);
  for (const query of ["?requestId=x", "?=1"]) assert.equal((await fetch(ctx.origin + "/paywall/report" + query)).status, 400, query);
});

test("the paywall offer keeps its startup confirmation level after /demo/config changes", async t => {
  const ctx = await setup(t, toPaywallProvider(recordingHandler().handler));
  const quote = decodePaymentRequiredHeader((await fetch(ctx.origin + "/paywall/report")).headers.get("PAYMENT-REQUIRED")!);
  const changed = await fetch(ctx.origin + "/demo/config", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ l1Confirmations: 3 }) });
  assert.equal(changed.status, 200);
  const after = decodePaymentRequiredHeader((await fetch(ctx.origin + "/paywall/report")).headers.get("PAYMENT-REQUIRED")!);
  assert.deepEqual(after.accepts[0].extra?.confirmationPolicy, quote.accepts[0].extra?.confirmationPolicy);
  const header = encodePaymentSignatureHeader(await ctx.client.createPaymentPayload(quote));
  const paid = await fetch(ctx.origin + "/paywall/report", { headers: { "PAYMENT-SIGNATURE": header } });
  assert.equal(paid.status, 200, await paid.clone().text());
});

test("one payment cannot buy both /api/message and the paywall report", async t => {
  const ctx = await setup(t, toPaywallProvider(recordingHandler().handler));
  const quote = decodePaymentRequiredHeader((await fetch(ctx.origin + "/api/message")).headers.get("PAYMENT-REQUIRED")!);
  const header = encodePaymentSignatureHeader(await ctx.client.createPaymentPayload(quote));
  assert.equal((await fetch(ctx.origin + "/api/message", { headers: { "PAYMENT-SIGNATURE": header } })).status, 200);
  const reused = await fetch(ctx.origin + "/paywall/report", { headers: { "PAYMENT-SIGNATURE": header } });
  assert.notEqual(reused.status, 200);
  assert.doesNotMatch(await reused.text(), /Paid report/);
  assert.equal(ctx.state.broadcasts, 1);
});

test("without a paywall the route answers 404 with a hint", async t => {
  const ctx = await setup(t);
  const response = await fetch(ctx.origin + "/paywall/report", { headers: BROWSER });
  assert.equal(response.status, 404);
  assert.match((await response.json()).error, /npm run paywall:local/);
  assert.equal((await (await fetch(ctx.origin + "/demo/config")).json()).paywall, false);
});

test("a paid request returns the HTML report and a replay returns the same body", async t => {
  const ctx = await setup(t, toPaywallProvider(recordingHandler().handler));
  const quote = await fetch(ctx.origin + "/paywall/report");
  const header = encodePaymentSignatureHeader(await ctx.client.createPaymentPayload(decodePaymentRequiredHeader(quote.headers.get("PAYMENT-REQUIRED")!)));
  const paid = await fetch(ctx.origin + "/paywall/report", { headers: { "PAYMENT-SIGNATURE": header } });
  assert.equal(paid.status, 200, await paid.clone().text());
  assert.match(paid.headers.get("Content-Type")!, /text\/html/);
  assert.equal(decodePaymentResponseHeader(paid.headers.get("PAYMENT-RESPONSE")!).success, true);
  const body = await paid.text();
  assert.match(body, /Paid report/);
  const replay = await fetch(ctx.origin + "/paywall/report", { headers: { "PAYMENT-SIGNATURE": header } });
  assert.equal(await replay.text(), body);
  assert.equal(ctx.state.broadcasts, 1);
});
