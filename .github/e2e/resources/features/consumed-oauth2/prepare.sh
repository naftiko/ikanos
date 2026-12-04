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
# Registers the Keycloak clients the capability needs and writes their credentials where the
# capability's binds read them (a file the workflow mounts at /app/shared). Nothing is committed:
# the private key of the privateKeyJwt client is generated here, on every run.
#
# Env: IKANOS_IMAGE, SECRETS_DIR, KC_CLIENT_SECRET. Starts the upstream MCP server container
# (ikanos-e2e-rs) and the upstream GraphQL API container (ikanos-e2e-gql), which run.sh stops.

set -Eeuo pipefail

KC="http://localhost:8180"
REALM="e2e-test"
WORK="$(mktemp -d)"
# A failing step says which one, and never leaves the upstream MCP server container behind
trap 'rm -rf "$WORK"' EXIT
trap 'echo "prepare.sh failed at line $LINENO: $BASH_COMMAND" >&2; docker rm -f ikanos-e2e-rs ikanos-e2e-gql > /dev/null 2>&1 || true' ERR

ADMIN_TOKEN=$(curl -sSf \
  -d "grant_type=password" -d "client_id=admin-cli" -d "username=admin" -d "password=admin" \
  "$KC/realms/master/protocol/openid-connect/token" | jq -r '.access_token')

create_client() {
  curl -sSf -o /dev/null -X POST "$KC/admin/realms/$REALM/clients" \
    -H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" -d "$1"
}

# ── privateKeyJwt: a client that holds only the public certificate ────────────────────────────
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/key.pem" 2>/dev/null
openssl req -new -x509 -key "$WORK/key.pem" -subj "/CN=ikanos-e2e-jwt" -days 2 -out "$WORK/cert.pem"
CERT=$(openssl x509 -in "$WORK/cert.pem" -outform der | base64 -w0)
create_client "$(jq -n --arg cert "$CERT" '{
  clientId: "ikanos-e2e-jwt", enabled: true, publicClient: false,
  clientAuthenticatorType: "client-jwt", serviceAccountsEnabled: true,
  standardFlowEnabled: false, directAccessGrantsEnabled: false,
  attributes: { "use.jwks.url": "false", "jwt.credential.certificate": $cert,
                "token.endpoint.auth.signing.alg": "RS256" } }')"

# ── refreshToken: a client whose client-credentials answer carries a refresh token ───────────
create_client "$(jq -n --arg secret "$KC_CLIENT_SECRET" '{
  clientId: "ikanos-e2e-refresh", enabled: true, publicClient: false, secret: $secret,
  serviceAccountsEnabled: true, standardFlowEnabled: false, directAccessGrantsEnabled: false,
  attributes: { "client_credentials.use_refresh_token": "true" } }')"
REFRESH_TOKEN=$(curl -sSf -u "ikanos-e2e-refresh:${KC_CLIENT_SECRET}" \
  -d "grant_type=client_credentials" -d "scope=openid" \
  "$KC/realms/$REALM/protocol/openid-connect/token" | jq -r '.refresh_token')
if [ -z "$REFRESH_TOKEN" ] || [ "$REFRESH_TOKEN" = "null" ]; then
  echo "Keycloak issued no refresh token for ikanos-e2e-refresh"
  exit 1
fi

# ── MCP client: its tokens are audienced for the upstream MCP server (RFC 8707 resource) ─────
create_client "$(jq -n --arg secret "$KC_CLIENT_SECRET" '{
  clientId: "ikanos-e2e-mcp", enabled: true, publicClient: false, secret: $secret,
  serviceAccountsEnabled: true, standardFlowEnabled: false, directAccessGrantsEnabled: false,
  protocolMappers: [ { name: "upstream-mcp-audience", protocol: "openid-connect",
    protocolMapper: "oidc-audience-mapper", consentRequired: false,
    config: { "included.custom.audience": "http://localhost:3004", "access.token.claim": "true" } } ] }')"

# ── Credentials for the capability's binds ──────────────────────────────────────────────────
{
  echo "client-secret: \"${KC_CLIENT_SECRET}\""
  echo "refresh-token: \"${REFRESH_TOKEN}\""
  echo "jwt-private-key: |"
  sed 's/^/  /' "$WORK/key.pem"
} > "${SECRETS_DIR}/consumed-oauth2.yaml"

FEATURE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# ── Upstream GraphQL API (stopped by run.sh) ─────────────────────────────────────────────────
docker rm -f ikanos-e2e-gql > /dev/null 2>&1 || true
docker run -d --name ikanos-e2e-gql --network host \
  -v "${FEATURE_DIR}/graphql-upstream.py:/app/graphql-upstream.py:ro" \
  python:3.12-alpine python -u /app/graphql-upstream.py > /dev/null

GQL_UP=false
for _ in $(seq 1 30); do
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "http://localhost:3006/graphql" \
    -H "Content-Type: application/json" -d '{"query":"{ whoami { sub } }"}' || true)
  if [ "$CODE" = "401" ]; then
    echo "  upstream GraphQL API is up (401 without a token)"
    GQL_UP=true
    break
  fi
  sleep 2
done
if [ "$GQL_UP" != "true" ]; then
  echo "  upstream GraphQL API did not answer 401 on :3006"
  docker logs ikanos-e2e-gql || true
  docker rm -f ikanos-e2e-gql > /dev/null 2>&1 || true
  exit 1
fi

# ── Upstream MCP server (stopped by run.sh) ──────────────────────────────────────────────────
docker rm -f ikanos-e2e-rs > /dev/null 2>&1 || true
docker run -d --name ikanos-e2e-rs --network host \
  -v "${FEATURE_DIR}/resource-server.yml:/app/test.capability.yaml" \
  -v "${SECRETS_DIR}:/app/shared" \
  "$IKANOS_IMAGE" serve /app/test.capability.yaml > /dev/null

for _ in $(seq 1 30); do
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "http://localhost:3004" \
    -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":0,"method":"ping"}' || true)
  if [ "$CODE" = "401" ]; then
    echo "  upstream MCP server is up (401 without a token)"
    exit 0
  fi
  sleep 2
done
echo "  upstream MCP server did not answer 401 on :3004"
docker logs ikanos-e2e-rs || true
docker rm -f ikanos-e2e-rs ikanos-e2e-gql > /dev/null 2>&1 || true
exit 1
