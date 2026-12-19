#!/bin/sh
# Build from a clean allowlist. No browser profiles, developer files or credentials.
set -eu
cd "$(dirname "$0")/.."
temp="$(mktemp -d)"
work="$temp/site-signal-relay"
trap 'rm -rf "$temp"' EXIT
output="$PWD/site-signal-relay.mcpb"
mkdir -p "$work/browser"
cp manifest.json package.json package-lock.json relay.mjs sqlite.mjs schema.sql "$work/"
cp browser/desk.mjs browser/inspect.mjs browser/mcp.mjs browser/panel.html "$work/browser/"
(cd "$work" && npm ci --omit=dev --ignore-scripts --no-fund --no-audit)
rm -rf "$work/node_modules/.bin"
npm exec --yes --ignore-scripts --package=@anthropic-ai/mcpb@2.1.2 -- mcpb validate "$work/manifest.json"
npm exec --yes --ignore-scripts --package=@anthropic-ai/mcpb@2.1.2 -- mcpb pack "$work" "$output"
