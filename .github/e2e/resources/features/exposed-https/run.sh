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
# run.sh — E2E tests for the exposed-https feature
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after. prepare.sh wrote the
# certificate the adapter serves to $SECRETS_DIR/exposed-https-ca.pem, which curl trusts here.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
CA="${SECRETS_DIR}/exposed-https-ca.pem"
URL="https://localhost:$PORT"

echo "================================================================"
echo "Feature: exposed-https (MCP adapter over TLS on localhost:$PORT)"
echo "================================================================"

# mcp_https METHOD PARAMS [CURL_ARGS...]
# Sends an MCP request over HTTPS, trusting only the feature's certificate. PARAMS is the params
# object without _meta.
mcp_https() {
  local METHOD="$1" PARAMS="$2"
  shift 2
  local BODY
  BODY=$(jq -cn --arg method "$METHOD" --arg version "$MCP_VERSION" --argjson params "$PARAMS" \
    '{jsonrpc: "2.0", id: 1, method: $method,
      params: ($params + {_meta: {"io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {}}})}')
  curl -s --cacert "$CA" "$URL" "$@" \
    -H "Content-Type: application/json" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: $METHOD" \
    -d "$BODY"
}

# ── Readiness: assert_ready polls over plain HTTP, so poll over HTTPS here ─────
echo "  Waiting for the MCP server over HTTPS on port $PORT..."
READY=false
for _ in $(seq 1 30); do
  if mcp_https "tools/list" '{}' 2>/dev/null | jq -e '.result.tools' > /dev/null 2>&1; then
    READY=true; break
  fi
  sleep 2
done
if [ "$READY" != "true" ]; then
  echo "  FAIL: the MCP server did not answer over HTTPS on port $PORT"
  docker logs "$IKANOS_CONTAINER"
  exit 1
fi
echo "  MCP server is ready over HTTPS on port $PORT"

# ── 1. tools/list over HTTPS, with the certificate verified ───────────────────
echo ""
echo "  Test: exposed-https-tools-list  (type: mcp over https)"
RESPONSE=$(mcp_https "tools/list" '{}' || true)
if echo "$RESPONSE" | jq -e '.result.tools | map(.name) | index("hello") != null' > /dev/null 2>&1; then
  echo "  PASS ✓ — exposed-https-tools-list"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — tools/list did not list hello. Raw: $RESPONSE"
  FAILED=$((FAILED + 1))
fi

# ── 2. tools/call over HTTPS ──────────────────────────────────────────────────
echo ""
echo "  Test: exposed-https-tools-call  (type: mcp over https, tool: hello)"
RESPONSE=$(mcp_https "tools/call" '{"name":"hello","arguments":{}}' -H "Mcp-Name: hello" || true)
if echo "$RESPONSE" | jq -e '.result.isError != true
    and (.result.content[0].text | fromjson | .msg == "hello over tls")' > /dev/null 2>&1; then
  echo "  PASS ✓ — exposed-https-tools-call"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — unexpected tools/call answer. Raw: $RESPONSE"
  FAILED=$((FAILED + 1))
fi

# ── 3. TLS 1.2 is refused: the tls block defaults to minVersion 1.3 ───────────
echo ""
echo "  Test: exposed-https-tls12-refused  (type: handshake, expected: failure)"
if curl -s -o /dev/null --cacert "$CA" --tlsv1.2 --tls-max 1.2 "$URL"; then
  echo "  FAIL ✗ — a TLS 1.2 handshake succeeded"
  FAILED=$((FAILED + 1))
else
  echo "  PASS ✓ — exposed-https-tls12-refused"
  PASSED=$((PASSED + 1))
fi

# ── 4. Plain HTTP on the same port gets no HTTP answer ───────────────────────
# The request carries a recognizable fake credential, which must not reach the engine's log.
FAKE_CREDENTIAL="e2e-fake-credential-7c41b2"
echo ""
echo "  Test: exposed-https-plain-http-refused  (type: plain http, expected: no answer)"
CODE=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://localhost:$PORT" \
  -H "Authorization: Bearer $FAKE_CREDENTIAL" \
  -H "Content-Type: application/json" -d '{}' || true)
if [ "$CODE" = "000" ]; then
  echo "  PASS ✓ — exposed-https-plain-http-refused"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — plain HTTP got HTTP $CODE"
  FAILED=$((FAILED + 1))
fi

# ── 5. The refused plain HTTP request left no trace of its bytes in the log ───
echo ""
echo "  Test: exposed-https-plain-http-not-logged  (type: log)"
sleep 1
FAKE_HEX=$(printf '%s' "$FAKE_CREDENTIAL" | od -An -tx1 | tr -d ' \n')
LOGS=$(docker logs "$IKANOS_CONTAINER" 2>&1 || true)
if echo "$LOGS" | grep -qiF -e "$FAKE_CREDENTIAL" -e "$FAKE_HEX"; then
  echo "  FAIL ✗ — the engine log holds the bytes of the plain HTTP request"
  FAILED=$((FAILED + 1))
else
  echo "  PASS ✓ — exposed-https-plain-http-not-logged"
  PASSED=$((PASSED + 1))
fi

# ── 6-8. Mutual TLS (#1371): the adapter on MTLS_PORT verifies client certificates ──
MTLS_PORT=3002
MTLS_URL="https://localhost:$MTLS_PORT"
# mtls_call [CURL_ARGS...]: tools/call hello on the mutual TLS adapter, with the given client
# certificate arguments; curl exits non-zero when the handshake is refused
mtls_call() {
  curl -s --max-time 10 --cacert "$CA" "$MTLS_URL" "$@" \
    -H "Content-Type: application/json" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" -H "Mcp-Name: hello" \
    -d "$(jq -cn --arg version "$MCP_VERSION" '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: {name: "hello", arguments: {},
        _meta: {"io.modelcontextprotocol/protocolVersion": $version,
          "io.modelcontextprotocol/clientCapabilities": {}}}}')"
}
CLIENT=(--cert "${SECRETS_DIR}/exposed-https-client.pem"
  --key "${SECRETS_DIR}/exposed-https-client-key.pem")
ROGUE=(--cert "${SECRETS_DIR}/exposed-https-rogue-client.pem"
  --key "${SECRETS_DIR}/exposed-https-rogue-client-key.pem")

echo ""
echo "  Test: exposed-mtls-client-accepted  (type: mcp over mtls, client issued by the authority)"
RESPONSE=""
for _ in $(seq 1 15); do
  RESPONSE=$(mtls_call "${CLIENT[@]}" || true)
  echo "$RESPONSE" | jq -e '.result' > /dev/null 2>&1 && break
  sleep 2
done
if echo "$RESPONSE" | jq -e '.result.isError != true
    and (.result.content[0].text | fromjson | .msg == "hello over mtls")' > /dev/null 2>&1; then
  echo "  PASS ✓ — exposed-mtls-client-accepted"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — a client certificate the authority issued was not answered. Raw: $RESPONSE"
  FAILED=$((FAILED + 1))
fi

echo ""
echo "  Test: exposed-mtls-no-certificate-refused  (type: handshake, expected: failure)"
if RESPONSE=$(mtls_call) && [ -n "$RESPONSE" ]; then
  echo "  FAIL ✗ — a caller without a client certificate was answered: $RESPONSE"
  FAILED=$((FAILED + 1))
else
  echo "  PASS ✓ — exposed-mtls-no-certificate-refused"
  PASSED=$((PASSED + 1))
fi

echo ""
echo "  Test: exposed-mtls-other-authority-refused  (type: handshake, expected: failure)"
if RESPONSE=$(mtls_call "${ROGUE[@]}") && [ -n "$RESPONSE" ]; then
  echo "  FAIL ✗ — a client certificate from another authority was answered: $RESPONSE"
  FAILED=$((FAILED + 1))
else
  echo "  PASS ✓ — exposed-mtls-other-authority-refused"
  PASSED=$((PASSED + 1))
fi

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
