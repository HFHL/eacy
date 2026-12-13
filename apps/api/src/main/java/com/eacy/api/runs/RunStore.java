package com.eacy.api.runs;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Internal persistence boundary. No prompts, credentials or clinical payloads. */
@Service
@Transactional
public class RunStore {
    public record Snapshot(UUID id, long version, RunStatus status, Instant recordedAt) {}

    public static final class NotFound extends RuntimeException {}
    public static final class Conflict extends RuntimeException {}

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final RowMapper<Snapshot> EVENT = (rs, row) -> new Snapshot(
            rs.getObject("run_id", UUID.class), rs.getLong("version"),
            RunStatus.valueOf(rs.getString("status")), rs.getTimestamp("recorded_at").toInstant());

    private static final String SCOPE = """
            institution_id = :institution and department_id = :department
            and actor_id = :actor and project_id is not distinct from :project
            """;

    private final JdbcClient jdbc;

    public RunStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Replays return the original creation event even when the task has since advanced. */
    public Snapshot create(RunScope scope, UUID key, String inputDigest) {
        if (key == null) {
            throw new IllegalArgumentException("Missing idempotency key");
        }
        if (inputDigest == null || !SHA256.matcher(inputDigest).matches()) {
            throw new IllegalArgumentException("Expected a SHA-256 digest in lowercase hex");
        }
        UUID id = UUID.randomUUID();
        int inserted = scoped(scope, """
                insert into eacy.task_run
                    (id, institution_id, department_id, actor_id, project_id, request_key, input_digest)
                values (:id, :institution, :department, :actor, :project, :key, :digest)
                on conflict on constraint task_request do nothing
                """).param("id", id).param("key", key).param("digest", inputDigest).update();
        if (inserted == 1) {
            return append(id, 1, RunStatus.QUEUED);
        }

        // Under PostgreSQL READ COMMITTED this subsequent statement sees the winning transaction.
        return scoped(scope, """
                select e.* from eacy.task_run r join eacy.task_event e on r.id = e.run_id
                where e.version = 1 and request_key = :key and input_digest = :digest and
                """ + SCOPE).param("key", key).param("digest", inputDigest)
                .query(EVENT).optional().orElseThrow(Conflict::new);
    }

    @Transactional(readOnly = true)
    public Snapshot snapshot(RunScope scope, UUID id) {
        return scoped(scope, """
                select e.* from eacy.task_run r join eacy.task_event e on r.id = e.run_id
                where r.id = :id and
                """ + SCOPE + " order by e.version desc limit 1")
                .param("id", id).query(EVENT).optional().orElseThrow(NotFound::new);
    }

    /** Up to 100 committed events, exclusive of the supplied cursor. */
    @Transactional(readOnly = true)
    public List<Snapshot> eventsAfter(RunScope scope, UUID id, long version) {
        if (version < 0) {
            throw new IllegalArgumentException("Negative event cursor");
        }
        snapshot(scope, id);
        return scoped(scope, """
                select e.* from eacy.task_run r join eacy.task_event e on r.id = e.run_id
                where r.id = :id and e.version > :cursor and
                """ + SCOPE + " order by e.version limit 100")
                .param("id", id).param("cursor", version).query(EVENT).list();
    }

    public Snapshot advance(RunScope scope, UUID id, long expectedVersion, RunStatus next) {
        Snapshot current = lock(scope, id);
        if (current.version() != expectedVersion || jdbc.sql("""
                select exists(select 1 from eacy.run_step where run_id = ?)
                """).param(id).query(Boolean.class).single()) {
            throw new Conflict();
        }
        return advanceLocked(current, next);
    }

    // Serialize legacy transitions with plan attachment and execution. Read the event in a
    // separate statement after the lock, so READ COMMITTED sees the preceding writer.
    Snapshot lock(RunScope scope, UUID id) {
        // An outer transaction can override the Spring default. A fixed snapshot would hide a
        // plan or cancellation committed before this lock was acquired on the unchanged run row.
        if (!"read committed".equals(jdbc.sql("show transaction_isolation").query(String.class).single())) {
            throw new IllegalTransactionStateException("Run transitions require READ COMMITTED");
        }
        scoped(scope, "select id from eacy.task_run where id = :id and " + SCOPE + " for update")
                .param("id", id).query(UUID.class).optional().orElseThrow(NotFound::new);
        return currentLocked(id);
    }

    Snapshot currentLocked(UUID id) {
        return jdbc.sql("select * from eacy.task_event where run_id = ? order by version desc limit 1")
                .param(id).query(EVENT).single();
    }

    Snapshot advanceLocked(Snapshot current, RunStatus next) {
        if (!current.status().allows(next)) throw new Conflict();
        return append(current.id(), current.version() + 1, next);
    }

    private Snapshot append(UUID id, long version, RunStatus status) {
        return jdbc.sql("""
                insert into eacy.task_event (run_id, version, status) values (?, ?, ?)
                on conflict (run_id, version) do nothing returning *
                """).param(id).param(version).param(status.name())
                .query(EVENT).optional().orElseThrow(Conflict::new);
    }

    private JdbcClient.StatementSpec scoped(RunScope scope, String sql) {
        return jdbc.sql(sql).param("institution", scope.institutionId())
                .param("department", scope.departmentId()).param("actor", scope.actorId())
                .param("project", scope.projectId());
    }
}
