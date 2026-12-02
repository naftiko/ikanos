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
# run.sh — E2E test for the consumed-grpc-plaintext-credential feature
#
# The capability sends a bearer token to a remote gRPC host over a plaintext http://
# endpoint, which the engine refuses when it loads (only an https:// endpoint, a loopback
# address or a tunnel may carry a credential). This checks that the image, with the
# ikanos-client-grpc module in /app/lib, refuses to start it and says why.
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, IKANOS_LIB_DIR
#
# The workflow starts ikanos before calling this script and removes the container after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

echo "================================================================"
echo "Feature: consumed-grpc-plaintext-credential (refused at startup)"
echo "================================================================"

assert_refused "grpc-bearer-over-plaintext-refused" \
  "sends a credential over plaintext HTTP/2 to 'orders.example.com'"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
