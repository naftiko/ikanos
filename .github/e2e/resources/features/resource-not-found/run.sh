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
# run.sh — E2E tests for the resource-not-found feature (#1309, SEP-2164)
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

PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: resource-not-found (SEP-2164 data.uri on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# read_resource URI
# Sends resources/read for URI and prints the JSON-RPC response.
read_resource() {
  local BODY
  BODY=$(jq -cn --arg uri "$1" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "resources/read",
      params: {uri: $uri, _meta: {"io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {}}}}')
  # See run_mcp_test for why `|| true` is required here.
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: resources/read" \
    -H "Mcp-Name: $1" \
    -d "$BODY" || true
}

# check NAME RESPONSE JQ_VALIDATIONS...
check() {
  local NAME="$1" RESPONSE="$2"
  shift 2
  echo ""
  echo "  Test: $NAME"
  local RULE
  for RULE in "$@"; do
    if ! echo "$RESPONSE" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Response: $RESPONSE"
      FAILED=$((FAILED + 1)); return
    fi
  done
  echo "  PASS ✓ — $NAME"
  PASSED=$((PASSED + 1))
}

# not_found NAME URI: the read fails with -32602 and data.uri == URI
not_found() {
  check "$1" "$(read_resource "$2")" \
    '.error.code == -32602' \
    ".error.data.uri == \"$2\"" \
    'has("result") | not'
}

# ── 1. A URI that no resource serves ─────────────────────────────────────────
not_found "unknown-uri-has-data-uri" "data://nowhere"

# ── 2. A URI that matches no template ────────────────────────────────────────
not_found "no-template-match-has-data-uri" "data://ships/IMO-9321483/crew"

# ── 3. A missing file under a static resource ────────────────────────────────
not_found "missing-file-has-data-uri" "data://lib/missing.md"

# ── 4. A path that escapes the location, to a file that exists ───────────────
not_found "escaping-path-has-data-uri" "data://lib/../test.capability.yaml"

# ── 5. Other errors are unchanged: a directory is invalid, not missing ───────
check "directory-is-invalid-params-without-data" "$(read_resource "data://lib")" \
  '.error.code == -32602' \
  '.error | has("data") | not'

# ── 6. A served resource still reads ─────────────────────────────────────────
check "template-resource-reads" "$(read_resource "data://ships/IMO-9321483")" \
  '.result.contents[0].uri == "data://ships/IMO-9321483"' \
  '.result.contents[0].text | length > 0'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
