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
# run.sh — E2E tests for the consumed-mcp feature
#
# A consumed MCP adapter on Restlet's MCP client (-Dikanos.mcp.client=restlet), against a
# second Ikanos as its upstream: a plain call, a question of the upstream passed to the
# caller and answered (mayElicit), and an upstream task polled by the consumer.
#
# The workflow starts the consumer before this script, while its upstream is down: the
# script starts the upstream, then starts the consumer again under the same container
# name, on the Restlet client. The workflow stops it after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
UPSTREAM_PORT=3006
UPSTREAM_CONTAINER=ikanos-e2e-upstream
CLIENT_FLAG="-Dikanos.mcp.client=restlet"
trap 'docker rm -f "$UPSTREAM_CONTAINER" > /dev/null 2>&1 || true' EXIT

echo "================================================================"
echo "Feature: consumed-mcp (tools on :$PORT, upstream Ikanos on :$UPSTREAM_PORT)"
echo "================================================================"

# ── 1. The upstream, then the consumer on the Restlet client ──────────────────
docker rm -f "$UPSTREAM_CONTAINER" > /dev/null 2>&1 || true
docker run -d --name "$UPSTREAM_CONTAINER" --network host \
  -v "$SCRIPT_DIR/upstream.yml:/app/test.capability.yaml" \
  "$IKANOS_IMAGE" serve /app/test.capability.yaml > /dev/null
if ! _wait_for_mcp "$UPSTREAM_PORT" "unused"; then
  docker logs "$UPSTREAM_CONTAINER" || true
  exit 1
fi

cleanup_ikanos
docker run -d --name "$IKANOS_CONTAINER" --network host \
  -e JAVA_TOOL_OPTIONS="$CLIENT_FLAG" \
  -v "$SCRIPT_DIR/capability.yml:/app/test.capability.yaml" \
  -v "${SECRETS_DIR}:/app/shared" \
  "$IKANOS_IMAGE" serve /app/test.capability.yaml > /dev/null
assert_ready mcp "$PORT" "unused"

echo ""
echo "  Test: restlet-client-selected  (type: log)"
if docker logs "$IKANOS_CONTAINER" 2>&1 | grep -q -- "$CLIENT_FLAG"; then
  echo "  PASS ✓ — restlet-client-selected"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — the consumer did not start with $CLIENT_FLAG"
  FAILED=$((FAILED + 1))
fi

# ── 2. A plain call ───────────────────────────────────────────────────────────
run_mcp_test "plain-call" "greet" "$PORT" '{"name":"Ada"}' "unused" \
  '.message == "Ahoy, Ada!"'

# ── 3. A question of the upstream, answered by the caller ─────────────────────
# mcp_call TOOL PARAMS_JSON: the response of one tools/call to the consumer, from a
# client that declares elicitation.
mcp_call() {
  local TOOL="$1" PARAMS="$2"
  local BODY
  BODY=$(jq -cn --arg tool "$TOOL" --arg version "$MCP_VERSION" --argjson params "$PARAMS" \
    '{jsonrpc:"2.0", id:1, method:"tools/call",
      params: ({name:$tool, arguments:{},
        _meta:{"io.modelcontextprotocol/protocolVersion":$version,
               "io.modelcontextprotocol/clientCapabilities":{elicitation:{}}}} + $params)}')
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "$BODY" || true
}

echo ""
echo "  Test: may-elicit-round  (type: mcp, tool: confirm-up, port: $PORT)"
ASKED=$(mcp_call "confirm-up" '{}')
STATE=$(echo "$ASKED" | jq -r '.result.requestState // empty')
KEY=$(echo "$ASKED" | jq -r '.result.inputRequests // {} | keys[0] // empty')
if [ "$(echo "$ASKED" | jq -r '.result.resultType // empty')" != "input_required" ] \
  || [ -z "$STATE" ] || [ -z "$KEY" ]; then
  echo "  FAIL ✗ — expected the upstream's question, got: $ASKED"
  FAILED=$((FAILED + 1))
else
  ANSWER=$(jq -cn --arg state "$STATE" --arg key "$KEY" \
    '{requestState:$state,
      inputResponses:{($key):{action:"accept", content:{confirmed:true}}}}')
  ANSWERED=$(mcp_call "confirm-up" "$ANSWER")
  if [ "$(echo "$ANSWERED" | jq -r '.result.isError // false')" = "false" ] \
    && echo "$ANSWERED" | jq -e '(.result.structuredContent.confirmed
         // (.result.content[0].text | fromjson? | .confirmed)) == true' > /dev/null; then
    echo "  PASS ✓ — may-elicit-round (asked under $KEY, answered)"
    PASSED=$((PASSED + 1))
  else
    echo "  FAIL ✗ — expected the confirmed departure, got: $ANSWERED"
    FAILED=$((FAILED + 1))
  fi
fi

# ── 4. An upstream task, polled by the consumer ───────────────────────────────
# count-crew is a task flow on the consumer: its run declares the tasks extension
# upstream, whose flow expects more than the synchronous budget, so the call reaches the
# upstream only as a task (-32021 without the extension). The caller polls the consumer.
# mcp_task_request METHOD NAME PARAMS_JSON: one request to the consumer, from a client
# that declares the tasks extension.
mcp_task_request() {
  local METHOD="$1" NAME="$2" PARAMS="$3"
  local BODY
  BODY=$(jq -cn --arg method "$METHOD" --arg version "$MCP_VERSION" --argjson params "$PARAMS" \
    '{jsonrpc:"2.0", id:1, method:$method,
      params: ($params + {_meta:{"io.modelcontextprotocol/protocolVersion":$version,
        "io.modelcontextprotocol/clientCapabilities":
          {extensions:{"io.modelcontextprotocol/tasks":{}}}}})}')
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: $METHOD" \
    -H "Mcp-Name: $NAME" \
    -d "$BODY" || true
}

echo ""
echo "  Test: upstream-task  (type: mcp, tool: count-crew, port: $PORT)"
CREATED=$(mcp_task_request "tools/call" "count-crew" \
  '{"name":"count-crew","arguments":{"ship":"Aurora"}}')
TASK_ID=$(echo "$CREATED" | jq -r '.result.taskId // empty')
if [ "$(echo "$CREATED" | jq -r '.result.resultType // empty')" != "task" ] \
  || [ -z "$TASK_ID" ]; then
  echo "  FAIL ✗ — expected a task handle, got: $CREATED"
  FAILED=$((FAILED + 1))
else
  TASK=""
  for _ in $(seq 1 60); do
    TASK=$(mcp_task_request "tasks/get" "$TASK_ID" "$(jq -cn --arg id "$TASK_ID" '{taskId:$id}')")
    case "$(echo "$TASK" | jq -r '.result.status // empty')" in
      completed|failed|cancelled) break ;;
    esac
    sleep 0.5
  done
  if [ "$(echo "$TASK" | jq -r '.result.status // empty')" = "completed" ] \
    && echo "$TASK" | jq -e '(.result.result.structuredContent.report
         // (.result.result.content[0].text | fromjson? | .report))
         == "Crew of Aurora counted"' > /dev/null; then
    echo "  PASS ✓ — upstream-task (task $TASK_ID completed through the upstream's task)"
    PASSED=$((PASSED + 1))
  else
    echo "  FAIL ✗ — expected the completed count, got: $TASK"
    FAILED=$((FAILED + 1))
  fi
fi

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
