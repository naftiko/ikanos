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
# run.sh — E2E tests for the address override, IKANOS_EXPOSE_ADDRESS (#1386)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR
#
# The workflow starts ikanos with --network host, where a listener on localhost
# answers the runner anyway: this script stops it, and runs the image as
# `docker run -p` does, on a bridge network. The capability's adapters listen
# on localhost; without the override nothing outside the container reaches
# them, with IKANOS_EXPOSE_ADDRESS=0.0.0.0 the runner does.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

CAPABILITY="$SCRIPT_DIR/capability.yml"
REST=3040
MCP=3041
PUBLISH=(-p "$REST:$REST" -p "$MCP:$MCP")

echo "================================================================"
echo "Feature: expose-address-override (IKANOS_EXPOSE_ADDRESS on :$REST and :$MCP)"
echo "================================================================"

check() {
  local NAME="$1"
  shift
  echo ""
  echo "  Test: $NAME"
  if "$@"; then
    echo "  PASS ✓ — $NAME"; PASSED=$((PASSED + 1))
  else
    echo "  FAIL ✗ — $NAME"; FAILED=$((FAILED + 1))
    docker logs "$IKANOS_CONTAINER" 2>&1 | tail -n 20 | sed 's/^/    /'
  fi
}

# ── Without the override: the file's localhost, inside the container only ────
start_ikanos_bridged "$CAPABILITY" "${PUBLISH[@]}"
wait_listening_inside "$REST"
wait_listening_inside "$MCP"
check "without the override, the REST adapter on localhost answers nobody outside" \
  bash -c "! curl -s -o /dev/null --max-time 5 http://localhost:$REST/ping"
check "without the override, the MCP adapter without an address answers nobody outside" \
  bash -c "! curl -s -o /dev/null --max-time 5 http://localhost:$MCP/"

# ── With IKANOS_EXPOSE_ADDRESS=0.0.0.0: the same file answers through -p ──────
start_ikanos_bridged "$CAPABILITY" "${PUBLISH[@]}" -e IKANOS_EXPOSE_ADDRESS=0.0.0.0
assert_ready rest "$REST" /ping
assert_ready mcp "$MCP" none
run_rest_test "with the override, the REST adapter answers outside" GET "$REST" /ping "" "" 200 \
  '.status == "ok"'
run_mcp_test "with the override, the MCP adapter answers outside" hello "$MCP" '{}' none \
  '.greeting == "Hello"'
check "the startup log says what the override changed, with the file's addresses" \
  bash -c "docker logs '$IKANOS_CONTAINER' 2>&1 | grep -qF \"Listening on 0.0.0.0 (IKANOS_EXPOSE_ADDRESS or ikanos serve --address) instead of the capability file's address for rest 'probe' (localhost), mcp 'tools' (no address).\""

# ── A value that isn't an address fails before anything listens ──────────────
start_ikanos_bridged "$CAPABILITY" "${PUBLISH[@]}" -e IKANOS_EXPOSE_ADDRESS=0.0.0.0:3040
assert_refused "a port in IKANOS_EXPOSE_ADDRESS is refused at load" \
  "The expose address '0.0.0.0:3040' (IKANOS_EXPOSE_ADDRESS or ikanos serve --address) is neither an IP address nor a host name."

cleanup_ikanos
print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
