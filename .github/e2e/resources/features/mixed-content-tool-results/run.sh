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
# run.sh — E2E tests for mixed-content MCP tool results (#1214)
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
echo "Feature: mixed-content-tool-results (text, image, resource on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# One result, the three declared blocks in order: the summary rendered from the mapped
# output, the static image, and the registry record read through the ship resource; then,
# since the tool also returns structuredContent, that content serialized as a last text block
run_mcp_request_test "tool-returns-text-image-and-resource" "tools/call" "ship-report" \
  "$PORT" '{"name":"ship-report","arguments":{"imo":"IMO-9321483"}}' "$TOKEN" \
  '(.isError // false) == false' \
  '.content | length == 4' \
  '.content[0].type == "text"' \
  '.content[0].text | endswith("(IMO-9321483) is active.")' \
  '.content[1].type == "image"' \
  '.content[1].mimeType == "image/png"' \
  '.content[1].data | startswith("iVBORw0KGgo")' \
  '.content[2].type == "resource"' \
  '.content[2].resource.uri == "shipyard://ships/IMO-9321483"' \
  '.content[2].resource.mimeType == "application/json"' \
  '.content[2].resource.text | fromjson | .imo_number == "IMO-9321483"' \
  '.content[3].type == "text"' \
  '(.content[3].text | fromjson) == .structuredContent' \
  '.structuredContent.imo == "IMO-9321483"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
