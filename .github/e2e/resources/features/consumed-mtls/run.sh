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
# run.sh — E2E tests for the consumed-mtls feature (#379)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, MCP_SERVER_TOKEN
# prepare.sh has generated the certificates and started the mtls gateway (ikanos-e2e-mtls), an
# HTTPS proxy in front of Microcks that requires a client certificate its authority issued.
# The certificate it trusts and a rogue one make a pair: neither half proves anything alone.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3007
trap 'docker rm -f ikanos-e2e-mtls > /dev/null 2>&1 || true' EXIT

echo "================================================================"
echo "Feature: consumed-mtls"
echo "================================================================"

# ── 1. Obtain credentials ─────────────────────────────────────────────
# Only the MCP surface needs a token. The workflow already injected it into
# secrets.yaml: binds are resolved once, so writing it here would race the JVM.
TOKEN="${MCP_SERVER_TOKEN}"

# ── 2. Wait for readiness ─────────────────────────────────────────────
assert_ready mcp "$PORT" "$TOKEN"

# ── 3. Tests ──────────────────────────────────────────────────────────

# The gateway answers 200 only after a handshake with a certificate its authority issued
run_mcp_test "mtls-list-ships" "mtls-list-ships" "$PORT" '{}' "$TOKEN" \
  'type == "array"' 'length > 0' '.[0] | has("imo")'

run_mcp_test "mtls-list-ships-filtered" "mtls-list-ships" "$PORT" '{"status":"active"}' "$TOKEN" \
  'type == "array"' 'all(.[]; .status == "active")'

run_mcp_test "mtls-get-ship" "mtls-get-ship" "$PORT" '{"imo":"IMO-9321483"}' "$TOKEN" \
  'type == "object"' '.imo == "IMO-9321483"' '.name | length > 0'

# Same trust of the gateway, another client certificate: the handshake fails
run_mcp_expect_error "mtls-rejects-a-certificate-another-authority-issued" \
  "mtls-rogue-certificate" "$PORT" '{}' "$TOKEN"

# The gateway logs the subject of the certificate each request came with
GATEWAY_LOG=$(docker logs ikanos-e2e-mtls 2>&1 || true)
echo ""
echo "  Test: gateway-saw-the-client-certificate  (type: gateway log)"
if echo "$GATEWAY_LOG" | grep -q '"GET /rest/naftiko-shipyard-maritime-registry-api/1.0.0-alpha2/ships[^"]*" 200 [0-9-]* "ikanos-e2e-client"'; then
  echo "  PASS ✓ — gateway-saw-the-client-certificate"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — no 200 for a request with the ikanos-e2e-client certificate in the gateway log"
  echo "$GATEWAY_LOG" | tail -n 20 | sed 's/^/    /'
  FAILED=$((FAILED + 1))
fi
if echo "$GATEWAY_LOG" | grep -q '"ikanos-e2e-rogue-client"'; then
  echo "  FAIL ✗ — a request with the rogue certificate reached the upstream"
  FAILED=$((FAILED + 1))
fi

# ── 4. Summary ────────────────────────────────────────────────────────
print_summary
[ "$FAILED" -gt 0 ] && exit 1 || exit 0
