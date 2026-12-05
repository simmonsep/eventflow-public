-- Manual retry audit.
--
-- Additive on purpose: V2 is already applied in the development database, and a migration that
-- rewrites an existing table would take a lock the running relay cannot see. This phase's rule is
-- that every migration after V1 only adds.

create table delivery_retry (
    id           uuid primary key,
    delivery_id  uuid not null references delivery (id) on delete cascade,
    -- The round the retry opened. delivery.attempt_round holds the current one, so the pair
    -- (delivery_id, round) says exactly which reopen this row authorised.
    round        integer not null,
    operator     text not null,
    reason       text,
    requested_at timestamptz not null default now(),
    constraint delivery_retry_unique unique (delivery_id, round)
);

create index delivery_retry_delivery_idx on delivery_retry (delivery_id, requested_at desc);
