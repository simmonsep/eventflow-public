#!/usr/bin/env python3
"""Signed ingest load, paced to a planned arrival rate, measured at the client.

Standard library only: this runs on the dev host, which is not supposed to fetch packages for a
benchmark.

Three things this reports that the previous version did not, and why each matters:

* **Every status separately.** `accepted` used to mean 200 or 202, so a run that was half
  duplicates looked as fast as a run that was all new events. 202 is the accept path, 200 is the
  duplicate path, 409 is a key reused with a different body, 503 is backpressure. They are counted
  apart, and the latency of each is kept apart too: the 202 path is the one a capacity number is
  about.
* **A planned rate, and how far off it ran.** Fixed concurrency measures concurrency, not arrival:
  when the server slows down, the driver slows down with it and reports a healthy rate. `--rate`
  schedules each request at `start + n/rate` and records how late it actually left, so a run that
  could not keep up says so instead of flattering itself.
* **Nearest-rank percentiles computed correctly.** The old code used `round(p/100*N)`, which lands
  on the wrong sample at the boundaries; this uses `ceil(p/100*N)` and reports the sample count
  with every figure, because a P99 over 60 samples is a different statement from a P99 over 6000.

Every request carries its own run/phase-scoped key, so the run can be reconciled from the database
by prefix rather than by a time window that other writers can fall into:

    ingest-load.py --url http://127.0.0.1:3191 --source perf-ci --secret-file /path \\
                   --run-id perf-20261204T120000Z --phase B.measure --rate 20 --requests 1200

Exit status is part of the contract: the driver returns non-zero when a request had a status the
caller did not allow, when any request got no response, or when `--expect-accepted` was given and
the count disagrees. A benchmark that cannot fail is a benchmark that cannot be trusted.
"""

import argparse
import hashlib
import hmac
import http.client
import json
import math
import queue
import sys
import threading
import time
import urllib.parse

# Statuses a run may legitimately see. Anything else (a 500, a 502, a connection reset) fails the
# run unless the caller says otherwise: those are the failures a capacity number must not hide.
ALLOWED = {200, 202, 409, 503}


def sign(secret: str, timestamp: str, body: bytes) -> str:
    message = timestamp.encode() + b"." + body
    return hmac.new(secret.encode(), message, hashlib.sha256).hexdigest()


def percentile(sorted_values, p):
    """Nearest-rank: the ceil(p*N)-th smallest sample, 1-based."""
    if not sorted_values:
        return None
    rank = max(1, math.ceil(p / 100.0 * len(sorted_values)))
    return sorted_values[min(rank, len(sorted_values)) - 1]


def summarise(values):
    values = sorted(values)
    if not values:
        return {"samples": 0}
    return {
        "samples": len(values),
        "min": round(values[0], 1),
        "p50": round(percentile(values, 50), 1),
        "p95": round(percentile(values, 95), 1),
        "p99": round(percentile(values, 99), 1),
        "max": round(values[-1], 1),
    }


