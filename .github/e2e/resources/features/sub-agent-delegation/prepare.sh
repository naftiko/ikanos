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
# run.sh — E2E tests for the exposed-oauth2 feature
# prepare.sh — Keycloak setup of the sub-agent-delegation feature (#1610)
#
# Two scopes and two clients, as in the Shipyard guide on delegating to a sub-agent:
#
#   fleet-agent      the parent agent. It may ask for fleet:read and voyages:write. Its tokens name
#                    fleet-delegator in aud, without which Keycloak refuses to exchange them.
#   fleet-delegator  exchanges the parent's token (RFC 8693). It knows fleet:read only, so no request
#                    can take voyages:write through it, and its tokens live 60 seconds.
#                    fullScopeAllowed is off, so the user's roles stay out of them.
#
# Env: KC_CLIENT_SECRET.

set -Eeuo pipefail

KC="http://localhost:8180"
REALM="e2e-test"
trap 'echo "prepare.sh failed at line $LINENO: $BASH_COMMAND" >&2' ERR

ADMIN_TOKEN=$(curl -sSf \
  -d "grant_type=password" -d "client_id=admin-cli" -d "username=admin" -d "password=admin" \
  "$KC/realms/master/protocol/openid-connect/token" | jq -r '.access_token')

# create KIND JSON — KIND is an admin collection of the realm: client-scopes or clients
create() {
  curl -sSf -o /dev/null -X POST "$KC/admin/realms/$REALM/$1" \
    -H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" -d "$2"
}

for SCOPE in fleet:read voyages:write; do
  create client-scopes "$(jq -n --arg name "$SCOPE" '{
    name: $name, protocol: "openid-connect",
    attributes: { "include.in.token.scope": "true" } }')"
done

create clients "$(jq -n --arg secret "$KC_CLIENT_SECRET" '{
  clientId: "fleet-agent", enabled: true, publicClient: false, secret: $secret,
  serviceAccountsEnabled: true, standardFlowEnabled: false, directAccessGrantsEnabled: false,
  defaultClientScopes: ["basic"], optionalClientScopes: ["fleet:read", "voyages:write"],
  protocolMappers: [
    { name: "ikanos-audience", protocol: "openid-connect",
      protocolMapper: "oidc-audience-mapper",
      config: { "included.custom.audience": "http://ikanos-e2e", "access.token.claim": "true" } },
    { name: "delegator-audience", protocol: "openid-connect",
      protocolMapper: "oidc-audience-mapper",
      config: { "included.client.audience": "fleet-delegator", "access.token.claim": "true" } } ] }')"

create clients "$(jq -n --arg secret "$KC_CLIENT_SECRET" '{
  clientId: "fleet-delegator", enabled: true, publicClient: false, secret: $secret,
  serviceAccountsEnabled: false, standardFlowEnabled: false, directAccessGrantsEnabled: false,
  fullScopeAllowed: false,
  defaultClientScopes: ["basic"], optionalClientScopes: ["fleet:read"],
  attributes: { "standard.token.exchange.enabled": "true", "access.token.lifespan": "60" },
  protocolMappers: [
    { name: "ikanos-audience", protocol: "openid-connect",
      protocolMapper: "oidc-audience-mapper",
      config: { "included.custom.audience": "http://ikanos-e2e", "access.token.claim": "true" } } ] }')"
