package com.eacy.api.runs;

import com.eacy.api.TestDatabase;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static com.eacy.api.runs.RunStatus.*;
import static com.eacy.api.runs.StepQueue.*;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StepQueueTest {
    private static final Tool TOOL = new Tool("test.copy", 1);
    private static final String DIGEST = "b1".repeat(32);
    private EmbeddedPostgres db;
    private ConfigurableApplicationContext app;
    private RunStore runs;
    private StepQueue queue;
    private JdbcTemplate sql;
    private RunScope scope;
    private UUID id;
    private UUID worker;
    private Step first;
    private Step second;

    @BeforeAll
    void start() throws Exception {
        db = TestDatabase.start();
        app = open("postgres");
        runs = app.getBean(RunStore.class);
        queue = app.getBean(StepQueue.class);
        sql = app.getBean(JdbcTemplate.class);
    }

    private ConfigurableApplicationContext open(String name) {
        return TestDatabase.application(TestDatabase.url(db, name), WebApplicationType.NONE);
    }

    @AfterAll
    void close() throws Exception {
        if (app != null) app.close();
        if (db != null) db.close();
    }

    @BeforeEach
    void seed() {
        scope = new RunScope(randomUUID(), randomUUID(), randomUUID(), null);
        sql.update("insert into eacy.access_identity (actor_id, issuer, subject) values (?, 'test', ?)",
                scope.actorId(), scope.actorId().toString());
        for (var action : List.of("RUN_CREATE", "RUN_READ", "RUN_CANCEL")) grant(action);
        worker = registerWorker(sql, scope);
        id = runs.create(scope, randomUUID(), DIGEST).id();
        first = new Step(TOOL, randomUUID(), DIGEST);
        second = new Step(TOOL, randomUUID(), "a2".repeat(32));
    }

    private void grant(String action) {
        sql.update("""
                insert into eacy.access_grant (actor_id, institution_id, department_id, project_id, action)
                values (?, ?, ?, ?, ?)
                """, scope.actorId(), scope.institutionId(), scope.departmentId(), scope.projectId(), action);
    }

    private UUID registerWorker(JdbcTemplate jdbc, RunScope owner) {
        UUID binding = randomUUID();
        jdbc.update("""
                insert into eacy.worker_grant (id, institution_id, department_id, project_id, tool, schema_version)
                values (?, ?, ?, ?, ?, ?)
                """, binding, owner.institutionId(), owner.departmentId(), owner.projectId(), TOOL.name(), TOOL.version());
        return binding;
    }

    private Lease claim() {
        return queue.claim(worker, TOOL).orElseThrow();
    }

    private void expire() {
        assertThat(sql.update("""
                update eacy.run_step set available_at = clock_timestamp() - interval '1 second'
                where run_id = ? and lease_token is not null
                """, id)).isOne();
    }

    private <T> List<T> race(Supplier<T> left, Supplier<T> right) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { barrier.await(10, SECONDS); return left.get(); });
            var b = pool.submit(() -> { barrier.await(10, SECONDS); return right.get(); });
            return List.of(a.get(15, SECONDS), b.get(15, SECONDS));
        }
    }

    @Test
    void registeredPlanIsFrozenAndLegacyTransitionsCannotBypassTheLease() {
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        var plan = List.of(first, second);
        queue.enqueue(scope, id, plan);
        queue.enqueue(scope, id, plan);
        for (var changed : List.of(List.of(second, first), List.of(first),
                List.of(first, new Step(new Tool(TOOL.name(), 2), second.inputRef(), second.digest())),
                List.of(first, new Step(TOOL, second.inputRef(), DIGEST)))) {
            assertThatThrownBy(() -> queue.enqueue(scope, id, changed)).isInstanceOf(RunStore.Conflict.class);
        }
        assertThatThrownBy(() -> runs.advance(scope, id, 1, RUNNING)).isInstanceOf(RunStore.Conflict.class);
        var lease = claim();
        assertThat(lease.work().step()).isEqualTo(first);
        assertThatThrownBy(() -> runs.advance(scope, id, 2, SUCCEEDED)).isInstanceOf(RunStore.Conflict.class);
        var ref = randomUUID();
        assertThat(queue.complete(lease, ref).status()).isEqualTo(WAITING_JOB);
        queue.enqueue(scope, id, plan);
        var next = claim();
        assertThat(next.work().step()).isEqualTo(second);
        var finalRef = randomUUID();
        assertThat(queue.complete(next, finalRef).status()).isEqualTo(SUCCEEDED);
        assertThat(queue.progress(scope, id)).extracting(Progress::resultRef).containsExactly(ref, finalRef);
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(runs.eventsAfter(scope, id, 0)).extracting(RunStore.Snapshot::status)
                .containsExactly(QUEUED, RUNNING, WAITING_JOB, RUNNING, SUCCEEDED);
    }

    @Test
    void concurrentClaimsHaveOneWinnerAndAnExpiredAttemptCannotWrite() throws Exception {
        queue.enqueue(scope, id, List.of(first));
        var other = registerWorker(sql, scope);
        var results = race(() -> queue.claim(worker, TOOL), () -> queue.claim(other, TOOL));
        assertThat(results).filteredOn(java.util.Optional::isPresent).hasSize(1);
        var lease = results.stream().flatMap(java.util.Optional::stream).findFirst().orElseThrow();
        queue.renew(lease);
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        expire();
        assertThatThrownBy(() -> queue.renew(lease)).isInstanceOf(LostLease.class);
        assertThatThrownBy(() -> queue.complete(lease, randomUUID())).isInstanceOf(LostLease.class);
        var takeover = claim();
        assertThat(takeover.work().stepId()).isEqualTo(lease.work().stepId());
        assertThat(takeover.work().attempt()).isEqualTo(2);
        assertThatThrownBy(() -> queue.complete(lease, randomUUID())).isInstanceOf(LostLease.class);
        var result = randomUUID();
        queue.complete(takeover, result);
        assertThatThrownBy(() -> queue.complete(takeover, randomUUID())).isInstanceOf(LostLease.class);
        assertThat(queue.progress(scope, id)).extracting(Progress::resultRef).containsExactly(result);
    }

    @Test
    void cancellationInvalidatesTheActiveLeaseAndPreventsTheNextStep() {
        queue.enqueue(scope, id, List.of(first, second));
        var lease = claim();
        assertThatThrownBy(() -> queue.cancel(scope, id, 1)).isInstanceOf(RunStore.Conflict.class);
        assertThat(queue.cancel(scope, id, 2).status()).isEqualTo(CANCELLED);
        assertThatThrownBy(() -> queue.renew(lease)).isInstanceOf(LostLease.class);
        assertThatThrownBy(() -> queue.complete(lease, randomUUID())).isInstanceOf(LostLease.class);
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(queue.progress(scope, id)).extracting(Progress::resultRef).containsOnlyNulls();
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(CANCELLED);
    }

    @Test
    void completionAndCancellationCannotBothWin() throws Exception {
        queue.enqueue(scope, id, List.of(first));
        var lease = claim();
        var ref = randomUUID();
        var winners = race(() -> {
            try { queue.complete(lease, ref); return true; }
            catch (LostLease lost) { return false; }
        }, () -> {
            try { queue.cancel(scope, id, 2); return true; }
            catch (RunStore.Conflict stale) { return false; }
        });
        assertThat(winners).containsExactlyInAnyOrder(true, false);
        var current = runs.snapshot(scope, id);
        assertThat(current.version()).isEqualTo(3);
        assertThat(current.status()).isEqualTo(winners.getFirst() ? SUCCEEDED : CANCELLED);
        assertThat(queue.progress(scope, id).getFirst().resultRef()).isEqualTo(winners.getFirst() ? ref : null);
    }

    @Test
    void failedEventInsertRollsBackStepResultAndNextStep() {
        queue.enqueue(scope, id, List.of(first, second));
        var lease = claim();
        sql.execute("alter table eacy.task_event add constraint test_event_failure check (status <> 'WAITING_JOB') not valid");
        try {
            assertThatThrownBy(() -> queue.complete(lease, randomUUID()))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally {
            sql.execute("alter table eacy.task_event drop constraint test_event_failure");
        }
        assertThat(queue.progress(scope, id)).extracting(Progress::resultRef).containsOnlyNulls();
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(runs.snapshot(scope, id).version()).isEqualTo(2);
        assertThat(queue.complete(lease, randomUUID()).status()).isEqualTo(WAITING_JOB);
    }

    private void revoke(String action) {
        sql.update("""
                update eacy.access_grant set revoked_at = clock_timestamp()
                where actor_id = ? and action = ? and revoked_at is null
                """, scope.actorId(), action);
    }

    @Test
    void eachOwnerActionIsCheckedAndRegrantDoesNotReviveAnOldPlan() {
        revoke("RUN_CREATE");
        assertThatThrownBy(() -> queue.enqueue(scope, id, List.of(first))).isInstanceOf(AccessDeniedException.class);
        grant("RUN_CREATE");
        queue.enqueue(scope, id, List.of(first));
        var lease = claim();
        revoke("RUN_CREATE");
        grant("RUN_CREATE");
        assertThatThrownBy(() -> queue.renew(lease)).isInstanceOf(LostLease.class);
        assertThatThrownBy(() -> queue.complete(lease, randomUUID())).isInstanceOf(LostLease.class);
        assertThatThrownBy(() -> queue.enqueue(scope, id, List.of(first))).isInstanceOf(RunStore.Conflict.class);
        expire();
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        revoke("RUN_READ");
        assertThatThrownBy(() -> queue.progress(scope, id)).isInstanceOf(AccessDeniedException.class);
        revoke("RUN_CANCEL");
        assertThatThrownBy(() -> queue.cancel(scope, id, 2)).isInstanceOf(AccessDeniedException.class);
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(RUNNING);
        grant("RUN_CANCEL");
        assertThat(queue.cancel(scope, id, 2).status()).isEqualTo(CANCELLED);
    }

    @Test
    void exactScopeToolAndActiveWorkerGrantAreRequiredAtEveryAttempt() {
        queue.enqueue(scope, id, List.of(first));
        for (var other : List.of(
                new RunScope(randomUUID(), scope.departmentId(), scope.actorId(), null),
                new RunScope(scope.institutionId(), randomUUID(), scope.actorId(), null),
                new RunScope(scope.institutionId(), scope.departmentId(), scope.actorId(), randomUUID()))) {
            assertThat(queue.claim(registerWorker(sql, other), TOOL)).isEmpty();
            assertThatThrownBy(() -> queue.cancel(other, id, 1)).isInstanceOf(RunStore.NotFound.class);
        }
        assertThat(queue.claim(worker, new Tool("test.other", 1))).isEmpty();
        assertThat(queue.claim(worker, new Tool(TOOL.name(), 2))).isEmpty();
        assertThat(queue.claim(randomUUID(), TOOL)).isEmpty();
        sql.update("update eacy.access_identity set enabled = false where actor_id = ?", scope.actorId());
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        sql.update("update eacy.access_identity set enabled = true where actor_id = ?", scope.actorId());
        var lease = claim();
        sql.update("update eacy.worker_grant set revoked_at = clock_timestamp() where id = ?", worker);
        assertThatThrownBy(() -> queue.renew(lease)).isInstanceOf(LostLease.class);
        assertThatThrownBy(() -> queue.complete(lease, randomUUID())).isInstanceOf(LostLease.class);
        expire();
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(queue.claim(registerWorker(sql, scope), TOOL)).isPresent();
    }

    @Test
    void threeLostAttemptsTerminateTheRunOnTheNextPoll() {
        queue.enqueue(scope, id, List.of(first, second));
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(claim().work().attempt()).isEqualTo(attempt);
            expire();
        }
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(FAILED);
        var progress = queue.progress(scope, id);
        assertThat(progress.getFirst().failureCode()).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(progress.getLast().attempt()).isZero();
        assertThat(queue.claim(worker, TOOL)).isEmpty();
    }

    @Test
    void skipLockedLetsASecondRunMakeProgress() {
        var other = runs.create(scope, randomUUID(), DIGEST).id();
        queue.enqueue(scope, id, List.of(first));
        queue.enqueue(scope, other, List.of(second));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            app.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
                runs.lock(scope, id);
                var future = pool.submit(this::claim);
                try {
                    assertThat(future.get(5, SECONDS).work().runId()).isEqualTo(other);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
        }
        assertThat(claim().work().runId()).isEqualTo(id);
    }

    @Test
    void upgradeAndRecoveryPreserveOldTasksAndResumeOnlyTheUnfinishedStep() {
        var admin = new JdbcTemplate(db.getPostgresDatabase());
        admin.execute("create database before_steps");
        var source = db.getDatabase("postgres", "before_steps");
        Flyway.configure().dataSource(source).defaultSchema("eacy").target("2").load().migrate();
        var original = new JdbcTemplate(source);
        var owner = new RunScope(randomUUID(), randomUUID(), randomUUID(), randomUUID());
        original.update("insert into eacy.access_identity (actor_id, issuer, subject) values (?, 'local', 'demo')",
                owner.actorId());
        for (var action : List.of("RUN_CREATE", "RUN_READ")) {
            original.update("""
                    insert into eacy.access_grant (actor_id, institution_id, department_id, project_id, action)
                    values (?, ?, ?, ?, ?)
                    """, owner.actorId(), owner.institutionId(), owner.departmentId(), owner.projectId(), action);
        }
        original.update("""
                insert into eacy.task_run
                    (id, institution_id, department_id, actor_id, project_id, request_key, input_digest)
                values (?, ?, ?, ?, ?, ?, ?)
                """, id, owner.institutionId(), owner.departmentId(), owner.actorId(), owner.projectId(), randomUUID(), DIGEST);
        original.update("insert into eacy.task_event (run_id, version, status) values (?, 1, 'QUEUED')", id);
        admin.execute("create database restored_steps template before_steps");
        for (var name : List.of("before_steps", "restored_steps")) {
            var database = db.getDatabase("postgres", name);
            var migration = Flyway.configure().dataSource(database).defaultSchema("eacy").target("3").load().migrate();
            assertThat(migration.migrationsExecuted).isOne();
            var copy = new JdbcTemplate(database);
            assertThat(copy.queryForObject("select count(*) from eacy.worker_grant", Integer.class)).isZero();
            assertThat(copy.queryForObject("select count(*) from eacy.run_step", Integer.class)).isZero();
            assertThat(copy.queryForObject("select count(*) from eacy.access_grant", Integer.class)).isEqualTo(2);
            assertThat(copy.queryForObject("select status from eacy.task_event where run_id = ?", String.class, id))
                    .isEqualTo("QUEUED");
        }
        var binding = registerWorker(original, owner);
        UUID ref = randomUUID();
        Lease abandoned;
        try (var context = open("before_steps")) {
            var engine = context.getBean(StepQueue.class);
            assertThat(engine.claim(binding, TOOL)).isEmpty();
            engine.enqueue(owner, id, List.of(first, second));
            engine.complete(engine.claim(binding, TOOL).orElseThrow(), ref);
            abandoned = engine.claim(binding, TOOL).orElseThrow();
        }
        original.update("update eacy.run_step set available_at = now() where lease_token is not null");
        admin.execute("create database restart_steps template before_steps");
        for (var name : List.of("before_steps", "restart_steps")) {
            try (var context = open(name)) {
                var engine = context.getBean(StepQueue.class);
                var resumed = engine.claim(binding, TOOL).orElseThrow();
                assertThat(resumed.work().step()).isEqualTo(second);
                assertThat(resumed.work().stepId()).isEqualTo(abandoned.work().stepId());
                assertThatThrownBy(() -> engine.complete(abandoned, randomUUID())).isInstanceOf(LostLease.class);
                assertThat(engine.complete(resumed, randomUUID()).status()).isEqualTo(SUCCEEDED);
                var progress = engine.progress(owner, id);
                assertThat(progress).extracting(Progress::attempt).containsExactly(1, 2);
                assertThat(progress.getFirst().resultRef()).isEqualTo(ref);
            }
        }
    }

    @Test
    void workerRunsOutsideTransactionRenewsAutomaticallyAndDiscardsCancelledResult() throws Exception {
        var runner = app.getBean(RunWorker.class);
        queue.enqueue(scope, id, List.of(first));
        var started = new CompletableFuture<Void>();
        var output = new CompletableFuture<UUID>();
        var result = new FutureTask<>(() -> runner.runOnce(worker, TOOL, work -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(work.step()).isEqualTo(first);
            started.complete(null);
            return output.get(25, SECONDS);
        }));
        Thread.startVirtualThread(result);
        try {
            started.get(5, SECONDS);
            var initial = expiry();
            long until = System.nanoTime() + SECONDS.toNanos(15);
            while (!expiry().isAfter(initial) && System.nanoTime() < until) Thread.sleep(50);
            assertThat(expiry()).isAfter(initial);
            assertThat(queue.claim(worker, TOOL)).isEmpty();
            assertThat(queue.cancel(scope, id, 2).status()).isEqualTo(CANCELLED);
        } finally {
            output.complete(randomUUID());
        }
        assertThat(result.get(5, SECONDS)).isEqualTo(RunWorker.Outcome.LOST_LEASE);
        assertThat(queue.progress(scope, id).getFirst().resultRef()).isNull();
    }

    private java.time.Instant expiry() {
        return sql.queryForObject("select available_at from eacy.run_step where run_id = ?",
                java.sql.Timestamp.class, id).toInstant();
    }

    @Test
    void workerDispatchesOnlyEligibleStepsAndRecordsSafeFailureCodes() throws Exception {
        var runner = app.getBean(RunWorker.class);
        queue.enqueue(scope, id, List.of(first, second));
        assertThat(runner.runOnce(randomUUID(), TOOL, work -> { throw new AssertionError(); }))
                .isEqualTo(RunWorker.Outcome.IDLE);
        var result = randomUUID();
        assertThat(runner.runOnce(worker, TOOL, work -> result)).isEqualTo(RunWorker.Outcome.COMPLETED);
        assertThat(runner.runOnce(worker, TOOL, work -> { throw new Exception("sensitive synthetic text"); }))
                .isEqualTo(RunWorker.Outcome.FAILED);
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(FAILED);
        var progress = queue.progress(scope, id);
        assertThat(progress.getFirst().resultRef()).isEqualTo(result);
        assertThat(progress.getLast().failureCode()).isEqualTo("HANDLER_ERROR");
        assertThat(progress.toString()).doesNotContain("sensitive synthetic text");
        assertThat(queue.claim(worker, TOOL)).isEmpty();
    }

    @Test
    void deadlineInterruptsCooperativeHandlerAndStopsThePlan() throws Exception {
        var runner = new RunWorker(queue, 1);
        queue.enqueue(scope, id, List.of(first, second));
        var interrupted = new CountDownLatch(1);
        assertThat(runner.runOnce(worker, TOOL, work -> {
            try {
                Thread.sleep(30_000);
                return randomUUID();
            } catch (InterruptedException stopped) {
                interrupted.countDown();
                throw stopped;
            }
        })).isEqualTo(RunWorker.Outcome.FAILED);
        assertThat(interrupted.await(3, SECONDS)).isTrue();
        assertThat(queue.progress(scope, id)).extracting(Progress::failureCode).containsExactly("TIMEOUT", null);
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(FAILED);
    }

    @Test
    void waitingForStepLockMustNotExtendAnExpiredLease() throws Exception {
        queue.enqueue(scope, id, List.of(first));
        var lease = claim();
        sql.update("""
                update eacy.run_step set available_at = clock_timestamp() + interval '2 seconds' where run_id = ?
                """, id);
        var writer = new FutureTask<>(() -> queue.complete(lease, randomUUID()));
        app.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            sql.queryForObject("select step_id from eacy.run_step where run_id = ? for update", UUID.class, id);
            Thread.startVirtualThread(writer);
            // Observe the blocked writer, then hold the unchanged row until the database deadline passes.
            String blocked = """
                    select exists(select 1 from pg_stat_activity where pg_backend_pid() = any(pg_blocking_pids(pid)))
                    """;
            long until = System.nanoTime() + SECONDS.toNanos(3);
            while (!sql.queryForObject(blocked, Boolean.class) && System.nanoTime() < until) {
                sql.execute("select pg_sleep(0.02)");
            }
            assertThat(sql.queryForObject(blocked, Boolean.class)).isTrue();
            sql.queryForList("""
                    select pg_sleep(greatest(0, extract(epoch from available_at - clock_timestamp())) + 0.05)
                    from eacy.run_step where run_id = ?
                    """, id);
        });
        assertThatThrownBy(() -> writer.get(5, SECONDS)).hasCauseInstanceOf(LostLease.class);
        assertThat(queue.progress(scope, id).getFirst().resultRef()).isNull();
        assertThat(claim().work().attempt()).isEqualTo(2);
    }

    @Test
    void invalidPlansAndUncommittedRegistrationsNeverReachTheWorker() {
        assertThatIllegalArgumentException().isThrownBy(() -> queue.enqueue(scope, id, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> queue.enqueue(scope, id, java.util.Collections.nCopies(1001, first)));
        assertThatIllegalArgumentException().isThrownBy(() -> new Step(TOOL, randomUUID(), "plaintext"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Tool("invalid tool", 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Tool(TOOL.name(), 0));
        app.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            queue.enqueue(scope, id, List.of(first));
            tx.setRollbackOnly();
        });
        assertThat(queue.progress(scope, id)).isEmpty();
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        queue.enqueue(scope, id, List.of(first));
        assertThat(queue.cancel(scope, id, 1).status()).isEqualTo(CANCELLED);
        assertThat(queue.claim(worker, TOOL)).isEmpty();
        assertThat(queue.progress(scope, id).getFirst().attempt()).isZero();
    }

    @Test
    void timeoutInterruptsHandlerEvenWhileHeartbeatIsWaitingForTheRunLock() throws Exception {
        queue.enqueue(scope, id, List.of(first));
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var result = new FutureTask<>(() -> new RunWorker(queue, 3).runOnce(worker, TOOL, work -> {
            started.countDown();
            try {
                Thread.sleep(30_000);
                return randomUUID();
            } catch (InterruptedException cancelled) {
                interrupted.countDown();
                throw cancelled;
            }
        }));
        Thread.startVirtualThread(result);
        assertThat(started.await(5, SECONDS)).isTrue();
        app.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            runs.lock(scope, id);
            try {
                // The 6-second test lease needs its first heartbeat at 2 seconds.
                // Hold the run lock across the 3-second deadline.
                assertThat(interrupted.await(4, SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        assertThat(result.get(5, SECONDS)).isEqualTo(RunWorker.Outcome.FAILED);
        assertThat(queue.progress(scope, id).getFirst().failureCode()).isEqualTo("TIMEOUT");
    }

    @Test
    void staleSnapshotCannotAdvanceThroughTheLegacyApiOrAttachAPlanAfterCancellation() {
        var transactions = app.getBean(TransactionTemplate.class);
        var stale = new TransactionTemplate(transactions.getTransactionManager());
        stale.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        var concurrent = new TransactionTemplate(transactions.getTransactionManager());
        concurrent.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        assertThatThrownBy(() -> stale.executeWithoutResult(tx -> {
            assertThat(runs.snapshot(scope, id).status()).isEqualTo(QUEUED);
            concurrent.executeWithoutResult(other -> queue.enqueue(scope, id, List.of(first)));
            runs.advance(scope, id, 1, CANCELLED);
        })).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThat(runs.snapshot(scope, id).status()).isEqualTo(QUEUED);
        var otherId = runs.create(scope, randomUUID(), DIGEST).id();
        assertThatThrownBy(() -> stale.executeWithoutResult(tx -> {
            assertThat(runs.snapshot(scope, otherId).status()).isEqualTo(QUEUED);
            concurrent.executeWithoutResult(other -> runs.advance(scope, otherId, 1, CANCELLED));
            queue.enqueue(scope, otherId, List.of(first));
        })).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThat(queue.progress(scope, otherId)).isEmpty();
    }

    @Test
    void workerCannotStartInsideAnOuterTransactionEvenWithoutProxy() {
        queue.enqueue(scope, id, List.of(first));
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        for (var runner : List.of(app.getBean(RunWorker.class), new RunWorker(queue, 3))) {
            assertThatThrownBy(() -> app.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
                try {
                    runner.runOnce(worker, TOOL, work -> { called.set(true); return randomUUID(); });
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            })).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        }
        assertThat(called).isFalse();
        assertThat(queue.progress(scope, id).getFirst().attempt()).isZero();
    }
}