class Sender:
    """One keep-alive connection, reused for every request it takes from the work queue."""

    def __init__(self, host, port, path, secret, event_type, keys, results, lock, template):
        self.host = host
        self.port = port
        self.path = path
        self.secret = secret
        self.event_type = event_type
        self.keys = keys
        self.results = results
        self.lock = lock
        self.template = template
        self.conn = http.client.HTTPConnection(host, port, timeout=30)

    def run(self, work):
        # A blocking get, ended by a sentinel. The first version used get_nowait and broke out on
        # an empty queue - which every sender did immediately, because they start before the first
        # request is queued. The producer then queued its work, called join(), and waited for
        # threads that had already exited: the run hung instead of failing, which is the worst of
        # the two.
        while True:
            item = work.get()
            if item is None:
                work.task_done()
                return
            try:
                self.send(item)
            finally:
                work.task_done()
        try:
            self.conn.close()
        except Exception:
            pass

    def send(self, item):
        n, planned_at = item["n"], item["planned_at"]
        if self.template is None:
            body = json.dumps({
                "action": "failed",
                "repository": "example/eventflow-demo",
                "runId": item["run_id"],
                "phase": item["phase"],
                "sequence": n,
                "conclusion": "failure",
            }).encode()
        else:
            # A fixed-width slot keeps every request the same size, so "150 B" and "4 KiB" are
            # statements about the run rather than about its first request.
            body = self.template.replace(b'"seq":"0000000000"', b'"seq":"%010d"' % n)
        timestamp = str(int(time.time()))
        headers = {
            "Content-Type": "application/json",
            "X-EventFlow-Signature": "t=%s,v1=%s" % (timestamp, sign(self.secret, timestamp, body)),
            "X-EventFlow-Idempotency-Key": self.keys(n),
            "X-EventFlow-Event-Type": self.event_type,
            "Connection": "keep-alive",
        }
        started = time.perf_counter()
        # Lateness is measured before the request is written: it says how far the *schedule*
        # slipped, which is the driver's own limit and must not be confused with server latency.
        lateness_ms = (started - planned_at) * 1000.0
        status = None
        error = None
        try:
            self.conn.request("POST", self.path, body=body, headers=headers)
            response = self.conn.getresponse()
            payload = response.read()
            status = response.status
            if status not in ALLOWED:
                error = payload[:200].decode("utf-8", "replace")
        except Exception as exc:  # noqa: BLE001 - counted, not classified
            error = repr(exc)
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = http.client.HTTPConnection(self.host, self.port, timeout=30)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        with self.lock:
            self.results.append({
                "n": n, "ms": elapsed_ms, "status": status, "error": error,
                "lateness_ms": lateness_ms,
            })


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:3191")
    parser.add_argument("--source", required=True)
    parser.add_argument("--secret-file", required=True)
    parser.add_argument("--requests", type=int, default=200)
    parser.add_argument("--rate", type=float, default=None,
                        help="planned new events per second; without it the fixed-concurrency mode runs")
    parser.add_argument("--concurrency", type=int, default=8,
                        help="senders; in --rate mode this is the ceiling on in-flight requests")
    parser.add_argument("--event-type", default="ci.failed")
    parser.add_argument("--label", default="ingest")
    parser.add_argument("--path", default=None,
                        help="override the ingest path (calibration posts the same signed request "
                             "at an endpoint that only has to answer)")
    parser.add_argument("--payload-file", default=None,
                        help="fixed body fixture; the sequence is written into a 10-digit slot so the "
                             "size stays exactly the file's size")
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--phase", required=True)
    parser.add_argument("--expect-accepted", type=int, default=None,
                        help="fail unless exactly this many requests returned 202")
    parser.add_argument("--allow-duplicates", action="store_true",
                        help="tolerate 200s; by default a duplicate is a broken fixture, not a result")
    args = parser.parse_args()

    parsed = urllib.parse.urlparse(args.url)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or 80
    path = args.path or "/api/v1/ingest/%s" % args.source

    template = None
    if args.payload_file:
        with open(args.payload_file, "rb") as handle:
            template = handle.read()
        if b'"seq":"0000000000"' not in template:
            sys.exit('payload fixture has no "seq":"0000000000" slot to hold the sequence')

    with open(args.secret_file, encoding="utf-8") as handle:
        secret = handle.read().strip()
    if not secret:
        sys.exit("secret file is empty")

    # The prefix is the reconciliation key: `perf.<run>.<phase>.<n>` shares no prefix with another
    # run's keys, so a database check can count this phase without a time window.
    prefix = "perf.%s.%s" % (args.run_id, args.phase)

    def keys(n):
        return "%s.%d" % (prefix, n)

    work = queue.Queue()
    results = []
    lock = threading.Lock()
    senders = [
        threading.Thread(
            target=Sender(host, port, path, secret, args.event_type, keys, results, lock,
                          template).run,
            args=(work,),
            name="load-%d" % i)
        for i in range(args.concurrency)
    ]
    for thread in senders:
        thread.start()

    started = time.perf_counter()
    # Pacing happens here, on the producer, so every sender sees the same schedule. A request that
    # is due while no sender is free simply leaves late, and says by how much.
    for n in range(args.requests):
        planned_at = started + (n / args.rate) if args.rate else time.perf_counter()
        delay = planned_at - time.perf_counter()
        if delay > 0:
            time.sleep(delay)
        work.put({"n": n, "planned_at": planned_at, "run_id": args.run_id, "phase": args.phase})
    for _ in senders:
        work.put(None)
    work.join()
    for thread in senders:
        thread.join()
    wall = time.perf_counter() - started

    by_status = {}
    for row in results:
        key = str(row["status"]) if row["status"] is not None else "no-response"
        by_status[key] = by_status.get(key, 0) + 1

    accepted = [r for r in results if r["status"] == 202]
    report = {
        "label": args.label,
        "path": path,
        "payload_file": args.payload_file,
        "payload_bytes": len(template) if template is not None else None,
        "run_id": args.run_id,
        "phase": args.phase,
        "key_prefix": prefix,
        "planned_requests": args.requests,
        "sent_requests": len(results),
        "missed": args.requests - len(results),
        "planned_rate_rps": args.rate,
        "achieved_rate_rps": round(len(results) / wall, 2) if wall > 0 else None,
        "concurrency": args.concurrency,
        "wall_seconds": round(wall, 3),
        "status_counts": by_status,
        "accepted_202": len(accepted),
        "latency_ms_all_responses": summarise([r["ms"] for r in results if r["status"] is not None]),
        "latency_ms_202_only": summarise([r["ms"] for r in accepted]),
        "schedule_lateness_ms": summarise([r["lateness_ms"] for r in results]),
        "first_error": next((r["error"] for r in results if r["error"]), None),
    }
    print(json.dumps(report, indent=2))

    problems = []
    unexpected = {status: count for status, count in by_status.items()
                  if status not in {"200", "202", "409", "503"}}
    if unexpected:
        problems.append("statuses outside the contract: %s" % unexpected)
    if by_status.get("no-response"):
        problems.append("%d request(s) got no response" % by_status["no-response"])
    if by_status.get("200") and not args.allow_duplicates:
        problems.append("%d duplicate response(s): the fixture reused keys" % by_status["200"])
    if args.expect_accepted is not None and len(accepted) != args.expect_accepted:
        problems.append("expected %d accepted, got %d" % (args.expect_accepted, len(accepted)))
    if report["missed"]:
        problems.append("%d planned request(s) were never sent" % report["missed"])
    if problems:
        print("\n".join("FAIL: " + problem for problem in problems), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
