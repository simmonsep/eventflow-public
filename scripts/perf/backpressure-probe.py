#!/usr/bin/env python3
"""The entry boundary under backpressure, asserted rather than read.

`IngestService.guardBacklog` refuses a request with `503 outbox_backlog` and `Retry-After: 5` once
the outbox holds `max-pending-outbox` unpublished rows. That is a contract with a sender: a status
it can branch on, a header that says how long to wait, and - the part that is easy to get wrong -
no row for a request that was refused. Until this probe ran, all three were a reading of the code.

The shape follows the experiment, and the order is the point:

  * **fill** - one at a time, up to one row below the limit. A single stream on purpose: the guard
    is a read-then-write, so senders that arrive together can pass it together and the count stops
    being the limit.
  * **burst** - `--burst` requests released at that boundary, all at once. This is the only place
    the overshoot is visible: a burst that starts at or above the limit is refused by every sender
    and measures nothing. What it returns is the width of the read-to-commit gap, counted rather
    than argued.
  * **refuse** - `--excess` more, each expected 503 with `Retry-After` and `code=outbox_backlog`,
    and none of them naming an event id.

What the probe cannot see is the row: a refusal that still wrote one looks exactly like a refusal
that did not. The caller checks that by key prefix, which is why every request here carries
`perf.<run-id>.<phase>.{fill,burst,refuse}.<n>`.

Usage:
    backpressure-probe.py --url http://127.0.0.1:3191 --source perf-ci \\
        --secret-file /path/secret --run-id perf-... --phase BP \\
        --limit 50 --excess 20 --burst 32 --summary-file /tmp/bp.json

`--summary-file` receives the same report as JSON, so the caller can compare the application's own
refusal counter with the number of 503s this probe actually saw. Exit status is non-zero when any
expectation fails.
"""

import argparse
import hashlib
import hmac
import http.client
import json
import math
import sys
import threading
import time
import urllib.parse


def sign(secret, timestamp, body):
    return hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()


