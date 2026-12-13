package com.eacy.api.runs;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.eacy.api.runs.RunStatus.*;

/** Internal, server-authorized execution only. Never bind a plan, grant or scope from a request. */
@Service
@Transactional
public class StepQueue {
    public record Tool(String name, int version) {
        public Tool {
            if (name == null || !name.matches("[a-z][a-z0-9_.-]{0,63}") || version < 1) {
                throw new IllegalArgumentException("Invalid tool");
            }
        }
    }

    public record Step(Tool tool, UUID inputRef, String digest) {
        public Step {
            Objects.requireNonNull(tool);
            Objects.requireNonNull(inputRef);
            if (digest == null || !digest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid step digest");
            }
        }
    }

    public record Work(UUID runId, UUID stepId, int attempt, Step step) {}
    public record Progress(UUID stepId, int attempt, UUID resultRef, String failureCode) {}
    record Lease(Work work, UUID binding, UUID token, int heartbeatMillis) {
        @Override public String toString() { return "Lease[redacted]"; }
    }
    static final class LostLease extends RuntimeException {}
    enum Failure { HANDLER_ERROR, TIMEOUT }

    private final JdbcClient jdbc;
    private final RunStore runs;
    private final int leaseSeconds;

    public StepQueue(JdbcClient jdbc, RunStore runs, @Value("${eacy.worker.lease-seconds:30}") int leaseSeconds) {
        if (leaseSeconds < 3 || leaseSeconds > 300) throw new IllegalArgumentException("Invalid lease duration");
        this.jdbc = jdbc;
        this.runs = runs;
        this.leaseSeconds = leaseSeconds;
    }

    /** Only new queued runs opt in. Replays never replace a step, its grant or its result. */
    public void enqueue(RunScope scope, UUID id, List<Step> plan) {
        var steps = List.copyOf(plan);
        if (steps.isEmpty() || steps.size() > 1000) throw new IllegalArgumentException("Invalid plan size");
        var current = runs.lock(scope, id);
        var grant = authorize(scope, "RUN_CREATE");
        var existing = jdbc.sql("""
                select tool, schema_version, input_ref, input_digest, owner_grant from eacy.run_step
                where run_id = ? order by position
                """).param(id).query((rs, row) -> {
            if (!grant.equals(rs.getObject("owner_grant", UUID.class))) throw new RunStore.Conflict();
            return new Step(new Tool(rs.getString("tool"), rs.getInt("schema_version")),
                    rs.getObject("input_ref", UUID.class), rs.getString("input_digest"));
        }).list();
        if (!existing.isEmpty()) {
            if (!steps.equals(existing)) throw new RunStore.Conflict();
            return;
        }
        if (current.status() != QUEUED) throw new RunStore.Conflict();
        int position = 0;
        for (var step : steps) {
            position++;
            jdbc.sql("""
                    insert into eacy.run_step
                        (run_id, position, owner_grant, tool, schema_version, input_ref, input_digest, available_at)
                    values (?, ?, ?, ?, ?, ?, ?, case when ? then clock_timestamp() end)
                    """).params(id, position, grant, step.tool().name(), step.tool().version(),
                    step.inputRef(), step.digest(), position == 1).update();
        }
    }

    public List<Progress> progress(RunScope scope, UUID id) {
        authorize(scope, "RUN_READ");
        runs.snapshot(scope, id);
        return jdbc.sql("""
                select step_id, attempt, result_ref, failure_code from eacy.run_step
                where run_id = ? order by position
                """).param(id).query((rs, row) -> new Progress(rs.getObject("step_id", UUID.class),
                rs.getInt("attempt"), rs.getObject("result_ref", UUID.class), rs.getString("failure_code"))).list();
    }

    public RunStore.Snapshot cancel(RunScope scope, UUID id, long version) {
        var current = runs.lock(scope, id);
        authorize(scope, "RUN_CANCEL");
        if (current.version() != version || jdbc.sql("""
                update eacy.run_step set available_at = null, worker_grant = null, lease_token = null
                where run_id = ? and available_at is not null
                """).param(id).update() != 1) throw new RunStore.Conflict();
        return runs.advanceLocked(current, CANCELLED);
    }

    private UUID authorize(RunScope scope, String action) {
        return jdbc.sql("""
                select g.id from eacy.access_grant g join eacy.access_identity i using (actor_id)
                where g.actor_id = :actor and g.institution_id = :institution and g.department_id = :department
                  and g.project_id is not distinct from :project and g.action = :action
                  and g.revoked_at is null and i.enabled for share of g, i
                """).param("actor", scope.actorId()).param("institution", scope.institutionId())
                .param("department", scope.departmentId()).param("project", scope.projectId())
                .param("action", action).query(UUID.class).optional()
                .orElseThrow(() -> new AccessDeniedException("Access denied"));
    }

