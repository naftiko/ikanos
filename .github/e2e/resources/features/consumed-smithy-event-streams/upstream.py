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
"""The upstream of the consumed-smithy-event-streams e2e feature.

Answers GET /subscribe/{topic}?count=N of streamer.smithy (restJson1) with an output event
stream: N AWS event stream messages, each a `note` event with a `seq` header and a JSON payload
{"text": "e<seq>"}, framed as the AWS event stream encoding says (prelude, prelude CRC32,
headers, payload, message CRC32). Usage: upstream.py PORT
"""

import json
import struct
import sys
import zlib
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse


def header_string(name, value):
    encoded = value.encode("utf-8")
    return (bytes([len(name)]) + name.encode("ascii") + bytes([7])
            + struct.pack(">H", len(encoded)) + encoded)


def header_int32(name, value):
    return bytes([len(name)]) + name.encode("ascii") + bytes([4]) + struct.pack(">i", value)


def message(headers, payload):
    total = 12 + len(headers) + len(payload) + 4
    prelude = struct.pack(">II", total, len(headers))
    prelude += struct.pack(">I", zlib.crc32(prelude) & 0xFFFFFFFF)
    body = prelude + headers + payload
    return body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)


def note(seq):
    headers = (header_string(":message-type", "event") + header_string(":event-type", "note")
               + header_string(":content-type", "application/json") + header_int32("seq", seq))
    return message(headers, json.dumps({"text": "e%d" % seq}).encode("utf-8"))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        url = urlparse(self.path)
        parts = url.path.split("/")
        if len(parts) != 3 or parts[1] != "subscribe":
            self.send_error(404)
            return
        count = int(parse_qs(url.query).get("count", ["0"])[0])
        body = b"".join(note(seq) for seq in range(count))
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.amazon.eventstream")
        self.send_header("x-topic", parts[2])
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        sys.stderr.write("upstream: " + (fmt % args) + "\n")


if __name__ == "__main__":
    HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
