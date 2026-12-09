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
# run.sh — E2E tests for the consumed-oauth2 feature
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET
# prepare.sh has registered the Keycloak clients, and started the upstream MCP server and the
# upstream GraphQL API.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3003
trap 'docker rm -f ikanos-e2e-rs ikanos-e2e-gql > /dev/null 2>&1 || true' EXIT

echo "================================================================"
echo "Feature: consumed-oauth2 (tools on :$PORT, API on :3005, upstream MCP server on :3004)"
echo "================================================================"

# The exposed surface is open: the tokens under test are the ones the adapters send upstream
assert_ready mcp "$PORT" "unused"

# Each tool calls Keycloak's userinfo with the adapter's own token: an answer with a subject
# means the token was fetched with that client authentication, and Keycloak accepted it.
run_mcp_test "client-secret-basic" "whoami-basic"   "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "client-secret-post"  "whoami-post"    "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "private-key-jwt"     "whoami-jwt"     "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "refresh-token"       "whoami-refresh" "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'

# The upstream MCP server needs a token audienced for it: the adapter sends the canonical URI of
# its endpoint as the RFC 8707 resource, and Keycloak puts it in the token's audience
run_mcp_test "mcp-with-resource-indicator" "list-ships-upstream" "$PORT" "{}" "unused" \
  'type == "array"' 'length > 0'

# Authorization server discovery (#1220): the upstream's protected resource metadata is on plain
# HTTP, so the engine refuses to follow it. The call fails without any token request, and the
# engine's log names the URL and the rule. Here the URL of the 401 challenge and the well-known
# fallback are the same, so this case pins the https refusal end to end, not the reading of the
# challenge (McpOAuth2DiscoveryTest covers that). The complete case, over TLS, follows.
echo ""
echo "  Test: mcp-discovery-refuses-plain-http-metadata  (type: mcp, tool: list-ships-discovered, port: $PORT)"
DISCOVERY_RESPONSE=$(curl -s "http://localhost:$PORT" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer unused" \
  -H "MCP-Protocol-Version: $MCP_VERSION" \
  -H "Mcp-Method: tools/call" \
  -H "Mcp-Name: list-ships-discovered" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list-ships-discovered\",\"arguments\":{},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)
DISCOVERY_ERROR=$(echo "$DISCOVERY_RESPONSE" | jq -r '.result.isError // false')
DISCOVERY_LOG=$(docker logs "$IKANOS_CONTAINER" 2>&1 | grep "consumes 'upstream-mcp-discovery'" || true)
if [ "$DISCOVERY_ERROR" = "true" ] \
  && echo "$DISCOVERY_LOG" | grep -q "must be https://" \
  && echo "$DISCOVERY_LOG" | grep -q "http://localhost:3004/.well-known/oauth-protected-resource"; then
  echo "  PASS ✓ — mcp-discovery-refuses-plain-http-metadata"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected an error result and a log line naming the plain-HTTP metadata URL"
  echo "    Response: $DISCOVERY_RESPONSE"
  echo "    Log: $DISCOVERY_LOG"
  FAILED=$((FAILED + 1))
fi

# Authorization server discovery over loopback HTTP (#1337): the adapter declares no tokenEndpoint,
# only Keycloak's realm as issuer and allowLoopbackHttpDiscovery. The upstream's token must be
# audienced for it, so a list of ships means discovery found the token endpoint and the engine
# used it. The engine logged a WARN for the flag, naming the adapter and nothing else.
run_mcp_test "mcp-loopback-http-discovery" "list-ships-loopback-discovered" "$PORT" "{}" "unused" \
  'type == "array"' 'length > 0'
echo ""
echo "  Test: mcp-loopback-http-discovery-warns  (engine log)"
LOOPBACK_WARNINGS=$(docker logs "$IKANOS_CONTAINER" 2>&1 | grep "allowLoopbackHttpDiscovery is on" || true)
if [ "$(echo "$LOOPBACK_WARNINGS" | grep -c .)" = "1" ] \
  && echo "$LOOPBACK_WARNINGS" | grep -q "consumes 'upstream-mcp-loopback-discovery'" \
  && ! echo "$LOOPBACK_WARNINGS" | grep -q -e "localhost" -e "8180" -e "ikanos-e2e-mcp"; then
  echo "  PASS ✓ — mcp-loopback-http-discovery-warns"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected a WARN naming only the namespace"
  echo "    Log: $LOOPBACK_WARNINGS"
  FAILED=$((FAILED + 1))
fi

# A contract adapter (#1295): the GraphQL API accepts only a token Keycloak accepts, and refuses
# the first one it accepts with a 200 and an UNAUTHENTICATED error on the whole request. The call
# succeeds with a renewed token: the adapter fetched and sent its token from the client module in
# /app/lib, recognised the GraphQL refusal, renewed the token and sent the document once more.
run_mcp_test "graphql-token-renewed-after-refusal" "whoami-graphql" "$PORT" "{}" "unused" \
  'type == "object"' '.whoami.sub | length > 0' '.whoami.renewed == true'
GQL_STATS=$(curl -s "http://localhost:3006/stats" || true)
echo ""
echo "  Test: graphql-one-refusal-one-answer  (upstream stats)"
if echo "$GQL_STATS" | jq -e '.refusals == 1 and .answers == 1' > /dev/null 2>&1; then
  echo "  PASS ✓ — graphql-one-refusal-one-answer"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected one refusal and one answer: $GQL_STATS"
  FAILED=$((FAILED + 1))
fi

# No token can be obtained (nothing listens on the token endpoint): the call answers 503 with
# Retry-After, and the API is never called.
echo ""
echo "  Test: graphql-token-endpoint-down-503  (type: rest, GET :3005/graphql-down/whoami)"
DOWN_HEADERS=$(curl -s -D - -o /dev/null "http://localhost:3005/graphql-down/whoami" || true)
DOWN_STATUS=$(echo "$DOWN_HEADERS" | head -n 1 | awk '{print $2}')
GQL_STATS_AFTER=$(curl -s "http://localhost:3006/stats" || true)
if [ "$DOWN_STATUS" = "503" ] \
  && echo "$DOWN_HEADERS" | grep -qi '^retry-after:' \
  && [ "$GQL_STATS_AFTER" = "$GQL_STATS" ]; then
  echo "  PASS ✓ — graphql-token-endpoint-down-503"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected 503 with Retry-After, and no call to the API"
  echo "    Status: $DOWN_STATUS"
  echo "    Headers: $(echo "$DOWN_HEADERS" | tr -d '\r' | tr '\n' ' ')"
  echo "    Upstream stats before: $GQL_STATS, after: $GQL_STATS_AFTER"
  FAILED=$((FAILED + 1))
fi

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
