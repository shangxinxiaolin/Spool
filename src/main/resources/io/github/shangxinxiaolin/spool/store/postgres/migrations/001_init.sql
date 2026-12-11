-- schema_migrations records applied schema versions. Migrations only move forward.
CREATE TABLE schema_migrations (
    version     INTEGER PRIMARY KEY,
    name        TEXT    NOT NULL,
    applied_at  BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT)
);

-- runs holds the current state, scheduling info and lease of each agent run. Identifiers are text,
-- as in SQLite: callers may name a run themselves, and the two backends read the same row.
CREATE TABLE runs (
    run_id                 TEXT    PRIMARY KEY,
    namespace              TEXT    NOT NULL DEFAULT 'default',
    agent_type             TEXT    NOT NULL,
    agent_version          TEXT    NOT NULL,
    status                 TEXT    NOT NULL,
    queue_name             TEXT    NOT NULL DEFAULT 'default',
    session_id             TEXT,
    parent_run_id          TEXT    REFERENCES runs (run_id),
    root_run_id            TEXT    REFERENCES runs (run_id),
    continued_from_run_id  TEXT    REFERENCES runs (run_id),
    input                  JSON,
    output                 JSON,
    error                  JSON,
    idempotency_key        TEXT,
    priority               INTEGER NOT NULL DEFAULT 0,
    attempt                INTEGER NOT NULL DEFAULT 0,
    owner_id               TEXT,
    owner_epoch            BIGINT  NOT NULL DEFAULT 0,
    lease_until            BIGINT,
    heartbeat_at           BIGINT,
    wakeup_at              BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    deadline_at            BIGINT,
    cancel_requested       BOOLEAN NOT NULL DEFAULT FALSE,
    metadata               JSON    NOT NULL DEFAULT '{}',
    created_at             BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    updated_at             BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    finished_at            BIGINT,
    CHECK (status IN ('PENDING', 'RUNNING', 'SUSPENDED', 'COMPLETED', 'FAILED', 'CANCELLED', 'CONTINUED'))
);

-- events is the append-only journal, one sequence per run. JSON columns are json, not jsonb: the
-- runtime reads a step's output back as it was written, and jsonb would reorder keys, drop
-- whitespace and rewrite numbers. json still rejects what is not valid JSON.
CREATE TABLE events (
    run_id        TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    seq           BIGINT  NOT NULL CHECK (seq >= 1),
    type          TEXT    NOT NULL,
    step_seq      INTEGER,
    payload       JSON    NOT NULL,
    writer_epoch  BIGINT  NOT NULL,
    created_at    BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    PRIMARY KEY (run_id, seq)
);

-- step_results is the projection rebuilt by folding events.
CREATE TABLE step_results (
    run_id           TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    step_seq         INTEGER NOT NULL,
    kind             TEXT    NOT NULL,
    name             TEXT    NOT NULL,
    fingerprint      TEXT    NOT NULL,
    state            TEXT    NOT NULL,
    attempt          INTEGER NOT NULL DEFAULT 1,
    idempotency_key  TEXT    NOT NULL,
    input            JSON,
    output           JSON,
    error            JSON,
    wait_kind        TEXT,
    waiter_id        TEXT,
    started_at       BIGINT,
    finished_at      BIGINT,
    PRIMARY KEY (run_id, step_seq),
    CHECK (state IN ('scheduled', 'waiting', 'succeeded', 'failed'))
);

-- signals is the inbox. consumed_step_seq stays NULL until a step consumes the signal.
CREATE TABLE signals (
    run_id              TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    signal_id           TEXT    NOT NULL,
    name                TEXT    NOT NULL,
    payload             JSON    NOT NULL,
    consumed_step_seq   INTEGER,
    created_at          BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    PRIMARY KEY (run_id, signal_id)
);

-- timers wakes a run for sleep, signal timeout, approval deadline or retry backoff.
CREATE TABLE timers (
    run_id      TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    timer_id    TEXT    NOT NULL,
    step_seq    INTEGER NOT NULL,
    kind        TEXT    NOT NULL,
    fire_at     BIGINT  NOT NULL,
    state       TEXT    NOT NULL DEFAULT 'pending',
    created_at  BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    fired_at    BIGINT,
    PRIMARY KEY (run_id, timer_id),
    CHECK (kind IN ('sleep', 'wait_timeout', 'approval_deadline', 'retry')),
    CHECK (state IN ('pending', 'fired', 'cancelled'))
);

-- approvals stores the request and the immutable decision.
CREATE TABLE approvals (
    run_id       TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    approval_id  TEXT    NOT NULL,
    step_seq     INTEGER NOT NULL,
    request      JSON    NOT NULL,
    deadline_at  BIGINT,
    state        TEXT    NOT NULL DEFAULT 'pending',
    actor        TEXT,
    reason       TEXT,
    decided_at   BIGINT,
    created_at   BIGINT  NOT NULL DEFAULT (TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT),
    PRIMARY KEY (run_id, approval_id),
    CHECK (state IN ('pending', 'approved', 'rejected', 'expired', 'cancelled'))
);

CREATE INDEX runs_claim_idx
    ON runs (queue_name, priority DESC, created_at ASC)
    WHERE status = 'PENDING';

CREATE INDEX runs_lease_idx
    ON runs (lease_until)
    WHERE status = 'RUNNING';

CREATE INDEX runs_deadline_idx
    ON runs (deadline_at)
    WHERE deadline_at IS NOT NULL
      AND status IN ('PENDING', 'RUNNING', 'SUSPENDED');

CREATE INDEX runs_parent_idx
    ON runs (parent_run_id)
    WHERE parent_run_id IS NOT NULL;

CREATE INDEX runs_continued_idx
    ON runs (continued_from_run_id)
    WHERE continued_from_run_id IS NOT NULL;

CREATE UNIQUE INDEX runs_idempotency_idx
    ON runs (namespace, agent_type, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX signals_unconsumed_idx
    ON signals (run_id, name)
    WHERE consumed_step_seq IS NULL;

CREATE INDEX timers_due_idx
    ON timers (fire_at)
    WHERE state = 'pending';

CREATE INDEX approvals_pending_idx
    ON approvals (state, deadline_at)
    WHERE state = 'pending';
