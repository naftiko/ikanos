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
# helpers.sh — shared utilities sourced by every feature run.sh
#
# Expected env vars set by the workflow before sourcing:
#   IKANOS_IMAGE      engine image built from the checked-out commit (ikanos-e2e:<sha>)
#   IKANOS_CONTAINER  container name (unique per feature run)
#   SECRETS_DIR       absolute path to .github/e2e/resources/shared
#   KC_CLIENT_SECRET  Keycloak client secret (default: test-secret)
#   MCP_SERVER_TOKEN  static fallback bearer token
#   IKANOS_LIB_DIR    optional: directory of module jars mounted in /app/lib
#   IKANOS_JAVA_OPTIONS  (optional) JVM options of the container, such as
#                        -Dikanos.mcp.client=restlet

MCP_VERSION="${MCP_VERSION:-2026-07-28}"

# ── Counters (accumulated across tests within one run.sh) ─────────────────────
PASSED=0
FAILED=0
SKIPPED=0

# ── Container lifecycle ────────────────────────────────────────────────────────
cleanup_ikanos() {
  docker stop "$IKANOS_CONTAINER" 2>/dev/null || true
  docker rm   "$IKANOS_CONTAINER" 2>/dev/null || true
}

# start_ikanos CAPABILITY_FILE
# Starts the Ikanos container. All exposed ports are reachable on the host
# immediately via --network host — no -p mapping needed.
# Follow with one assert_ready call per exposed surface.
#
# When IKANOS_LIB_DIR is set, its jars (the optional ikanos-client-* modules) are
# mounted in /app/lib, which the image puts on the class path.
start_ikanos() {
  local CAP_FILE="$1"
  local LIB_MOUNT=()
  if [ -n "${IKANOS_LIB_DIR:-}" ]; then LIB_MOUNT=(-v "${IKANOS_LIB_DIR}:/app/lib:ro"); fi
  cleanup_ikanos
  docker run -d \
    --name "$IKANOS_CONTAINER" \
    --network host \
    -v "${CAP_FILE}:/app/test.capability.yaml" \
    -v "${SECRETS_DIR}:/app/shared" \
    "${LIB_MOUNT[@]}" \
    -e JDK_JAVA_OPTIONS="${IKANOS_JAVA_OPTIONS:-}" \
    "$IKANOS_IMAGE" \
    serve /app/test.capability.yaml
}

# start_ikanos_bridged CAPABILITY_FILE [DOCKER_RUN_ARGS...]
# Starts the Ikanos container on Docker's default bridge network, as a plain
# `docker run -p` does, instead of --network host: there a listener on the
# container's localhost is out of the runner's reach, as on any other machine.
# DOCKER_RUN_ARGS go to docker run before the image, such as -p 3040:3040 or
# -e IKANOS_EXPOSE_ADDRESS=0.0.0.0.
start_ikanos_bridged() {
  local CAP_FILE="$1"
  shift
  cleanup_ikanos
  docker run -d \
    --name "$IKANOS_CONTAINER" \
    -v "${CAP_FILE}:/app/test.capability.yaml" \
    -v "${SECRETS_DIR}:/app/shared" \
    -e JDK_JAVA_OPTIONS="${IKANOS_JAVA_OPTIONS:-}" \
    "$@" \
    "$IKANOS_IMAGE" \
    serve /app/test.capability.yaml
}

# wait_listening_inside PORT
# Waits until something listens on PORT inside the ikanos container, whatever
# its address: checked from the container itself (busybox nc), so it tells a
# server that's up from one the runner can reach. Exits 1 with the logs on timeout.
wait_listening_inside() {
  local PORT="$1"
  echo "  Waiting for a listener on port $PORT inside the container..."
  for _ in $(seq 1 30); do
    if docker exec "$IKANOS_CONTAINER" nc -z 127.0.0.1 "$PORT" 2>/dev/null; then
      echo "  Listening on port $PORT inside the container"; return 0
    fi
    sleep 2
  done
  echo "  FAIL: nothing listened on port $PORT inside the container"
  docker logs "$IKANOS_CONTAINER"
  cleanup_ikanos
  exit 1
}

