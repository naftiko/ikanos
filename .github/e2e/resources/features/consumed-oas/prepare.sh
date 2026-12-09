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
# prepare.sh — runs before the workflow starts ikanos for the consumed-oas feature (#1417)
#
# The capability expands its consumed adapter from a local OpenAPI document when it loads. The
# workflow mounts only the capability file and SECRETS_DIR (at /app/shared), so this copies the
# Maritime Registry contract, the one Microcks mocks, next to the secrets.
#
# Env: SECRETS_DIR.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"

cp "$ROOT/modules/ikanos-engine/src/test/resources/openapi/naftiko-shipyard-maritime-registry-api.yaml" \
  "$SECRETS_DIR/maritime-registry-api.yaml"
chmod 644 "$SECRETS_DIR/maritime-registry-api.yaml"
