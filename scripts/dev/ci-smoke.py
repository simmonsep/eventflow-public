#!/usr/bin/env python3
"""End-to-end smoke against a running stack, using only the public HTTP surface.

This is the CI gate: the stack starts from compose.yaml, the jar is the one the same commit
built, and the only thing exercised is what a sender and an operator would do — log in, create
a source, sign one event, and read it back.

It is deliberately not a unit test. The question it answers is "did the assembled system come
up and accept work", which no test that stubs the transport can answer.

Two optional phases prove the parts that only exist when the whole stack is running:

  EVENTFLOW_SMOKE_TARGET_URL     a target the app may reach. A rule is created for it, an
                                 event is sent, and the delivery has to reach a terminal state.
                                 This is the only check that says the relay, the router and
                                 the worker are all alive at the same time.
  EVENTFLOW_SMOKE_REFUSED_URL    a target the app must refuse. The answer has to be a
                                 refusal, and the refusal has to arrive before anything is
                                 sent - a policy that refuses after the connection would
                                 still have touched the destination.

Env: EVENTFLOW_BASE (default http://127.0.0.1:3180)
     EVENTFLOW_ADMIN_USER / EVENTFLOW_ADMIN_PASSWORD
     EVENTFLOW_SMOKE_TARGET_URL / EVENTFLOW_SMOKE_REFUSED_URL
"""
from __future__ import annotations

import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE = os.environ.get("EVENTFLOW_BASE", "http://127.0.0.1:3180").rstrip("/")
USER = os.environ.get("EVENTFLOW_ADMIN_USER", "admin")
PASSWORD = os.environ.get("EVENTFLOW_ADMIN_PASSWORD", "")
TARGET_URL = os.environ.get("EVENTFLOW_SMOKE_TARGET_URL", "")
REFUSED_URL = os.environ.get("EVENTFLOW_SMOKE_REFUSED_URL", "")
DELIVERY_TIMEOUT = int(os.environ.get("EVENTFLOW_SMOKE_TIMEOUT", "60"))


def call(method: str, path: str, body: bytes | None = None, headers: dict[str, str] | None = None,
         expect: tuple[int, ...] = (200,)) -> tuple[int, dict]:
    req = urllib.request.Request(BASE + path, data=body, method=method)
    for key, value in (headers or {}).items():
        req.add_header(key, value)
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            status, payload = response.status, response.read()
    except urllib.error.HTTPError as e:
        status, payload = e.code, e.read()
    if status not in expect:
        raise SystemExit(f"{method} {path} -> {status}, expected {expect}: {payload[:400]!r}")
    return status, (json.loads(payload) if payload else {})


def sign(secret: str, timestamp: str, body: bytes) -> str:
    digest = hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return f"t={timestamp},v1={digest}"


def ingest(source_key: str, secret: str, body: bytes, event_type: str) -> tuple[int, dict]:
    timestamp = str(int(time.time()))
    return call(
        "POST", f"/api/v1/ingest/{source_key}", body,
        {
            "Content-Type": "application/json",
            "X-EventFlow-Signature": sign(secret, timestamp, body),
            "X-EventFlow-Idempotency-Key": uuid.uuid4().hex,
            "X-EventFlow-Event-Type": event_type,
        },
        expect=(200, 202),
    )