# ── Internal readiness pollers (use assert_ready, not these directly) ──────────
_wait_for_mcp() {
  local PORT="$1"
  local TOKEN="$2"
  echo "  Waiting for MCP server on port $PORT..."
  for j in $(seq 1 30); do
    RESP=$(curl -s "http://localhost:$PORT" \
      -H "Content-Type: application/json" \
      -H "Authorization: Bearer $TOKEN" \
      -H "MCP-Protocol-Version: $MCP_VERSION" \
      -H "Mcp-Method: tools/list" \
      -d '{
        "jsonrpc":"2.0",
        "id":0,
        "method":"tools/list",
        "params": {
          "_meta": {
            "io.modelcontextprotocol/protocolVersion": "'"$MCP_VERSION"'",
            "io.modelcontextprotocol/clientCapabilities": {}
          }
        }
      }' \
      2>/dev/null || true)
    if echo "$RESP" | jq -e '.result.tools' > /dev/null 2>&1; then
      echo "  MCP server is ready on port $PORT"; return 0
    fi
    sleep 2
  done
  echo "  MCP server on port $PORT did not become ready in time"; return 1
}

_wait_for_rest() {
  local PORT="$1"
  # NOT named PATH: that would shadow the shell's command-lookup path for the
  # whole dynamic scope of this function, leaving curl and sleep below resolvable
  # only through bash's command hash.
  local ENDPOINT_PATH="${2:-/}"
  echo "  Waiting for REST server on port $PORT..."
  for j in $(seq 1 30); do
    if curl -sf "http://localhost:$PORT$ENDPOINT_PATH" > /dev/null 2>&1; then
      echo "  REST server is ready on port $PORT"; return 0
    fi
    sleep 2
  done
  echo "  REST server on port $PORT did not become ready in time"; return 1
}

# ── Startup ────────────────────────────────────────────────────────────────────

# assert_ready TYPE PORT [TOKEN_OR_PATH]
# Waits for one exposed port to be ready, exits 1 with docker logs on timeout.
# Call once per exposed surface after start_ikanos.
#
#   TYPE  mcp   → polls tools/list with the bearer TOKEN (3rd arg)
#         rest  → polls GET PORT/PATH (3rd arg, default "/")
#
# Examples:
#   assert_ready mcp  3001 "$TOKEN"
#   assert_ready rest 3001
#   assert_ready rest 3001 "/health"
assert_ready() {
  local TYPE="$1"
  local PORT="$2"
  local ARG="${3:-}"

  local OK=false
  case "$TYPE" in
    mcp)  _wait_for_mcp  "$PORT" "$ARG"      && OK=true ;;
    rest) _wait_for_rest "$PORT" "${ARG:-/}" && OK=true ;;
    *)    echo "  assert_ready: unknown type '$TYPE' (use mcp or rest)"; exit 1 ;;
  esac

  if [ "$OK" != "true" ]; then
    echo "  FAIL: $TYPE port $PORT did not become ready"
    docker logs "$IKANOS_CONTAINER"
    cleanup_ikanos
    exit 1
  fi
}

