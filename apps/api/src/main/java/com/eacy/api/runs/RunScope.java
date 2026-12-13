package com.eacy.api.runs;

import java.util.Objects;
import java.util.UUID;

/**
 * Supplied by the trusted caller after authorization, never bound from a request body.
 * A null projectId is an exact scope for pre-project work.
 */
public record RunScope(UUID institutionId, UUID departmentId, UUID actorId, UUID projectId) {
    public RunScope {
        Objects.requireNonNull(institutionId);
        Objects.requireNonNull(departmentId);
        Objects.requireNonNull(actorId);
    }
}
