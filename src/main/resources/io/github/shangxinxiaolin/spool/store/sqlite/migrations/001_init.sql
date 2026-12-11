PRAGMA foreign_keys = ON;

-- schema_migrations records applied schema versions. Migrations only move forward.
CREATE TABLE schema_migrations (
    version     INTEGER PRIMARY KEY,
    name        TEXT    NOT NULL,
    applied_at  INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER))
);

-- runs holds the current state, scheduling info and lease of each agent run.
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
    input                  TEXT,
    output                 TEXT,
    error                  TEXT,
    idempotency_key        TEXT,
    priority               INTEGER NOT NULL DEFAULT 0,
    attempt                INTEGER NOT NULL DEFAULT 0,
    owner_id               TEXT,
    owner_epoch            INTEGER NOT NULL DEFAULT 0,
    lease_until            INTEGER,
    heartbeat_at           INTEGER,
    wakeup_at              INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    deadline_at            INTEGER,
    cancel_requested       INTEGER NOT NULL DEFAULT 0 CHECK (cancel_requested IN (0, 1)),
    metadata               TEXT    NOT NULL DEFAULT '{}',
    created_at             INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    updated_at             INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    finished_at            INTEGER,
    CHECK (status IN ('PENDING', 'RUNNING', 'SUSPENDED', 'COMPLETED', 'FAILED', 'CANCELLED', 'CONTINUED')),
    CHECK (input IS NULL OR json_valid(input)),
    CHECK (output IS NULL OR json_valid(output)),
    CHECK (error IS NULL OR json_valid(error)),
    CHECK (json_valid(metadata))
);

-- events is the append-only journal, one sequence per run.
CREATE TABLE events (
    run_id        TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    seq           INTEGER NOT NULL CHECK (seq >= 1),
    type          TEXT    NOT NULL,
    step_seq      INTEGER,
    payload       TEXT    NOT NULL CHECK (json_valid(payload)),
    writer_epoch  INTEGER NOT NULL,
    created_at    INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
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
    input            TEXT,
    output           TEXT,
    error            TEXT,
    wait_kind        TEXT,
    waiter_id        TEXT,
    started_at       INTEGER,
    finished_at      INTEGER,
    PRIMARY KEY (run_id, step_seq),
    CHECK (state IN ('scheduled', 'waiting', 'succeeded', 'failed')),
    CHECK (input IS NULL OR json_valid(input)),
    CHECK (output IS NULL OR json_valid(output)),
    CHECK (error IS NULL OR json_valid(error))
);

-- signals is the inbox. consumed_step_seq stays NULL until a step consumes the signal.
CREATE TABLE signals (
    run_id              TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    signal_id           TEXT    NOT NULL,
    name                TEXT    NOT NULL,
    payload             TEXT    NOT NULL CHECK (json_valid(payload)),
    consumed_step_seq   INTEGER,
    created_at          INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    PRIMARY KEY (run_id, signal_id)
);

-- timers wakes a run for sleep, signal timeout, approval deadline or retry backoff.
CREATE TABLE timers (
    run_id      TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    timer_id    TEXT    NOT NULL,
    step_seq    INTEGER NOT NULL,
    kind        TEXT    NOT NULL,
    fire_at     INTEGER NOT NULL,
    state       TEXT    NOT NULL DEFAULT 'pending',
    created_at  INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    fired_at    INTEGER,
    PRIMARY KEY (run_id, timer_id),
    CHECK (kind IN ('sleep', 'wait_timeout', 'approval_deadline', 'retry')),
    CHECK (state IN ('pending', 'fired', 'cancelled'))
);

-- approvals stores the request and the immutable decision.
CREATE TABLE approvals (
    run_id       TEXT    NOT NULL REFERENCES runs (run_id) ON DELETE CASCADE,
    approval_id  TEXT    NOT NULL,
    step_seq     INTEGER NOT NULL,
    request      TEXT    NOT NULL CHECK (json_valid(request)),
    deadline_at  INTEGER,
    state        TEXT    NOT NULL DEFAULT 'pending',
    actor        TEXT,
    reason       TEXT,
    decided_at   INTEGER,
    created_at   INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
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