# assert_refused NAME EXPECTED_MESSAGE
# For a capability the engine must refuse at load: waits up to 60 s for the
# container started by start_ikanos to exit, then passes when it exited with a
# non-zero status and its output contains EXPECTED_MESSAGE (a fixed string).
# Increments PASSED/FAILED; a container still running counts as a failure.
assert_refused() {
  local NAME="$1" EXPECTED="$2"

  echo ""
  echo "  Test: $NAME  (type: refused at startup)"

  local STATUS="" LOGS
  for j in $(seq 1 30); do
    if [ "$(docker inspect -f '{{.State.Running}}' "$IKANOS_CONTAINER" 2>/dev/null)" = "false" ]; then
      STATUS=$(docker inspect -f '{{.State.ExitCode}}' "$IKANOS_CONTAINER")
      break
    fi
    sleep 2
  done
  LOGS=$(docker logs "$IKANOS_CONTAINER" 2>&1 || true)

  if [ -z "$STATUS" ]; then
    echo "  FAIL ✗ — the capability was not refused: ikanos is still running"
    echo "$LOGS" | tail -n 20 | sed 's/^/    /'
    FAILED=$((FAILED + 1)); return
  fi
  if [ "$STATUS" = "0" ]; then
    echo "  FAIL ✗ — ikanos exited with status 0, expected a refusal"
    echo "$LOGS" | tail -n 20 | sed 's/^/    /'
    FAILED=$((FAILED + 1)); return
  fi
  if ! echo "$LOGS" | grep -qF -- "$EXPECTED"; then
    echo "  FAIL ✗ — ikanos exited with status $STATUS without the expected refusal: $EXPECTED"
    echo "$LOGS" | tail -n 20 | sed 's/^/    /'
    FAILED=$((FAILED + 1)); return
  fi
  echo "  PASS ✓ — $NAME (exit $STATUS)"
  PASSED=$((PASSED + 1))
}

# ── OAuth2 token minting ───────────────────────────────────────────────────────
mint_token() {
  curl -sf \
    -d "grant_type=client_credentials" \
    -d "client_id=ikanos-e2e" \
    -d "client_secret=${KC_CLIENT_SECRET}" \
    "http://localhost:8180/realms/e2e-test/protocol/openid-connect/token" \
    | jq -r '.access_token'
}

# ── Test runners ───────────────────────────────────────────────────────────────

