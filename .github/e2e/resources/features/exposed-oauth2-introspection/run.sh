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
# run.sh — E2E tests for the exposed-oauth2-introspection feature (#1444)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET
#
# The workflow runs prepare.sh and starts ikanos before calling this script, and stops it after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

INTROSPECTED_PORT=3001
UNREACHABLE_PORT=3002
KC_REALM="http://localhost:8180/realms/e2e-test"

echo "================================================================"
echo "Feature: exposed-oauth2-introspection (introspection on :$INTROSPECTED_PORT + unreachable endpoint on :$UNREACHABLE_PORT)"
echo "================================================================"

# ── 1. Obtain credentials ─────────────────────────────────────────────────────
VALID_TOKEN=$(mint_token)
if [ -z "$VALID_TOKEN" ] || [ "$VALID_TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi
echo "  VALID_TOKEN minted (Keycloak)"

# ── 2. Wait for readiness ─────────────────────────────────────────────────────
assert_ready mcp "$INTROSPECTED_PORT" "$VALID_TOKEN"

# ── Introspection surface (port 3001) ─────────────────────────────────────────
run_mcp_test "introspection-list-ships" "list-ships" "$INTROSPECTED_PORT" "{}" "$VALID_TOKEN" \
  'type == "array"' \
  'length > 0' \
  '.[0] | has("imo")'

run_auth_test "introspection-valid-token-200" "list-ships" "$INTROSPECTED_PORT" "{}" \
  "$VALID_TOKEN" 200
run_auth_test "introspection-unknown-token-401" "list-ships" "$INTROSPECTED_PORT" "{}" \
  "this-is-not-a-token-keycloak-issued" 401

# A token revoked at Keycloak before it expires (RFC 7009) is inactive: introspection refuses it,
# where JWKS validation would accept it until its exp. It was never used, so nothing is cached.
REVOKED_TOKEN=$(mint_token)
curl -sf -o /dev/null -u "ikanos-e2e:${KC_CLIENT_SECRET}" \
  -d "token=${REVOKED_TOKEN}" -d "token_type_hint=access_token" \
  "$KC_REALM/protocol/openid-connect/revoke" || echo "  WARN: Keycloak refused the revocation"
run_auth_test "introspection-revoked-token-401" "list-ships" "$INTROSPECTED_PORT" "{}" \
  "$REVOKED_TOKEN" 401

# ── Unreachable introspection endpoint (port 3002) ────────────────────────────
# 503 with Retry-After: the client keeps a token that may still be valid, and the request is
# never let through.
echo ""
echo "  Test: introspection-unreachable-503  (tools/call, port: $UNREACHABLE_PORT)"
UNREACHABLE_HEADERS=$(mktemp)
UNREACHABLE_STATUS="000"
for _ in $(seq 1 15); do
  UNREACHABLE_STATUS=$(curl -s -D "$UNREACHABLE_HEADERS" -o /dev/null -w "%{http_code}" \
    "http://localhost:$UNREACHABLE_PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $VALID_TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: list-ships" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list-ships\",\"arguments\":{},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" \
    || true)
  [ "$UNREACHABLE_STATUS" != "000" ] && break
  sleep 2
done
if [ "$UNREACHABLE_STATUS" = "503" ] && grep -qi '^retry-after:' "$UNREACHABLE_HEADERS"; then
  echo "  PASS ✓ — introspection-unreachable-503"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected HTTP 503 with Retry-After, got $UNREACHABLE_STATUS"
  cat "$UNREACHABLE_HEADERS" | sed 's/^/    /'
  FAILED=$((FAILED + 1))
fi
rm -f "$UNREACHABLE_HEADERS"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
