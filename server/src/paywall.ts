import { existsSync } from "node:fs";
import { fileURLToPath, pathToFileURL } from "node:url";
import type { PaywallConfig, PaywallProvider } from "@x402/core/server";
import type { PaymentRequired, PaymentRequirements } from "@x402/core/types";

/** The subset of `@x402/paywall/cardano`'s handler this demo uses. */
export interface CardanoPaywallHandler {
  supports(requirement: PaymentRequirements): boolean;
  generateHtml(requirement: PaymentRequirements, paymentRequired: PaymentRequired, config: PaywallConfig): string;
  prefetch(networks?: string[]): Promise<void>;
}

export interface LoadedPaywall { provider: PaywallProvider; source: "package" | "local build" }

const NO_SUPPORTED_OFFER = "<!doctype html><title>Payment required</title><p>This resource has no offer the Cardano browser paywall can pay. Use an x402 client instead.</p>";
const DEFAULT_LOCAL_PATH = fileURLToPath(new URL("../local-paywall/index.js", import.meta.url));

/** Adapt the Cardano handler to core's provider: first supported offer, never throws for unsupported offers. */
export function toPaywallProvider(handler: CardanoPaywallHandler): PaywallProvider {
  return {
    generateHtml(paymentRequired, config) {
      const requirement = paymentRequired.accepts.find(candidate => handler.supports(candidate));
      return requirement ? handler.generateHtml(requirement, paymentRequired, config ?? {}) : NO_SUPPORTED_OFFER;
    },
  };
}

function handlerFrom(module: unknown, from: string): CardanoPaywallHandler {
  const create = (module as { createCardanoPaywall?: unknown } | null)?.createCardanoPaywall;
  const handler = typeof create === "function" ? (create as () => unknown)() : undefined;
  const shape = handler as Partial<CardanoPaywallHandler> | undefined;
  if (typeof shape?.supports !== "function" || typeof shape.generateHtml !== "function" || typeof shape.prefetch !== "function") {
    throw new Error(`${from} does not export a usable createCardanoPaywall().`);
  }
  return shape as CardanoPaywallHandler;
}

const ABSENT = new Set(["ERR_MODULE_NOT_FOUND", "ERR_PACKAGE_PATH_NOT_EXPORTED"]);

/**
 * Load the Cardano browser paywall: the published package if it has the
 * `./cardano` entry, otherwise the copy from `npm run paywall:local`.
 * Returns undefined when neither exists; a broken local copy throws.
 */
export async function loadCardanoPaywall({ packageSpecifier = "@x402/paywall/cardano", localPath = DEFAULT_LOCAL_PATH } = {}): Promise<LoadedPaywall | undefined> {
  // Non-literal specifiers: the type checker must not require either module.
  let module: unknown;
  let source: LoadedPaywall["source"] = "package";
  try {
    module = await import(packageSpecifier);
  } catch (error) {
    if (!ABSENT.has((error as { code?: string }).code ?? "")) throw error;
    if (!existsSync(localPath)) return undefined;
    try {
      module = await import(pathToFileURL(localPath).href);
    } catch (cause) {
      throw new Error(`Cannot load the local paywall build at ${localPath}. Re-run npm run paywall:local.`, { cause });
    }
    source = "local build";
  }
  const handler = handlerFrom(module, source === "package" ? packageSpecifier : localPath);
  handler.prefetch(["cardano:preprod"]).catch(error => console.warn("[paywall] protocol parameter prefetch failed", error));
  return { provider: toPaywallProvider(handler), source };
}