# run_mcp_test NAME TOOL PORT ARGS VALID_TOKEN [JQ_VALIDATIONS...]
# Calls tools/call, runs jq validations, increments PASSED/FAILED.
run_mcp_test() {
  local NAME="$1" TOOL="$2" PORT="$3" ARGS="$4" TOKEN="$5"
  shift 5
  local VALIDATIONS=("$@")

  echo ""
  echo "  Test: $NAME  (type: mcp, tool: $TOOL, port: $PORT)"

  # `|| true` is required: run.sh scripts set -e, and a transient curl failure
  # (connection refused, reset) would otherwise abort the whole script from
  # inside this assignment, losing the run instead of counting one failed test.
  local RESPONSE IS_ERROR DATA
  RESPONSE=$(curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$TOOL\",\"arguments\":$ARGS,\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)

  IS_ERROR=$(echo "$RESPONSE" | jq -r '.result.isError // false')
  DATA=$(echo "$RESPONSE" | jq -r '.result.content[0].text // empty')

  if [ "$IS_ERROR" = "true" ]; then
    echo "  FAIL ✗ — tool returned an error: $DATA"
    FAILED=$((FAILED + 1)); return
  fi

  if echo "$DATA" | head -c 1 | grep -q "<"; then
    DATA=$(echo "$DATA" | jq -R .)
  fi

  if ! echo "$DATA" | jq . > /dev/null 2>&1; then
    echo "  FAIL ✗ — invalid JSON. Raw: $RESPONSE"
    FAILED=$((FAILED + 1)); return
  fi

  local RULE TEST_PASSED=true
  for RULE in "${VALIDATIONS[@]}"; do
    if ! echo "$DATA" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Data: $(echo "$DATA" | jq -c .)"
      TEST_PASSED=false; break
    fi
  done

  if [ "$TEST_PASSED" = "true" ]; then
    echo "  PASS ✓ — $NAME"
    PASSED=$((PASSED + 1))
  else
    FAILED=$((FAILED + 1))
  fi
}

# run_mcp_request_test NAME METHOD MCP_NAME PORT PARAMS TOKEN [JQ_VALIDATIONS...]
# Sends any MCP request (prompts/list, prompts/get...) and runs jq validations on its
# result. PARAMS is the params object without _meta. Pass "" for MCP_NAME on a method
# that names nothing (no Mcp-Name header is sent then).
run_mcp_request_test() {
  local NAME="$1" METHOD="$2" MCP_NAME="$3" PORT="$4" PARAMS="$5" TOKEN="$6"
  shift 6
  local VALIDATIONS=("$@")

  echo ""
  echo "  Test: $NAME  (type: mcp, method: $METHOD, port: $PORT)"

  local NAME_HEADER=()
  if [ -n "$MCP_NAME" ]; then
    NAME_HEADER=(-H "Mcp-Name: $MCP_NAME")
  fi
  local BODY RESPONSE RESULT
  BODY=$(jq -cn --arg method "$METHOD" --arg version "$MCP_VERSION" --argjson params "$PARAMS" \
    '{jsonrpc: "2.0", id: 1, method: $method,
      params: ($params + {_meta: {"io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {}}})}')
  # See run_mcp_test for why `|| true` is required here.
  RESPONSE=$(curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: $METHOD" \
    "${NAME_HEADER[@]}" \
    -d "$BODY" || true)

  if ! RESULT=$(echo "$RESPONSE" | jq -e '.result' 2>/dev/null); then
    echo "  FAIL ✗ — no result. Raw: $RESPONSE"
    FAILED=$((FAILED + 1)); return
  fi

  local RULE
  for RULE in "${VALIDATIONS[@]}"; do
    if ! echo "$RESULT" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Result: $(echo "$RESULT" | jq -c .)"
      FAILED=$((FAILED + 1)); return
    fi
  done

  echo "  PASS ✓ — $NAME"
  PASSED=$((PASSED + 1))
}

# run_auth_test NAME TOOL PORT ARGS TOKEN EXPECTED_HTTP_STATUS
# Sends a raw MCP request and asserts on HTTP status code only.
run_auth_test() {
  local NAME="$1" TOOL="$2" PORT="$3" ARGS="$4" TOKEN="$5" EXPECTED_STATUS="$6"

  echo ""
  echo "  Test: $NAME  (type: auth, tool: $TOOL, port: $PORT, expected: HTTP $EXPECTED_STATUS)"

  # See run_mcp_test for why `|| true` is required here.
  local HTTP_STATUS
  HTTP_STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
    "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$TOOL\",\"arguments\":$ARGS,\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)

  if [ "$HTTP_STATUS" = "$EXPECTED_STATUS" ]; then
    echo "  PASS ✓ — $NAME (HTTP $HTTP_STATUS)"
    PASSED=$((PASSED + 1))
  else
    echo "  FAIL ✗ — expected HTTP $EXPECTED_STATUS, got $HTTP_STATUS"
    FAILED=$((FAILED + 1))
  fi
}

# run_mcp_expect_error NAME TOOL PORT ARGS TOKEN [EXPECTED_SUBSTRING]
# Asserts tools/call came back as an error (result.isError or a JSON-RPC error),
# for negative paths where the upstream rejects the credentials Ikanos sends.
# EXPECTED_SUBSTRING (optional) must appear in the error text, so the test only
# passes when the upstream rejection is the cause.
run_mcp_expect_error() {
  local NAME="$1" TOOL="$2" PORT="$3" ARGS="$4" TOKEN="$5" EXPECTED="${6:-}"

  echo ""
  echo "  Test: $NAME  (type: mcp, expecting an error, tool: $TOOL, port: $PORT)"

  # See run_mcp_test for why `|| true` is required here.
  local RESPONSE IS_ERROR ERROR_TEXT
  RESPONSE=$(curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$TOOL\",\"arguments\":$ARGS,\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)

  IS_ERROR=$(echo "$RESPONSE" | jq -r '.result.isError // false')
  ERROR_TEXT=$(echo "$RESPONSE" | jq -r '.result.content[0].text // .error.message // empty')

  if [ "$IS_ERROR" != "true" ] && ! echo "$RESPONSE" | jq -e '.error' > /dev/null 2>&1; then
    echo "  FAIL ✗ — expected an error, got a successful result"
    echo "    Response: $(echo "$RESPONSE" | jq -c '.result // .')"
    FAILED=$((FAILED + 1)); return
  fi

  if [ -n "$EXPECTED" ] && ! echo "$ERROR_TEXT" | grep -qF "$EXPECTED"; then
    echo "  FAIL ✗ — error does not mention '$EXPECTED'"
    echo "    Error: $ERROR_TEXT"
    FAILED=$((FAILED + 1)); return
  fi

  echo "  PASS ✓ — $NAME (upstream rejection surfaced as an error)"
  echo "    Error: $ERROR_TEXT"
  PASSED=$((PASSED + 1))
}

# run_rest_test NAME METHOD PORT PATH BODY TOKEN EXPECTED_STATUS [JQ_VALIDATIONS...]
# Makes a raw REST call, checks HTTP status, then optionally runs jq on the response body.
# Pass "" for BODY on GET requests. Pass "" for TOKEN to send no Authorization header.
run_rest_test() {
  local NAME="$1" METHOD="$2" PORT="$3" ENDPOINT="$4" BODY="$5" TOKEN="$6" EXPECTED_STATUS="$7"
  shift 7
  local VALIDATIONS=("$@")

  echo ""
  echo "  Test: $NAME  (type: rest, $METHOD http://localhost:$PORT$ENDPOINT, expected: HTTP $EXPECTED_STATUS)"

  local CURL_ARGS=(-s -o /tmp/rest_body -w "%{http_code}"
    -X "$METHOD"
    -H "Content-Type: application/json"
    "http://localhost:$PORT$ENDPOINT")

  # Written as `if` rather than `[ -n "$X" ] && ...`: as a top-level statement
  # that form evaluates to 1 whenever the variable is empty, which under the
  # `set -e` used by every run.sh aborts the script — on exactly the empty
  # TOKEN and empty BODY this helper documents as supported.
  if [ -n "$TOKEN" ]; then CURL_ARGS+=(-H "Authorization: Bearer $TOKEN"); fi
  if [ -n "$BODY"  ]; then CURL_ARGS+=(-d "$BODY"); fi

  # See run_mcp_test for why `|| true` is required here.
  local HTTP_STATUS
  HTTP_STATUS=$(curl "${CURL_ARGS[@]}" || true)
  local DATA
  DATA=$(cat /tmp/rest_body 2>/dev/null || true)

  if [ "$HTTP_STATUS" != "$EXPECTED_STATUS" ]; then
    echo "  FAIL ✗ — expected HTTP $EXPECTED_STATUS, got $HTTP_STATUS"
    echo "    Body: $DATA"
    FAILED=$((FAILED + 1)); return
  fi

  if [ "${#VALIDATIONS[@]}" -eq 0 ]; then
    echo "  PASS ✓ — $NAME (HTTP $HTTP_STATUS)"
    PASSED=$((PASSED + 1)); return
  fi

  if echo "$DATA" | head -c 1 | grep -q "<"; then
    DATA=$(echo "$DATA" | jq -R .)
  fi

  local RULE TEST_PASSED=true
  for RULE in "${VALIDATIONS[@]}"; do
    if ! echo "$DATA" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Data: $(echo "$DATA" | jq -c .)"
      TEST_PASSED=false; break
    fi
  done

  if [ "$TEST_PASSED" = "true" ]; then
    echo "  PASS ✓ — $NAME (HTTP $HTTP_STATUS)"
    PASSED=$((PASSED + 1))
  else
    FAILED=$((FAILED + 1))
  fi
}

# ── Summary ────────────────────────────────────────────────────────────────────
print_summary() {
  echo ""
  echo "  passed: $PASSED | failed: $FAILED | skipped: $SKIPPED"
}
