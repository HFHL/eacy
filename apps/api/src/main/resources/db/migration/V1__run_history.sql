-- A null project means a task created before a project exists, never a wildcard.
CREATE TABLE eacy.task_run (
    id uuid PRIMARY KEY,
    institution_id uuid NOT NULL,
    department_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    project_id uuid,
    request_key uuid NOT NULL,
    input_digest text NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT task_request UNIQUE NULLS NOT DISTINCT
        (institution_id, department_id, actor_id, project_id, request_key)
);

-- The highest version is the snapshot. There is no second mutable status to reconcile.
CREATE TABLE eacy.task_event (
    run_id uuid NOT NULL REFERENCES eacy.task_run (id),
    version bigint NOT NULL CHECK (version >= 1),
    status text NOT NULL CHECK (status IN
        ('QUEUED', 'RUNNING', 'WAITING_USER', 'WAITING_JOB', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id, version),
    CHECK ((version = 1) = (status = 'QUEUED'))
);
