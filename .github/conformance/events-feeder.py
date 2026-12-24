#!/usr/bin/env python3
"""Feeds the SEP-3415 conformance fixture with events, for the mcp-events-conformance workflow.

The fixture's exposed events come from a consumed webhook source: a ship registry that reports
status changes. Nothing in the conformance suite makes events happen, so this script plays the
registry: it POSTs a signed Standard Webhooks delivery to the fixture's webhook endpoint every
interval, alternating a departure (which also starts the flow that emits the departures contract)
and a docking, until it is stopped.

Usage: ``events-feeder.py <endpoint-url>``. The secret is CONFORMANCE_HOOK_SECRET (``whsec_``
followed by base64), the one the fixture verifies with; EVENTS_FEED_INTERVAL is the interval in
seconds (default 1).
"""

import base64
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone


def sign(key: bytes, message_id: str, timestamp: str, body: bytes) -> str:
    signed = message_id.encode() + b"." + timestamp.encode() + b"." + body
    return "v1," + base64.b64encode(hmac.new(key, signed, hashlib.sha256).digest()).decode()


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: events-feeder.py <endpoint-url>", file=sys.stderr)
        return 2
    url = sys.argv[1]
    secret = os.environ["CONFORMANCE_HOOK_SECRET"]
    key = base64.b64decode(secret.removeprefix("whsec_"))
    interval = float(os.environ.get("EVENTS_FEED_INTERVAL", "1"))
    count = 0
    while True:
        count += 1
        status = "departed" if count % 2 else "docked"
        delivery = str(uuid.uuid4())
        body = json.dumps({
            "delivery_id": delivery,
            "imo_number": "IMO%07d" % (9000000 + count % 10),
            "operational_status": status,
            "changed_at": datetime.now(timezone.utc).isoformat(),
        }).encode()
        timestamp = str(int(time.time()))
        request = urllib.request.Request(url, data=body, method="POST", headers={
            "content-type": "application/json",
            "webhook-id": delivery,
            "webhook-timestamp": timestamp,
            "webhook-signature": sign(key, delivery, timestamp, body),
        })
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                response.read()
        except (urllib.error.URLError, OSError) as e:
            # The fixture may still be starting, or stopping: try again at the next tick
            print(f"delivery {count} failed: {e}", file=sys.stderr, flush=True)
        time.sleep(interval)


if __name__ == "__main__":
    sys.exit(main())
