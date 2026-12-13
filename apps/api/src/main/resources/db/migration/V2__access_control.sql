-- Authentication is external. No default users, credentials or implicit grants.
CREATE TABLE eacy.access_identity (
    actor_id uuid PRIMARY KEY,
    issuer text NOT NULL CHECK (btrim(issuer) <> ''),
    subject text NOT NULL CHECK (btrim(subject) <> ''),
    enabled boolean NOT NULL DEFAULT true,
    UNIQUE (issuer, subject)
);

CREATE TABLE eacy.access_grant (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_id uuid NOT NULL REFERENCES eacy.access_identity (actor_id),
    institution_id uuid NOT NULL,
    department_id uuid NOT NULL,
    project_id uuid,
    action text NOT NULL CHECK (action IN ('RUN_CREATE', 'RUN_READ', 'RUN_CANCEL')),
    granted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_at timestamptz
);

-- Retain revoked grants. A null project only covers pre-project operations.
CREATE UNIQUE INDEX access_grant_active
    ON eacy.access_grant (actor_id, institution_id, department_id, project_id, action)
    NULLS NOT DISTINCT WHERE revoked_at IS NULL;