class Client:
    """One connection, one request at a time. Headers are returned because they are the subject."""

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
        try:
            self.conn.request("POST", self.path, body=body, headers=headers)
            response = self.conn.getresponse()
            payload = response.read()
            status = response.status
            retry_after = response.getheader("Retry-After")
        except Exception:
            self.conn.close()
            self.conn = http.client.HTTPConnection(self.host, self.port, timeout=30)
            raise
        try:
            parsed = json.loads(payload)
        except Exception:
            parsed = {}
        return status, parsed, retry_after


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:3191")
    parser.add_argument("--source", required=True)
    parser.add_argument("--secret-file", required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--phase", default="BP", help="key phase; .fill/.burst/.refuse are appended")
    parser.add_argument("--limit", type=int, default=50,
                        help="the app's max-pending-outbox for this window")
    parser.add_argument("--excess", type=int, default=20)
    parser.add_argument("--expect-retry-after", default="5")
    parser.add_argument("--burst", type=int, default=32)
    parser.add_argument("--burst-concurrency", type=int, default=16)
    parser.add_argument("--event-type", default="perf.nomatch",
                        help="a type no rule matches, so only the outbox is in play")
    parser.add_argument("--payload-file", default=None)
    parser.add_argument("--summary-file", default=None)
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

    def key_for(part, n):
        return "perf.%s.%s.%s.%d" % (args.run_id, args.phase, part, n)

    def body_for(n):
        if template is None:
            return json.dumps({"action": "failed", "runId": args.run_id, "sequence": n}).encode()
        return template.replace(b'"seq":"0000000000"', b'"seq":"%010d"' % (n % 10000000000))

    problems = []

    def expect(status, key, wanted, why):
        if status != wanted:
            problems.append("%s answered %s, expected %s (%s)" % (key, status, wanted, why))
            return False
        return True

    client = Client(host, port, path, secret)

    # The burst needs a row to spare, or every sender in it is refused by the same row count and
    # the window it exists to measure never opens.
    fill_target = args.limit - 1 if args.burst > 0 else args.limit

    # --- fill -------------------------------------------------------------------------------
    fill_ok = 0
    fill_bad = {}
    for n in range(fill_target):
        key = key_for("fill", n)
        status, payload, _ = client.post(key, body_for(n), args.event_type)
        if expect(status, key, 202, "the outbox is below its limit"):
            fill_ok += 1
        else:
            fill_bad[str(status)] = fill_bad.get(str(status), 0) + 1

    # --- burst at the boundary --------------------------------------------------------------
    # Released together on purpose: this is the only way to see that the limit is a check and not
    # a lock. Each thread gets its own connection so the client is not the thing being measured.
    burst_accepted = 0
    burst_refused = 0
    burst_other = {}
    if args.burst > 0:
        workers = max(1, min(args.burst_concurrency, args.burst))
        per_worker = int(math.ceil(args.burst / float(workers)))
        gate = threading.Barrier(workers)
        lock = threading.Lock()

        def burst_worker(index):
            nonlocal burst_accepted, burst_refused
            local = Client(host, port, path, secret)
            gate.wait()
            accepted = refused_here = 0
            other = {}
            for j in range(per_worker):
                n = index * per_worker + j
                if n >= args.burst:
                    break
                try:
                    status, _, _ = local.post(key_for("burst", n), body_for(fill_target + n),
                                              args.event_type)
                except Exception:
                    # A sender that got no answer is not a 503; counting it as one would report a
                    # boundary this probe never observed.
                    other["no-response"] = other.get("no-response", 0) + 1
                    continue
                if status == 202:
                    accepted += 1
                elif status == 503:
                    refused_here += 1
                else:
                    other[str(status)] = other.get(str(status), 0) + 1
            with lock:
                burst_accepted += accepted
                burst_refused += refused_here
                for status, count in other.items():
                    burst_other[status] = burst_other.get(status, 0) + count

        threads = [threading.Thread(target=burst_worker, args=(i,)) for i in range(workers)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()

        if burst_other:
            problems.append("the burst saw statuses outside 202/503: %s" % burst_other)
        answered = burst_accepted + burst_refused + sum(burst_other.values())
        if answered != args.burst:
            problems.append("the burst sent %d requests and accounted for %d; a sender that never "
                            "got an answer is a failure the count must not hide"
                            % (args.burst, answered))
        # One row each, at most, for the senders that were in flight together. More than that and
        # the guard is not what the code says it is.
        if burst_accepted > workers:
            problems.append("the burst added %d rows with %d senders in flight, which is more than "
                            "the read-then-write gap can explain" % (burst_accepted, workers))

    # --- refuse -----------------------------------------------------------------------------
    refused = 0
    refused_bad = {}
    retry_seen = {}
    codes = {}
    named_ids = 0
    for n in range(args.excess):
        key = key_for("refuse", n)
        status, payload, retry_after = client.post(key, body_for(fill_target + args.burst + n),
                                                   args.event_type)
        if status != 503:
            problems.append("%s answered %s, expected 503 (the outbox reached its limit)"
                            % (key, status))
            refused_bad[str(status)] = refused_bad.get(str(status), 0) + 1
            continue
        refused += 1
        retry_seen[str(retry_after)] = retry_seen.get(str(retry_after), 0) + 1
        code = payload.get("code")
        codes[str(code)] = codes.get(str(code), 0) + 1
        if str(retry_after) != str(args.expect_retry_after):
            problems.append("%s answered 503 with Retry-After %r, expected %r"
                            % (key, retry_after, args.expect_retry_after))
        if code != "outbox_backlog":
            problems.append("%s answered 503 with code %r, expected outbox_backlog" % (key, code))
        if payload.get("eventId") or payload.get("id"):
            named_ids += 1
            problems.append("%s was refused but the answer named an event" % key)

    report = {
        "label": args.phase,
        "run_id": args.run_id,
        "key_prefix": "perf.%s.%s." % (args.run_id, args.phase),
        "limit": args.limit,
        "fill_target": fill_target,
        "fill_202": fill_ok,
        "fill_other": fill_bad,
        "burst": {
            "sent": args.burst,
            "senders": min(args.burst_concurrency, args.burst) if args.burst > 0 else 0,
            "accepted_202": burst_accepted,
            "refused_503": burst_refused,
            "other": burst_other,
        },
        "refused_503": refused,
        "refused_other": refused_bad,
        "retry_after": retry_seen,
        "codes": codes,
        "refused_named_event_id": named_ids,
        "refusals_expected_by_app": refused + burst_refused,
    }
    print(json.dumps(report, indent=2))
    if args.summary_file:
        with open(args.summary_file, "w", encoding="utf-8") as handle:
            json.dump(report, handle)

    if problems:
        print("\n".join("FAIL: " + problem for problem in problems), file=sys.stderr)
        sys.exit(1)
    if fill_ok != fill_target:
        print("FAIL: %d of %d fill requests were accepted" % (fill_ok, fill_target), file=sys.stderr)
        sys.exit(1)
    if refused != args.excess:
        print("FAIL: %d of %d requests past the limit were refused with 503"
              % (refused, args.excess), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
