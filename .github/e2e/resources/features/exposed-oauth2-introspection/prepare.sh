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
# prepare.sh — runs before the workflow starts ikanos for this feature
#
# Writes the client secret the capability introspects tokens with where its binds read it (a file
# the workflow mounts at /app/shared). The ikanos-e2e Keycloak client, a confidential client of the
# realm, is allowed to call the introspection endpoint. Nothing is committed.
#
# Env: SECRETS_DIR, KC_CLIENT_SECRET.

set -Eeuo pipefail

echo "introspection-client-secret: \"${KC_CLIENT_SECRET}\"" \
  > "${SECRETS_DIR}/exposed-oauth2-introspection.yaml"
