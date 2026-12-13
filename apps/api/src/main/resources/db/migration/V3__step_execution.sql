-- A server-issued binding identifies one worker in one scope for one tool version.
-- Re-authorizing a worker requires a new id. No implicit workers or plans.
CREATE TABLE eacy.worker_grant (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    institution_id uuid NOT NULL,
    department_id uuid NOT NULL,
    project_id uuid,
    tool text NOT NULL CHECK (tool ~ '^[a-z][a-z0-9_.-]{0,63}$'),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    revoked_at timestamptz
);

CREATE TABLE eacy.run_step (
    run_id uuid NOT NULL REFERENCES eacy.task_run (id),
    position integer NOT NULL CHECK (position > 0),
    step_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    owner_grant uuid NOT NULL REFERENCES eacy.access_grant (id),
    tool text NOT NULL CHECK (tool ~ '^[a-z][a-z0-9_.-]{0,63}$'),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    input_ref uuid NOT NULL,
    input_digest text NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt BETWEEN 0 AND 3),
    -- Unset for later or closed steps. While leased this is the lease expiry.
    available_at timestamptz,
    worker_grant uuid REFERENCES eacy.worker_grant (id),
    lease_token uuid,
    result_ref uuid,
    failure_code text CHECK (failure_code IN ('HANDLER_ERROR', 'TIMEOUT', 'ATTEMPTS_EXHAUSTED')),
    PRIMARY KEY (run_id, position),
    CHECK ((worker_grant IS NULL) = (lease_token IS NULL)),
    CHECK (lease_token IS NULL OR (available_at IS NOT NULL AND attempt > 0)),
    CHECK (num_nonnulls(result_ref, failure_code) <= 1),
    CHECK (available_at IS NULL OR (result_ref IS NULL AND failure_code IS NULL))
);

CREATE UNIQUE INDEX one_active_step ON eacy.run_step (run_id) WHERE available_at IS NOT NULL;
CREATE INDEX ready_steps ON eacy.run_step (tool, schema_version, available_at, run_id)
    WHERE available_at IS NOT NULL;