    // All changes take the run lock first. The binding is supplied by the trusted host.
    // Pin both grant IDs: a replacement grant cannot revive an old plan or lease.
    private static final String ELIGIBLE = """
            from eacy.run_step s join eacy.task_run r on r.id = s.run_id
            join eacy.access_identity i on i.actor_id = r.actor_id and i.enabled
            join eacy.access_grant g on g.id = s.owner_grant and g.actor_id = r.actor_id
                and g.institution_id = r.institution_id and g.department_id = r.department_id
                and g.project_id is not distinct from r.project_id
                and g.action = 'RUN_CREATE' and g.revoked_at is null
            join eacy.worker_grant w on w.id = :binding and w.revoked_at is null
                and w.institution_id = r.institution_id and w.department_id = r.department_id
                and w.project_id is not distinct from r.project_id
                and w.tool = s.tool and w.schema_version = s.schema_version
            where s.tool = :tool and s.schema_version = :version
            """;

    private JdbcClient.StatementSpec eligible(String select, UUID binding, Tool tool, String condition) {
        return jdbc.sql(select + " " + ELIGIBLE + condition).param("binding", binding)
                .param("tool", tool.name()).param("version", tool.version());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    Optional<Lease> claim(UUID binding, Tool tool) {
        var candidate = eligible("select r.id", binding, tool, """
                and s.available_at <= clock_timestamp()
                order by s.available_at, r.id limit 1 for update of r skip locked
                """).query(UUID.class).optional();
        if (candidate.isEmpty()) return Optional.empty();
        UUID id = candidate.get();
        // Re-read after locking. A concurrent transaction may have finished after the scan began.
        var ready = eligible("select s.*", binding, tool, """
                and s.run_id = :run and s.available_at <= clock_timestamp() for update of s for share of i, g, w
                """).param("run", id).query((rs, row) -> new Work(id, rs.getObject("step_id", UUID.class),
                rs.getInt("attempt") + 1, new Step(tool, rs.getObject("input_ref", UUID.class),
                rs.getString("input_digest")))).optional();
        if (ready.isEmpty()) return Optional.empty();
        var work = ready.get();
        var current = runs.currentLocked(id);
        if (work.attempt() > 3) {
            jdbc.sql("""
                    update eacy.run_step set available_at = null, lease_token = null, worker_grant = null,
                        failure_code = 'ATTEMPTS_EXHAUSTED' where step_id = ?
                    """).param(work.stepId()).update();
            runs.advanceLocked(current, FAILED);
            return Optional.empty();
        }
        if (current.status() != RUNNING) runs.advanceLocked(current, RUNNING);
        var token = UUID.randomUUID();
        jdbc.sql("""
                update eacy.run_step set worker_grant = ?, lease_token = ?, attempt = ?,
                    available_at = clock_timestamp() + make_interval(secs => ?)
                where step_id = ?
                """).params(binding, token, work.attempt(), leaseSeconds, work.stepId()).update();
        return Optional.of(new Lease(work, binding, token, leaseSeconds * 1000 / 3));
    }

    // The UPDATE predicate can be evaluated before waiting on an unchanged row.
    // Lock the step first, then check clock_timestamp() in the subsequent write.
    private void lockLease(Lease lease) {
        var work = lease.work();
        jdbc.sql("select id from eacy.task_run where id = ? for update").param(work.runId())
                .query(UUID.class).optional().orElseThrow(LostLease::new);
        eligible("select s.step_id", lease.binding(), work.step().tool(), """
                and s.run_id = :run and s.step_id = :step and s.lease_token = :token
                and s.worker_grant = w.id and s.attempt = :attempt for update of s for share of i, g, w
                """).param("run", work.runId()).param("step", work.stepId()).param("token", lease.token())
                .param("attempt", work.attempt()).query(UUID.class).optional().orElseThrow(LostLease::new);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    void renew(Lease lease) {
        lockLease(lease);
        if (jdbc.sql("""
                update eacy.run_step set available_at = clock_timestamp() + make_interval(secs => ?)
                where step_id = ? and lease_token = ? and available_at > clock_timestamp()
                """).params(leaseSeconds, lease.work().stepId(), lease.token()).update() != 1) throw new LostLease();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    RunStore.Snapshot complete(Lease lease, UUID result) {
        return finish(lease, Objects.requireNonNull(result), null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    RunStore.Snapshot fail(Lease lease, Failure failure) {
        return finish(lease, null, failure.name());
    }

    private RunStore.Snapshot finish(Lease lease, UUID result, String failure) {
        lockLease(lease);
        UUID id = lease.work().runId();
        var current = runs.currentLocked(id);
        if (current.status() != RUNNING) throw new LostLease();
        int position = jdbc.sql("""
                update eacy.run_step set result_ref = :result, failure_code = :failure,
                    worker_grant = null, lease_token = null, available_at = null
                where step_id = :step and lease_token = :token and available_at > clock_timestamp()
                returning position
                """).param("result", result).param("failure", failure).param("step", lease.work().stepId())
                .param("token", lease.token()).query(Integer.class).optional().orElseThrow(LostLease::new);
        if (failure != null) return runs.advanceLocked(current, FAILED);
        int next = jdbc.sql("""
                update eacy.run_step set available_at = clock_timestamp()
                where run_id = ? and position = ?
                """).params(id, position + 1).update();
        return runs.advanceLocked(current, next == 1 ? WAITING_JOB : SUCCEEDED);
    }
}
