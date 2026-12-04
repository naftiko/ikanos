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
"""The upstream GraphQL API of the consumed-oauth2 feature (#1295), on :3006.

POST /graphql answers the query `{ whoami { sub renewed } }` for a bearer token that Keycloak's
userinfo endpoint accepts; without one, it answers 401. The first accepted token is refused once,
the way a GraphQL API refuses a whole request: 200, no `data`, and an error with
`extensions.code: UNAUTHENTICATED` and no `path`. The adapter must then renew its token and send
the document again: `renewed` is true when the token of a call differs from the refused one.
GET /stats gives the counts run.sh checks. No token is ever printed.
"""

import json
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

USERINFO = "http://localhost:8180/realms/e2e-test/protocol/openid-connect/userinfo"
PORT = 3006

lock = threading.Lock()
state = {"refused": None, "refusals": 0, "answers": 0, "unauthorized": 0}


def userinfo(token):
    """Returns the token's claims, as Keycloak's userinfo gives them, or None when refused."""
    request = urllib.request.Request(USERINFO, headers={"Authorization": "Bearer " + token})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)
    except urllib.error.HTTPError:
        return None


class Handler(BaseHTTPRequestHandler):

    def _answer(self, status, body):
        payload = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/stats":
            with lock:
                self._answer(200, {k: v for k, v in state.items() if k != "refused"})
        else:
            self._answer(404, {"error": "not found"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(length)
        if self.path != "/graphql":
            self._answer(404, {"error": "not found"})
            return
        auth = self.headers.get("Authorization") or ""
        token = auth[len("Bearer "):] if auth.startswith("Bearer ") else None
        claims = userinfo(token) if token else None
        if claims is None:
            with lock:
                state["unauthorized"] += 1
            self._answer(401, {"errors": [{"message": "a valid bearer token is required"}]})
            return
        with lock:
            if state["refused"] is None:
                state["refused"] = token
                state["refusals"] += 1
                refuse = True
            else:
                state["answers"] += 1
                refuse = False
            renewed = token != state["refused"]
        if refuse:
            self._answer(200, {"data": None, "errors": [{
                "message": "token refused", "extensions": {"code": "UNAUTHENTICATED"}}]})
        else:
            self._answer(200, {"data": {"whoami": {"sub": claims.get("sub"), "renewed": renewed}}})

    def log_message(self, fmt, *args):
        # The request line only: never a header, so never a token
        print("graphql-upstream: " + (fmt % args), flush=True)


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
