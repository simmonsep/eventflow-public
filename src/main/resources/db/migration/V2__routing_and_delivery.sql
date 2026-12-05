-- Routing and delivery schema.
--
-- The invariants this phase is judged on:
--   1. one routing decision per (event, rule) — a rule that matched twice is still one decision;
--   2. one regular delivery per (event, target) — two rules aiming at the same target must not
--      create two HTTP calls;
--   3. a replay is a new delivery, never a second row under the same (event, target);
--   4. a worker can only write the outcome of the delivery whose lease version it still holds.
--
-- (3) is why delivery carries replay_batch_id and the uniqueness is split into two partial
-- indexes instead of one constraint: a nullable column in a unique constraint would not do it,
-- because NULL is not equal to NULL in PostgreSQL before 15's NULLS NOT DISTINCT.

create table delivery_target (
    id                        uuid primary key,
    workspace_id              uuid not null references workspace (id) on delete cascade,
    target_key                text not null unique,
    name                      text not null,
    kind                      text not null default 'HTTP' check (kind in ('HTTP', 'NOTIFICATION')),
    url                       text not null,
    -- Same envelope as the source secrets: enc:v1:<base64(iv||ciphertext||tag)>.
    signing_secret_ciphertext text not null,
    enabled                   boolean not null default true,
    -- Per-target isolation is a first-class setting, not a global pool: one slow receiver must
    -- not be able to occupy every worker slot.
    max_concurrency           integer not null default 4 check (max_concurrency > 0),
    timeout_ms                integer not null default 5000 check (timeout_ms between 100 and 60000),
    max_attempts              integer not null default 5 check (max_attempts between 1 and 50),
    created_at                timestamptz not null default now(),
    updated_at                timestamptz not null default now()
);

create table routing_rule (
    id               uuid primary key,
    workspace_id     uuid not null references workspace (id) on delete cascade,
    name             text not null,
    priority         integer not null default 100,
    enabled          boolean not null default true,
    -- A null condition means "any". Source and type are the cheap filters; the JSON match is the
    -- documented limited form (equality on a dotted path), not an expression language.
    match_source_id  uuid references event_source (id) on delete cascade,
    match_event_type text,
    match_payload    jsonb,
    target_id        uuid not null references delivery_target (id) on delete cascade,
    -- Bumped on every edit. A decision stores the version it used, so "which rule text routed
    -- this event" stays answerable after the rule changes.
    version          integer not null default 1,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now()
);

create index routing_rule_active_idx on routing_rule (priority) where enabled;

-- One row per delivery target the event was routed to. Written before any HTTP happens.
create table route_decision (
    id                  uuid primary key,
    workspace_id        uuid not null,
    event_id            uuid not null references accepted_event (id) on delete cascade,
    rule_id             uuid not null,
    rule_version        integer not null,
    target_id           uuid not null references delivery_target (id),
    -- Snapshot, not a join: the timeline has to keep showing the URL the event was sent to even
    -- after the target is edited or deleted.
    target_url_snapshot text not null,
    reason              text not null,
    decided_at          timestamptz not null default now(),
    constraint route_decision_one_per_rule unique (event_id, rule_id)
);

create index route_decision_event_idx on route_decision (event_id);

-- "This event has been routed" — including the case where nothing matched. The primary key makes
-- a redelivery of the same Kafka message a no-op instead of a second routing pass.
create table routing_run (
    event_id          uuid primary key references accepted_event (id) on delete cascade,
    rules_evaluated   integer not null,
    matched_count     integer not null,
    routed_at         timestamptz not null default now()
);

create table replay_batch (
    id              uuid primary key,
    workspace_id    uuid not null,
    requested_by    text not null,
    reason          text,
    event_count     integer not null default 0,
    delivery_count  integer not null default 0,
    created_at      timestamptz not null default now(),
    -- A confirmed replay can be retried by the operator without creating a second batch.
    idempotency_key text,
    constraint replay_batch_idempotent unique (workspace_id, idempotency_key)
);

create table delivery (
    id               uuid primary key,
    workspace_id     uuid not null,
    event_id         uuid not null references accepted_event (id) on delete cascade,
    target_id        uuid not null references delivery_target (id),
    route_decision_id uuid not null references route_decision (id),
    replay_batch_id  uuid references replay_batch (id) on delete set null,
    status           text not null default 'PENDING'
                     check (status in ('PENDING', 'DELIVERING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    attempts         integer not null default 0,
    next_attempt_at  timestamptz not null default now(),
    lease_owner      text,
    lease_expires_at timestamptz,
    lease_version    integer not null default 0,
    last_error       text,
    last_status_code integer,
    -- Manual retries keep the same delivery id and bump the round; the attempts of earlier rounds
    -- stay on the timeline.
    attempt_round    integer not null default 0,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now(),
    completed_at     timestamptz
);

-- One regular delivery per (event, target), whatever the number of matching rules.
create unique index delivery_regular_unique
    on delivery (event_id, target_id) where replay_batch_id is null;
-- A replay creates its own row even for the same (event, target) pair.
create unique index delivery_replay_unique
    on delivery (replay_batch_id, event_id, target_id) where replay_batch_id is not null;

create index delivery_claimable_idx on delivery (next_attempt_at) where status in ('PENDING', 'DELIVERING');
create index delivery_event_idx on delivery (event_id);
create index delivery_target_status_idx on delivery (target_id, status);

create table delivery_attempt (
    id           uuid primary key,
    delivery_id  uuid not null references delivery (id) on delete cascade,
    round        integer not null default 0,
    attempt_no   integer not null,
    started_at   timestamptz not null,
    finished_at  timestamptz,
    -- SUCCESS | RETRYABLE | PERMANENT | TIMEOUT | CONNECTION | BLOCKED
    outcome      text not null,
    status_code  integer,
    error_class  text,
    error_detail text,
    duration_ms  integer,
    constraint delivery_attempt_unique unique (delivery_id, round, attempt_no)
);

create index delivery_attempt_delivery_idx on delivery_attempt (delivery_id, round, attempt_no);
