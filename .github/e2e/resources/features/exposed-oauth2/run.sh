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

echo "================================================================"
echo "Feature: exposed-oauth2 (OAuth2.1 on :$OAUTH2_PORT + bearer on :$BEARER_PORT)"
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

# ── MCP prompt with a snake_case name (#1305) ─────────────────────────────────
run_mcp_request_test "oauth2-prompts-list-snake-case" "prompts/list" "" "$OAUTH2_PORT" '{}' \
  "$VALID_TOKEN" \
  'any(.prompts[]; .name == "ship_brief")'

run_mcp_request_test "oauth2-prompts-get-snake-case" "prompts/get" "ship_brief" "$OAUTH2_PORT" \
  '{"name":"ship_brief","arguments":{"imo":"IMO-9321483"}}' "$VALID_TOKEN" \
  '.messages | length == 1' \
  '.messages[0].role == "user"' \
  '.messages[0].content.text == "Brief me on the ship IMO-9321483: status, flag and next port call."'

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
