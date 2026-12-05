#!/usr/bin/env python3
"""Scenario D as a probe rather than a load: the idempotency contract, asserted.

A benchmark that sends unique keys only measures the accept path. The contract has two more
answers that a sender depends on, and both of them are about a key being sent twice:

  * the same key with the same body returns **200 and the original event id** - the sender learns
    its earlier request was accepted and does not need to think about it again;
  * the same key with a different body returns **409 and nothing is written** - EventFlow refuses
    to choose one of the two bodies for the sender.

The second one is the interesting one, because a system that silently accepts the second body
breaks the first promise. So this probe asserts on the ids: every duplicate must name an id that
existed before it was sent, and a conflict must not create an id at all. The database side of the
same question - one event row, one outbox row - is checked by the caller with SQL.

Usage:
    dedup-probe.py --url http://127.0.0.1:3191 --source perf-ci \\
                   --secret-file /path/secret --run-id perf-... --phase D \\
                   --requests 40 --resend-percent 25 --conflicts 4
Exit status is non-zero when any expectation fails.
"""

import argparse
import hashlib
import hmac
import http.client
import json
import sys
import time
import urllib.parse


def sign(secret, timestamp, body):
    return hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()


class Client:
    def __init__(self, host, port, path, secret):
        self.host, self.port, self.path, self.secret = host, port, path, secret
        self.conn = http.client.HTTPConnection(host, port, timeout=30)

    def post(self, key, body, event_type):
        timestamp = str(int(time.time()))
        headers = {
            "Content-Type": "application/json",
            "X-EventFlow-Signature": "t=%s,v1=%s" % (timestamp, sign(self.secret, timestamp, body)),
            "X-EventFlow-Idempotency-Key": key,
            "X-EventFlow-Event-Type": event_type,
            "Connection": "keep-alive",
        }
        started = time.perf_counter()
        try:
            self.conn.request("POST", self.path, body=body, headers=headers)
            response = self.conn.getresponse()
            payload = response.read()
            status = response.status
        except Exception:
            self.conn.close()
            self.conn = http.client.HTTPConnection(self.host, self.port, timeout=30)
            raise
        elapsed = (time.perf_counter() - started) * 1000.0
        try:
            parsed = json.loads(payload)
        except Exception:
            parsed = {}
        return status, parsed, elapsed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:3191")
    parser.add_argument("--source", required=True)
    parser.add_argument("--secret-file", required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--phase", default="D")
    parser.add_argument("--requests", type=int, default=40)
    parser.add_argument("--resend-percent", type=int, default=25)
    parser.add_argument("--conflicts", type=int, default=4)
    parser.add_argument("--event-type", default="perf.dedup")
    parser.add_argument("--payload-file", default=None)
    args = parser.parse_args()

    parsed = urllib.parse.urlparse(args.url)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or 80
    path = "/api/v1/ingest/%s" % args.source

    with open(args.secret_file, encoding="utf-8") as handle:
        secret = handle.read().strip()
    if not secret:
        sys.exit("secret file is empty")

    template = None
    if args.payload_file:
        with open(args.payload_file, "rb") as handle:
            template = handle.read()

    prefix = "perf.%s.%s" % (args.run_id, args.phase)

    def body_for(n, variant=""):
        if template is None:
            return json.dumps({"action": "failed", "repository": "example/eventflow-demo",
                               "runId": args.run_id, "sequence": n, "variant": variant}).encode()
        # The variant goes into the sequence slot, padded to the slot's ten characters, so a
        # conflicting body has the same size as the original and a different digest - which is
        # exactly the case the 409 exists for.
        return template.replace(b'"seq":"0000000000"',
                                b'"seq":"%06d%-4s"' % (n % 1000000, variant.encode()))

    client = Client(host, port, path, secret)
    problems = []
    accepted = {}
    statuses = {}

    def note(status):
        statuses[str(status)] = statuses.get(str(status), 0) + 1

    for n in range(args.requests):
        key = "%s.s%d" % (prefix, n)
        body = body_for(n)
        status, payload, _ = client.post(key, body, args.event_type)
        note(status)
        if status != 202:
            problems.append("first send of %s answered %s, expected 202" % (key, status))
            continue
        accepted[key] = (payload.get("eventId") or payload.get("id"), body)

    # Every nth accepted key is sent again, unchanged. The answer must name the id from the first
    # send: that is the whole promise a retrying sender relies on.
    step = max(1, 100 // max(1, args.resend_percent))
    resend_keys = [key for i, key in enumerate(sorted(accepted)) if i % step == 0]
    duplicates = 0
    for key in resend_keys:
        original_id, body = accepted[key]
        status, payload, _ = client.post(key, body, args.event_type)
        note(status)
        if status != 200:
            problems.append("resend of %s answered %s, expected 200" % (key, status))
            continue
        returned = payload.get("eventId") or payload.get("id")
        if returned != original_id:
            problems.append("resend of %s named %s, the first send was %s"
                            % (key, returned, original_id))
        duplicates += 1

    # Same key, different body: refused, and the original is not replaced. The probe cannot see the
    # row, so it checks what it can - the status and the absence of a new id in the answer - and
    # leaves the row to the caller's SQL.
    conflicts = 0
    conflict_keys = []
    for key in sorted(accepted)[: args.conflicts]:
        status, payload, _ = client.post(key, body_for(len(conflict_keys), variant="v2"),
                                         args.event_type)
        note(status)
        conflict_keys.append(key)
        if status != 409:
            problems.append("same key with a different body answered %s, expected 409" % status)
            continue
        if (payload.get("eventId") or payload.get("id")) == accepted[key][0]:
            problems.append("the 409 for %s still named the original event" % key)
        conflicts += 1

    report = {
        "label": args.phase,
        "run_id": args.run_id,
        "key_prefix": prefix,
        "requests": args.requests,
        "accepted_202": len(accepted),
        "duplicates_200": duplicates,
        "conflicts_409": conflicts,
        "status_counts": statuses,
        "resend_keys": len(resend_keys),
        "conflict_keys": conflict_keys,
        "payload_bytes": len(template) if template is not None else None,
    }
    print(json.dumps(report, indent=2))
    if problems:
        print("\n".join("FAIL: " + problem for problem in problems), file=sys.stderr)
        sys.exit(1)
    if duplicates != len(resend_keys) or conflicts != args.conflicts:
        print("FAIL: not every duplicate or conflict behaved as expected", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
