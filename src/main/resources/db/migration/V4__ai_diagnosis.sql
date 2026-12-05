-- AI diagnosis. Additive, like V2 and V3: nothing here touches a table the running relays use.
--
-- The split between `diagnosis_run`, `diagnosis_finding` and `diagnosis_evidence` is the whole
-- point of this phase: the numbers the report is made of are computed by the server and stored in
-- `facts`, and each sentence the model wrote has to point at one of those rows. A finding whose
-- evidence does not resolve is not a finding, so it never gets written.

create table diagnosis_run (
    id             uuid primary key,
    workspace_id   uuid not null references workspace (id),
    event_id       uuid not null references accepted_event (id) on delete cascade,
    -- QUEUED, RUNNING, SUCCEEDED, DEGRADED, FAILED. DEGRADED means "the facts are here, the
    -- narrative is not" - the caller still gets something usable.
    status         text not null,
    requested_by   text not null,
    model_id       text not null,
    prompt_version text not null,
    -- Server-computed facts, written before the model is called and kept whatever happens next.
    -- This is what makes a failed run still worth showing.
    facts          jsonb,
    tool_calls     integer not null default 0,
    tokens_in      integer not null default 0,
    tokens_out     integer not null default 0,
    cost_micros    bigint not null default 0,
    error_class    text,
    error_detail   text,
    requested_at   timestamptz not null default now(),
    started_at     timestamptz,
    finished_at    timestamptz,
    -- Bumped on every claim, so a run whose worker died mid-flight is visible rather than stuck.
    attempts       integer not null default 0
);

create index diagnosis_run_event_idx on diagnosis_run (event_id, requested_at desc);
create index diagnosis_run_workspace_idx on diagnosis_run (workspace_id, requested_at desc);
create index diagnosis_run_queue_idx on diagnosis_run (requested_at) where status = 'QUEUED';

create table diagnosis_finding (
    id      uuid primary key,
    run_id  uuid not null references diagnosis_run (id) on delete cascade,
    ordinal integer not null,
    -- FACT, INFERENCE, RECOMMENDATION. The distinction is contractual: the UI renders them
    -- differently and a reader is entitled to know which sentences are observations.
    kind    text not null,
    text    text not null,
    constraint diagnosis_finding_ordinal unique (run_id, ordinal)
);

create table diagnosis_evidence (
    id         uuid primary key,
    run_id     uuid not null references diagnosis_run (id) on delete cascade,
    finding_id uuid not null references diagnosis_finding (id) on delete cascade,
    -- EVENT, ROUTING_RUN, DECISION, DELIVERY, ATTEMPT, METRIC.
    kind       text not null,
    -- The id of the row being cited, or a metric key for METRIC. Free text on purpose: it is
    -- resolved against the stored facts, not by a foreign key, because a METRIC has no row.
    ref        text not null,
    label      text,
    constraint diagnosis_evidence_unique unique (finding_id, kind, ref)
);

create index diagnosis_evidence_run_idx on diagnosis_evidence (run_id);

create table diagnosis_tool_call (
    id          uuid primary key,
    run_id      uuid not null references diagnosis_run (id) on delete cascade,
    ordinal     integer not null,
    tool        text not null,
    -- A digest, not the arguments: arguments can carry resource ids that belong to the caller's
    -- workspace, and a log of them is a second copy of the data with none of the access checks.
    args_digest text not null,
    -- OK, ERROR, DENIED, BUDGET. DENIED is an audit record: a model asked for a tool it may not
    -- have and the request was refused, not silently ignored.
    status      text not null,
    rows        integer,
    duration_ms integer,
    error_class text,
    constraint diagnosis_tool_call_ordinal unique (run_id, ordinal)
);
