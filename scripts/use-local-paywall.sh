#!/bin/sh
# Copy the unreleased Cardano browser paywall (@x402/paywall/cardano) from an x402
# checkout into server/local-paywall/. The server loads it when present.
# Usage: npm run paywall:local   (X402_DIR overrides the checkout location)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
x402="${X402_DIR:-$root/../x402/.claude/worktrees/feat+cardano-paywall}"
dist="$x402/typescript/packages/http/paywall/dist/esm/cardano"
target="$root/server/local-paywall"

if [ ! -f "$dist/index.js" ]; then
  echo "No paywall build at $dist." >&2
  echo "Build it first: cd $x402/typescript && pnpm install && pnpm --filter @x402/paywall build" >&2
  echo "or point X402_DIR at your x402 checkout." >&2
  exit 1
fi
# A build without the generated page template only renders a placeholder: render a probe (offline).
if ! node --input-type=module -e '
  const { createCardanoPaywall } = await import(process.argv[1]);
  const req = { scheme: "exact", network: "cardano:preprod", asset: "lovelace", amount: "1", payTo: "x", maxTimeoutSeconds: 600 };
  const html = createCardanoPaywall({ fetch: async () => new Response("[]") }).generateHtml(req, { x402Version: 2, accepts: [req], resource: { url: "x" } }, {});
  process.exit(html.includes("generate full template") || html.length < 100000 ? 1 : 0);
' "file://$dist/index.js" 2>/dev/null; then
  echo "The build at $dist has no Cardano page template. Run pnpm build:paywall in the paywall package, then rebuild." >&2
  exit 1
fi
mkdir -p "$target"
rm -f "$target/index.js.map"
cp "$dist/index.js" "$target/index.js"
[ -f "$dist/index.js.map" ] && cp "$dist/index.js.map" "$target/index.js.map"
echo "Copied the Cardano paywall to server/local-paywall/. Restart the server to use it."
