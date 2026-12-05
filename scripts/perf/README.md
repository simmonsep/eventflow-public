# Synthetic load helpers

These scripts generate **synthetic** signed webhook traffic for a local, isolated EventFlow
stack. They contain no host names, credentials, run identifiers or results from any measured
environment. The two-machine benchmark driver and its raw records stay in the private project.

Minimal local reproduction (all paths are relative to this repository):

```bash
# 1. Start an isolated stack on its own loopback port (see ../../compose.yaml).
docker compose -p eventflow-perf --env-file .env \
  -f compose.yaml -f scripts/dev/compose.perf.yml \
  up -d --wait postgres kafka redis app

# 2. A controlled HTTP target, then a fixed-rate signed sender.
python3 scripts/perf/null-acceptor.py --port 3299 &
python3 scripts/perf/ingest-load.py --url http://127.0.0.1:3191 \
  --source perf-ci --secret-file ./perf-source.secret --rate 40 --seconds 60
```

`payloads/ci-150b.json` is the 150-byte synthetic event used for the published measurements;
`scenarios.tsv` is the fixed load list; `benchmarks/queries.sql` is the reconciliation SQL,
which always filters on a run's idempotency-key prefix so a query can never count an earlier
run. Fill in `.env` from `.env.example` and generate your own source secret before running.
