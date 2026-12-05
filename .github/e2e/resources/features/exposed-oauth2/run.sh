#!/usr/bin/env bash
# Copyright 2025-2026 Naftiko
#
# Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
# in compliance with the License. You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software distributed under the License
# is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
# or implied. See the License for the specific language governing permissions and limitations under
# the License.
# run.sh — E2E tests for the exposed-oauth2 feature
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

OAUTH2_PORT=3001
BEARER_PORT=3002
SEARCH_PORT=3003
GUEST_PORT=3004

echo "================================================================"
echo "Feature: exposed-oauth2 (OAuth2.1 on :$OAUTH2_PORT + bearer on :$BEARER_PORT + tool search on :$SEARCH_PORT + guest access on :$GUEST_PORT)"
echo "================================================================"

# ── 1. Obtain credentials ─────────────────────────────────────────────────────
# OAuth2 port: two independent Keycloak JWTs
VALID_TOKEN=$(mint_token)
if [ -z "$VALID_TOKEN" ] || [ "$VALID_TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi
echo "  VALID_TOKEN minted (Keycloak)"

REFRESHED_TOKEN=$(mint_token)
echo "  REFRESHED_TOKEN minted (independent JWT)"

# Bearer port: static token. The workflow has already written it into
# secrets.yaml before starting the container — do NOT write it here. Ikanos
# resolves file:// binds once, synchronously, at capability construction
# (BindingResolver.resolve), so a write issued after start_ikanos only lands in
# time by luck of JVM startup being slower than sed.
STATIC_TOKEN="${MCP_SERVER_TOKEN}"

# ── 2. Wait for readiness ─────────────────────────────────────────────────────
assert_ready mcp "$OAUTH2_PORT" "$VALID_TOKEN"
assert_ready mcp "$BEARER_PORT" "$STATIC_TOKEN"
assert_ready mcp "$SEARCH_PORT" "$VALID_TOKEN"
assert_ready mcp "$GUEST_PORT" "$VALID_TOKEN"

# ── OAuth2.1 surface (port 3001) — JWKS validation ───────────────────────────
run_mcp_test "oauth2-list-ships" "list-ships" "$OAUTH2_PORT" "{}" "$VALID_TOKEN" \
  'type == "array"' \
  'length > 0' \
  '.[0] | has("imo")' \
  '.[0] | has("name")' \
  '.[0] | has("status")'

run_mcp_test "oauth2-list-ships-filter-active" "list-ships" "$OAUTH2_PORT" '{"status":"active"}' "$VALID_TOKEN" \
  'type == "array"' \
  'length > 0' \
  'all(.[]; .status == "active")'

run_mcp_test "oauth2-get-ship" "get-ship" "$OAUTH2_PORT" '{"imo":"IMO-9321483"}' "$VALID_TOKEN" \
  'type == "object"' \
  'has("imo")' 'has("name")' 'has("type")' 'has("flag")' 'has("status")' \
  '.imo == "IMO-9321483"'

run_auth_test "oauth2-valid-token-200"     "list-ships" "$OAUTH2_PORT" "{}" "$VALID_TOKEN"               200
run_auth_test "oauth2-refreshed-token-200" "list-ships" "$OAUTH2_PORT" "{}" "$REFRESHED_TOKEN"           200
run_auth_test "oauth2-invalid-token-401"   "list-ships" "$OAUTH2_PORT" "{}" "this-is-not-a-valid-token"  401

# ── OAuth Client Credentials extension (#1294) ────────────────────────────────
# The adapter declares machineClients: true, and VALID_TOKEN is a machine
# client's token (client_credentials grant), so server/discover must list
# io.modelcontextprotocol/oauth-client-credentials in capabilities.extensions.
echo ""
echo "  Test: oauth2-discover-client-credentials-extension  (server/discover, port: $OAUTH2_PORT)"
DISCOVER=$(curl -s "http://localhost:$OAUTH2_PORT" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $VALID_TOKEN" \
  -H "MCP-Protocol-Version: $MCP_VERSION" \
  -H "Mcp-Method: server/discover" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)
if echo "$DISCOVER" | jq -e \
    '.result.capabilities.extensions["io.modelcontextprotocol/oauth-client-credentials"] == {}' \
    > /dev/null 2>&1; then
  echo "  PASS ✓ — oauth2-discover-client-credentials-extension"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — server/discover does not list io.modelcontextprotocol/oauth-client-credentials"
  echo "    Body: $DISCOVER"
  FAILED=$((FAILED + 1))
fi
# ── MCP prompt with a snake_case name (#1305) ─────────────────────────────────
run_mcp_request_test "oauth2-prompts-list-snake-case" "prompts/list" "" "$OAUTH2_PORT" '{}' \
  "$VALID_TOKEN" \
  'any(.prompts[]; .name == "ship_brief")'

run_mcp_request_test "oauth2-prompts-get-snake-case" "prompts/get" "ship_brief" "$OAUTH2_PORT" \
  '{"name":"ship_brief","arguments":{"imo":"IMO-9321483"}}' "$VALID_TOKEN" \
  '.messages | length == 1' \
  '.messages[0].role == "user"' \
  '.messages[0].content.text == "Brief me on the ship IMO-9321483: status, flag and next port call."'

# ── Guest access surface (port 3004) — authentication.required: false (#1291) ─
# No Authorization header at all. list-ships is access: anonymous, so it runs; get-ship keeps
# the adapter default, so it is refused with the oauth2 challenge (Bearer + resource_metadata).
guest_call() {
  local TOOL="$1" ARGS="$2" OUT="$3"
  curl -s -D "$OUT.headers" -o "$OUT.body" -w "%{http_code}" "http://localhost:$GUEST_PORT"     -H "Content-Type: application/json"     -H "Accept: application/json, text/event-stream"     -H "MCP-Protocol-Version: $MCP_VERSION"     -H "Mcp-Method: tools/call"     -H "Mcp-Name: $TOOL"     -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$TOOL\",\"arguments\":$ARGS,\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true
}

echo ""
echo "  Test: oauth2-guest-anonymous-tool-200  (list-ships without a token, port: $GUEST_PORT)"
GUEST_OUT=$(mktemp)
GUEST_STATUS=$(guest_call "list-ships" "{}" "$GUEST_OUT")
if [ "$GUEST_STATUS" = "200" ]     && jq -e '.result.isError != true and (.result.content[0].text | fromjson | length > 0)'       "$GUEST_OUT.body" > /dev/null 2>&1; then
  echo "  PASS ✓ — oauth2-guest-anonymous-tool-200"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected HTTP 200 with ships, got $GUEST_STATUS"
  echo "    Body: $(cat "$GUEST_OUT.body" 2>/dev/null)"
  FAILED=$((FAILED + 1))
fi

echo ""
echo "  Test: oauth2-guest-protected-tool-401  (get-ship without a token, port: $GUEST_PORT)"
GUEST_STATUS=$(guest_call "get-ship" '{"imo":"IMO-9321483"}' "$GUEST_OUT")
GUEST_CHALLENGE=$(grep -i '^www-authenticate:' "$GUEST_OUT.headers" | tr -d '' || true)
if [ "$GUEST_STATUS" = "401" ]     && echo "$GUEST_CHALLENGE" | grep -qi 'bearer'     && echo "$GUEST_CHALLENGE" | grep -q 'resource_metadata='; then
  echo "  PASS ✓ — oauth2-guest-protected-tool-401 ($GUEST_CHALLENGE)"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected HTTP 401 with a Bearer challenge carrying resource_metadata;"     "got $GUEST_STATUS, '$GUEST_CHALLENGE'"
  FAILED=$((FAILED + 1))
fi
rm -f "$GUEST_OUT" "$GUEST_OUT.body" "$GUEST_OUT.headers"

# A caller with a token still reaches the protected tool on the same adapter.
run_auth_test "oauth2-guest-protected-tool-valid-token-200" "get-ship" "$GUEST_PORT"   '{"imo":"IMO-9321483"}' "$VALID_TOKEN" 200

# ── MCP prompt with an embedded resource and an image (#1212) ─────────────────
run_mcp_request_test "oauth2-prompts-get-resource-and-image" "prompts/get" "ship_record" \
  "$OAUTH2_PORT" '{"name":"ship_record","arguments":{"imo":"IMO-9321483"}}' "$VALID_TOKEN" \
  '.messages | length == 3' \
  '.messages[0].content.type == "resource"' \
  '.messages[0].content.resource.uri == "shipyard://ships/IMO-9321483"' \
  '.messages[0].content.resource.mimeType == "application/json"' \
  '.messages[0].content.resource.text | fromjson | .imo_number == "IMO-9321483"' \
  '.messages[1].content.type == "image"' \
  '.messages[1].content.mimeType == "image/png"' \
  '.messages[1].content.data | startswith("iVBORw0KGgo")' \
  '.messages[2].content.text == "Review the registry record and the flag above."'

# ── Bearer surface (port 3002) — static token validation ─────────────────────
run_auth_test "bearer-valid-token-200"   "list-ships" "$BEARER_PORT" "{}" "$STATIC_TOKEN"             200
run_auth_test "bearer-invalid-token-401" "list-ships" "$BEARER_PORT" "{}" "this-is-not-a-valid-token"  401

# ── Tool search surface (port 3003) — requiredScopes in search results (#1296) ─
# Deferred mode needs the ikanos-tool-search -all jar the workflow mounts in /app/lib.
# The search result's text block is the JSON of its structuredContent: {"tools": [...]}.
# get-ship declares authorization.scopes, so it lists them; list-ships requires nothing.
run_mcp_test "oauth2-search-tools-required-scopes" "search-tools" "$SEARCH_PORT" \
  '{"query":"ship ships list retrieve details","limit":10}' "$VALID_TOKEN" \
  '.tools | map(.name) | index("get-ship") != null' \
  '.tools | map(.name) | index("list-ships") != null' \
  '.tools[] | select(.name == "get-ship") | .requiredScopes == ["ships:read"]' \
  '.tools[] | select(.name == "list-ships") | has("requiredScopes") | not'

# ── MCP Server Card (SEP-2127) on the OAuth2 surface — public, no token ───────
echo ""
echo "  Test: oauth2-server-card  (GET http://localhost:$OAUTH2_PORT/server-card)"
CARD_HEADERS=$(mktemp)
CARD_STATUS=$(curl -s -D "$CARD_HEADERS" -o /tmp/server_card -w "%{http_code}" \
  "http://localhost:$OAUTH2_PORT/server-card" || true)
CARD_ETAG=$(grep -i '^etag:' "$CARD_HEADERS" | tr -d '\r' | cut -d' ' -f2- || true)
CARD_URL=$(jq -r '.remotes[0].url // empty' /tmp/server_card 2>/dev/null || true)
rm -f "$CARD_HEADERS"
if [ "$CARD_STATUS" = "200" ] && [ -n "$CARD_ETAG" ] && [ "$CARD_URL" = "http://ikanos-e2e" ]; then
  echo "  PASS ✓ — oauth2-server-card (ETag $CARD_ETAG, url $CARD_URL)"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected 200, an ETag and the resource as url;" \
    "got $CARD_STATUS, ETag '$CARD_ETAG', url '$CARD_URL'"
  echo "    Body: $(cat /tmp/server_card 2>/dev/null)"
  FAILED=$((FAILED + 1))
fi

# A revalidation with the ETag gets 304 Not Modified.
echo ""
echo "  Test: oauth2-server-card-304"
CARD_304=$(curl -s -o /dev/null -w "%{http_code}" -H "If-None-Match: $CARD_ETAG" \
  "http://localhost:$OAUTH2_PORT/server-card" || true)
if [ "$CARD_304" = "304" ]; then
  echo "  PASS ✓ — oauth2-server-card-304"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected HTTP 304 with If-None-Match, got $CARD_304"
  FAILED=$((FAILED + 1))
fi

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
