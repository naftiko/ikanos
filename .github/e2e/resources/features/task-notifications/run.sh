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
# run.sh — E2E tests for the task-notifications feature
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# Exit code: 0 = all passed, 1 = at least one failure
#
# Covers subscriptions/listen over HTTP only; stdio and cancellation are left
# to the in-process tests (McpTaskNotificationsStdioIntegrationTest).

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
TOOL="clear-for-departure"
KEY="steps/confirm"
TASKS="io.modelcontextprotocol/tasks"
LISTEN_ID=2

echo "================================================================"
echo "Feature: task-notifications (subscriptions/listen on :$PORT)"
echo "================================================================"

TOKEN=$(mint_token)
if [ -z "$TOKEN" ] || [ "$TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi

assert_ready mcp "$PORT" "$TOKEN"

WORK=$(mktemp -d)
LISTEN_PID=""
trap '[ -n "$LISTEN_PID" ] && kill "$LISTEN_PID" 2>/dev/null; rm -rf "$WORK"' EXIT

# body ID METHOD PARAMS_JSON
# Prints a JSON-RPC request that declares the elicitation capability and the
# tasks extension in its per-request client capabilities.
body() {
  jq -cn --argjson id "$1" --arg method "$2" --argjson params "$3" \
    --arg version "$MCP_VERSION" --arg tasks "$TASKS" \
    '{jsonrpc: "2.0", id: $id, method: $method,
      params: ($params + {_meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {
          elicitation: {}, extensions: {($tasks): {}}}}})}'
}

# post METHOD NAME BODY
# Sends one JSON-RPC request and prints its response.
post() {
  # See run_mcp_test for why `|| true` is required here.
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: $1" \
    -H "Mcp-Name: $2" \
    -d "$3" || true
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

# events
# Prints the JSON messages the stream carried so far, as one array.
events() {
  sed -n 's/^data:[[:space:]]*//p' "$WORK/stream" | jq -cs '.' 2>/dev/null || echo '[]'
}

# wait_for JQ_TEST SECONDS
# Waits until the events seen so far pass JQ_TEST.
wait_for() {
  local i
  for i in $(seq 1 "$2"); do
    events | jq -e "$1" > /dev/null 2>&1 && return 0
    sleep 1
  done
  return 1
}

# ── 1. A task-mode tool returns a task handle ─────────────────────────────────
CREATED=$(post tools/call "$TOOL" \
  "$(body 1 tools/call "{\"name\":\"$TOOL\",\"arguments\":{\"voyageId\":\"VOY-2026-051\"}}")")
check "task-notifications-call-creates-a-task" "$CREATED" \
  '.result.taskId | type == "string" and length > 0'
TASK_ID=$(echo "$CREATED" | jq -r '.result.taskId // empty' 2>/dev/null || true)
if [ -z "$TASK_ID" ]; then
  print_summary
  exit 1
fi

# ── 2. subscriptions/listen opens an unbuffered event stream ──────────────────
LISTEN=$(body "$LISTEN_ID" subscriptions/listen \
  "$(jq -cn --arg task "$TASK_ID" '{notifications: {taskIds: [$task]}}')")
timeout 60 curl -s -N "http://localhost:$PORT" \
  -D "$WORK/headers" -o "$WORK/stream" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "MCP-Protocol-Version: $MCP_VERSION" \
  -H "Mcp-Method: subscriptions/listen" \
  -d "$LISTEN" &
LISTEN_PID=$!

wait_for 'any(.[]; .params.status == "input_required")' 20 || true
HEADERS=$(tr -d '\r' < "$WORK/headers" 2>/dev/null \
  | jq -Rsc 'split("\n") | map(select(test(": ")) | capture("^(?<k>[^:]+): (?<v>.*)$"))
             | map({key: (.k | ascii_downcase), value: .v}) | from_entries')
check "task-notifications-stream-is-not-buffered" "${HEADERS:-null}" \
  '.["content-type"] | startswith("text/event-stream")' \
  '.["x-accel-buffering"] == "no"'
check "task-notifications-subscription-is-acknowledged" "$(events)" \
  '.[0].method == "notifications/subscriptions/acknowledged"' \
  ".[0].params.notifications.taskIds == [\"$TASK_ID\"]"
check "task-notifications-stream-carries-the-question" "$(events)" \
  "any(.[]; .method == \"notifications/tasks\" and .params.taskId == \"$TASK_ID\"
       and .params.status == \"input_required\"
       and (.params.inputRequests | has(\"$KEY\")))"

# ── 3. Answering the question completes the task and ends the stream ──────────
UPDATE=$(post tasks/update "$TASK_ID" "$(body 3 tasks/update \
  "$(jq -cn --arg task "$TASK_ID" --arg key "$KEY" \
    '{taskId: $task, inputResponses: {($key): {action: "accept", content: {confirmed: true}}}}')")")
check "task-notifications-update-is-acknowledged" "$UPDATE" 'has("result")'

# The stream ends once the task it follows is done: curl exits on its own.
wait "$LISTEN_PID" || true
LISTEN_PID=""
check "task-notifications-one-completed-notification" "$(events)" \
  "[.[] | select(.method == \"notifications/tasks\" and .params.status == \"completed\")]
   | length == 1 and .[0].params.taskId == \"$TASK_ID\"
     and .[0].params.result.structuredContent.confirmed == true"
check "task-notifications-stream-ends-with-the-listen-result" "$(events)" \
  ".[-1].id == $LISTEN_ID" \
  '.[-1].result.resultType == "complete"' \
  ".[-1].result._meta[\"io.modelcontextprotocol/subscriptionId\"] == $LISTEN_ID"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
