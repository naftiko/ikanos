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
"""The upstream MCP server of the consumed-mcp-param-headers feature (#1338), on :3007.

A stateless MCP 2026-07-28 server with two tools. `forecast` annotates its `region` argument with
`x-mcp-header: Region` (SEP-2243): a tools/call of it without an `Mcp-Param-Region` header is
refused with HeaderMismatch (-32020), and the result echoes the header it got, the tools called
so far and whether any other Mcp-Param header came. `broken` has an invalid annotation (a space
in the name), so a client leaves it out and never calls it.
"""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 3007
VERSION = "2026-07-28"

TOOLS = [
    {"name": "forecast", "description": "Forecast for a region.",
     "inputSchema": {"type": "object",
                     "properties": {"region": {"type": "string", "x-mcp-header": "Region"},
                                    "query": {"type": "string"}},
                     "required": ["region"]}},
    {"name": "broken", "description": "A tool whose annotation is invalid.",
     "inputSchema": {"type": "object",
                     "properties": {"value": {"type": "string", "x-mcp-header": "My Region"}},
                     "required": ["value"]}},
]

lock = threading.Lock()
called = []


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def answer(self, status, message):
        body = json.dumps(message).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        rpc = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        method, rid, params = rpc.get("method"), rpc.get("id"), rpc.get("params") or {}
        complete = {"resultType": "complete"}
        if method == "server/discover":
            result = {"supportedVersions": [VERSION], "capabilities": {"tools": {}},
                      "serverInfo": {"name": "param-headers-upstream", "version": "1"},
                      "ttlMs": 0, "cacheScope": "private", **complete}
        elif method == "tools/list":
            result = {"tools": TOOLS, "ttlMs": 0, "cacheScope": "private", **complete}
        elif method == "tools/call":
            name = params.get("name")
            with lock:
                called.append(name)
                seen = list(called)
            region = self.headers.get("Mcp-Param-Region")
            if name == "forecast" and region is None:
                self.answer(400, {"jsonrpc": "2.0", "id": rid, "error": {
                    "code": -32020, "message": "Header mismatch: Mcp-Param-Region is missing"}})
                return
            others = sorted(h for h in self.headers.keys()
                            if h.lower().startswith("mcp-param-") and h.lower() != "mcp-param-region")
            report = {"regionHeader": region, "otherParamHeaders": others, "called": seen}
            result = {"content": [{"type": "text", "text": json.dumps(report)}],
                      "structuredContent": report, **complete}
        else:
            result = complete
        self.answer(200, {"jsonrpc": "2.0", "id": rid, "result": result})


ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