def main() -> int:
    if not PASSWORD:
        raise SystemExit("EVENTFLOW_ADMIN_PASSWORD is not set; refusing to guess a credential")

    # 1. health: the process is up and Flyway finished before it started serving
    status, health = call("GET", "/actuator/health")
    if health.get("status") != "UP":
        raise SystemExit(f"health is {health.get('status')!r}, not UP")
    print(f"health UP ({status})")

    # 2. login: the configured credential works, so the account path is not silently degraded
    _, login = call("POST", "/api/auth/login",
                    json.dumps({"username": USER, "password": PASSWORD}).encode(),
                    {"Content-Type": "application/json"})
    token = login["token"]
    auth = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    print(f"login ok as {login['user']['username']} ({login['user']['role']})")

    # 3. source: a fresh key per run, so a repeated smoke never depends on earlier state
    source_key = f"smoke-{uuid.uuid4().hex[:12]}"
    # 201: the source was created. The API answers 200 when the key already existed.
    _, created = call("POST", "/api/sources",
                      json.dumps({"sourceKey": source_key, "name": "CI smoke"}).encode(), auth,
                      expect=(200, 201))
    secret = created["secret"]
    print(f"source {source_key} created, ingest path {created['source']['ingestPath']}")

    # 4. one signed event, signed exactly as docs/ingress.md describes
    event_body = json.dumps({"action": "opened", "number": 1}).encode()
    status, ingested = ingest(source_key, secret, event_body, "ci.smoke")
    event_id = ingested["eventId"]
    print(f"ingested as {ingested['status']} ({status}) event={event_id}")

    # 5. read back through the operator API: accepted is only real if it is queryable.
    #    The detail call returns an envelope - the event is under "event", the deliveries
    #    are a sibling of it - so the smoke reads the same shape the workbench renders.
    _, detail = call("GET", f"/api/events/{event_id}", None, {"Authorization": f"Bearer {token}"})
    event = detail.get("event") or {}
    if str(event.get("id", "")).lower() != str(event_id).lower():
        raise SystemExit(f"event {event_id} not readable back: {detail}")
    print(f"event readable back, status={event.get('status')}, "
          f"deliveries={len(detail.get('deliveries') or [])}")

    # 6. a bad signature must be refused — a smoke that only proves the happy path would pass
    #    against a build with signature verification removed.
    timestamp = str(int(time.time()))
    bad = hmac.new(b"wrong-secret", timestamp.encode() + b"." + event_body,
                   hashlib.sha256).hexdigest()
    call("POST", f"/api/v1/ingest/{source_key}", event_body,
         {
             "Content-Type": "application/json",
             "X-EventFlow-Signature": f"t={timestamp},v1={bad}",
             "X-EventFlow-Idempotency-Key": uuid.uuid4().hex,
             "X-EventFlow-Event-Type": "ci.smoke",
         },
         expect=(401,))
    print("bad signature rejected 401")

    # 7. optional: a destination the policy must refuse. The refusal has to happen before
    #    the connection, so a 4xx from the API is the proof - not a timeout.
    if REFUSED_URL:
        _, refused = call("POST", "/api/targets",
                          json.dumps({"targetKey": f"smoke-refused-{uuid.uuid4().hex[:8]}",
                                      "name": "must be refused",
                                      "url": REFUSED_URL}).encode(), auth,
                          expect=(400, 403))
        print(f"outbound policy refused {REFUSED_URL}: {refused.get('error', 'refused')}")

    # 8. optional: a destination that is allowed, and a delivery that has to arrive. This is
    #    the phase that needs the relay, the router and the worker to all be running.
    if TARGET_URL:
        target_key = f"smoke-target-{uuid.uuid4().hex[:8]}"
        call("POST", "/api/targets",
             json.dumps({"targetKey": target_key, "name": "Smoke receiver", "url": TARGET_URL,
                         "timeoutMs": 3000, "maxAttempts": 3}).encode(), auth,
             expect=(200, 201))
        call("POST", "/api/rules",
             json.dumps({"name": f"Smoke rule {target_key}", "priority": 10,
                         "matchEventType": "ci.smoke", "targetKey": target_key}).encode(), auth,
             expect=(200, 201))
        print(f"target {target_key} -> {TARGET_URL} and a matching rule created")

        _, delivered = ingest(source_key, secret, json.dumps({"action": "deliver"}).encode(),
                              "ci.smoke")
        delivery_event = delivered["eventId"]
        deadline = time.time() + DELIVERY_TIMEOUT
        rows: list[dict] = []
        while time.time() < deadline:
            _, view = call("GET", f"/api/events/{delivery_event}", None,
                           {"Authorization": f"Bearer {token}"})
            rows = view.get("deliveries") or []
            if any(row.get("status") in ("SUCCEEDED", "FAILED") for row in rows):
                break
            time.sleep(0.5)
        if not rows:
            raise SystemExit(f"event {delivery_event} produced no delivery at all")
        state = rows[0].get("status")
        if state != "SUCCEEDED":
            raise SystemExit(f"delivery did not succeed: {rows[0]}")
        print(f"delivery {rows[0].get('id')} SUCCEEDED after {rows[0].get('attempts')} attempt(s)")

    print("SMOKE OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
