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
# run.sh — script steps in the scripting image (#748)
#
# Called by the scripting-image workflow once ikanos runs capability.yml in the
# image built with --target scripting, with the scripts mounted in /app/scripts.
# Each tool computes its answer from its inputs in one script language, so a
# right answer proves the language runs in the image.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../features/_lib/helpers.sh
source "$SCRIPT_DIR/../features/_lib/helpers.sh"

PORT=3001
# The MCP surface has no authentication: the helpers send this token, which it ignores
TOKEN="unused"

echo "================================================================"
echo "Scripting image: Python, JavaScript and Groovy script steps on :$PORT"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# GraalPy, with the math module of its standard library
run_mcp_test "python-script-step" "python-hypotenuse" "$PORT" \
  '{"a":3,"b":4}' "$TOKEN" \
  '.hypotenuse == 5' \
  '.squares == 25'

# GraalJS
run_mcp_test "javascript-script-step" "javascript-hours" "$PORT" \
  '{"distance":420,"speed":14}' "$TOKEN" \
  '.hours == 30'

# Groovy
run_mcp_test "groovy-script-step" "groovy-total" "$PORT" \
  '{"quantity":3,"price":2.5}' "$TOKEN" \
  '.total == 7.5'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
