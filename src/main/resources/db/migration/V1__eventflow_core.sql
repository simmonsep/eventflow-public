-- EventFlow core schema.
--
-- Three invariants live in this file and nowhere else:
--   1. one accepted event per (workspace, source, external idempotency key);
--   2. exactly one outbox record per accepted event;
--   3. a worker only ever updates the outbox row it still holds the lease for.
-- The relay re-checks (3) with the lease_version comparison, the other two are constraints.

create table workspace (
    id         uuid primary key,
    slug       text not null unique,
    name       text not null,
    created_at timestamptz not null default now()
);

create table event_source (
    id                            uuid primary key,
    workspace_id                  uuid not null references workspace (id) on delete cascade,
    -- The ingest path carries only the source key, so the key is unique across the whole
    -- installation. The (workspace_id, source_key) constraint below keeps the resource
    -- model honest for later phases that address sources per workspace.
    source_key                    text not null unique,
    name                          text not null,
    adapter                       text not null check (adapter in ('GENERIC', 'GITHUB')),
    -- AES-256-GCM ciphertext, prefix "enc:v1:". Plaintext never reaches this column.
    signing_secret_ciphertext     text not null,
    timestamp_tolerance_seconds   integer not null default 300 check (timestamp_tolerance_seconds >= 0),
    -- For how long a repeated idempotency key is still recognised as a duplicate. The row
    -- is retained at least this long, so the guarantee holds for the same period.
    dedup_window_hours            integer not null default 168 check (dedup_window_hours > 0),
    max_payload_bytes             integer not null default 1048576 check (max_payload_bytes > 0),
    enabled                       boolean not null default true,
    created_at                    timestamptz not null default now(),
    updated_at                    timestamptz not null default now(),
    constraint event_source_workspace_key_unique unique (workspace_id, source_key)
);

create table accepted_event (
    id                        uuid primary key,
    workspace_id              uuid not null references workspace (id),
    source_id                 uuid not null references event_source (id),
    external_idempotency_key  text not null,
    -- sha-256 (hex) over the exact request bytes that were signed. The byte scope is part of
    -- the public contract, see docs/api-ingress.md.
    payload_digest            text not null,
    event_type                text not null,
    event_version             text not null default '1',
    occurred_at               timestamptz,
    received_at               timestamptz not null,
    correlation_id            text,
    raw_payload               jsonb not null,
    payload_bytes             integer not null,
    status                    text not null default 'ACCEPTED'
                              check (status in ('ACCEPTED', 'ROUTED', 'REJECTED')),
    constraint accepted_event_idempotency_unique
        unique (workspace_id, source_id, external_idempotency_key)
);

create index accepted_event_received_idx on accepted_event (received_at desc);

create table outbox_record (
    id              uuid primary key,
    aggregate_type  text not null,
    aggregate_id    uuid not null,
    topic           text not null,
    -- Equal to the aggregate id: one stable partition key per event, so a redelivery of the
    -- same event can never overtake itself on a different partition.
    partition_key   text not null,
    payload         jsonb not null,
    status          text not null default 'PENDING'
                    check (status in ('PENDING', 'PUBLISHED', 'FAILED')),
    attempts        integer not null default 0,
    next_attempt_at timestamptz not null default now(),
    lease_owner     text,
    lease_expires_at timestamptz,
    -- Bumped on every claim. A worker that lost its lease can no longer write the outcome.
    lease_version   integer not null default 0,
    last_error      text,
    created_at      timestamptz not null default now(),
    published_at    timestamptz,
    -- One outbox record per accepted event: the "same event, two outbox rows" bug is
    -- unrepresentable rather than merely unlikely.
    constraint outbox_aggregate_unique unique (aggregate_type, aggregate_id)
);

create index outbox_claimable_idx on outbox_record (next_attempt_at) where status = 'PENDING';
create index outbox_pending_created_idx on outbox_record (created_at) where status = 'PENDING';

-- Diagnostics for requests that were authenticated but refused because the idempotency key
-- was reused with a different body. Kept out of accepted_event on purpose: a conflict is not
-- an accepted event and must not be queryable as one.
create table ingress_rejection (
    id                        uuid primary key,
    workspace_id              uuid,
    source_id                 uuid,
    external_idempotency_key  text,
    reason                    text not null,
    detail                    text,
    offered_digest            text,
    existing_event_id         uuid,
    received_at               timestamptz not null default now()
);

create index ingress_rejection_received_idx on ingress_rejection (received_at desc);
