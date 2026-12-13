package com.eacy.api.runs;

import com.eacy.api.TestDatabase;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.eacy.api.runs.RunStatus.*;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RunStoreTest {
    private static final String DIGEST = "a1".repeat(32);
    private final RunScope scope = new RunScope(randomUUID(), randomUUID(), randomUUID(), null);
    private EmbeddedPostgres db;
    private ConfigurableApplicationContext app;
    private RunStore runs;

    @BeforeAll
    void start() throws Exception {
        db = TestDatabase.start();
        app = open("postgres");
        runs = app.getBean(RunStore.class);
    }

    @AfterAll
    void close() throws Exception {
        if (app != null) app.close();
        if (db != null) db.close();
    }

    private ConfigurableApplicationContext open(String name) {
        return TestDatabase.application(TestDatabase.url(db, name), WebApplicationType.NONE);
    }

    @Test
    void concurrentCreationAndReplayReturnTheOriginalEvent() throws Exception {
        var key = randomUUID();
        var results = race(() -> runs.create(scope, key, DIGEST));
        var first = results.getFirst();
        assertThat(results).containsOnly(first);
        assertThat(first.status()).isEqualTo(QUEUED);
        assertThat(first.version()).isEqualTo(1);
        var started = runs.advance(scope, first.id(), 1, RUNNING);
        assertThat(runs.create(scope, key, DIGEST)).isEqualTo(first);
        assertThatThrownBy(() -> runs.create(scope, key, "b2".repeat(32)))
                .isInstanceOf(RunStore.Conflict.class);
        assertThat(runs.eventsAfter(scope, first.id(), 0)).containsExactly(first, started);
    }

    @Test
    void oneWriterWinsForEachVersion() throws Exception {
        var id = runs.create(scope, randomUUID(), DIGEST).id();
        var results = race(() -> {
            try {
                runs.advance(scope, id, 1, RUNNING);
                return true;
            } catch (RunStore.Conflict expected) {
                return false;
            }
        });
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(runs.snapshot(scope, id).version()).isEqualTo(2);
    }

    private <T> List<T> race(Callable<T> action) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<T> participant = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return action.call();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(participant);
            var b = pool.submit(participant);
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void allScopeDimensionsApplyToReadsWritesAndRequestKeys() {
        var org = scope.institutionId();
        var dept = scope.departmentId();
        var user = scope.actorId();
        var project = randomUUID();
        var owner = new RunScope(org, dept, user, project);
        var key = randomUUID();
        var id = runs.create(owner, key, DIGEST).id();
        for (var other : List.of(
                new RunScope(randomUUID(), dept, user, project),
                new RunScope(org, randomUUID(), user, project),
                new RunScope(org, dept, randomUUID(), project),
                new RunScope(org, dept, user, randomUUID()), scope)) {
            assertThatThrownBy(() -> runs.snapshot(other, id)).isInstanceOf(RunStore.NotFound.class);
            assertThatThrownBy(() -> runs.eventsAfter(other, id, 0)).isInstanceOf(RunStore.NotFound.class);
            assertThatThrownBy(() -> runs.advance(other, id, 1, CANCELLED)).isInstanceOf(RunStore.NotFound.class);
            assertThat(runs.create(other, key, DIGEST).id()).isNotEqualTo(id);
        }
        assertThat(runs.snapshot(owner, id).version()).isEqualTo(1);
    }

    @Test
    void cancelledRunRejectsStaleAndLateCompletions() {
        var id = runs.create(scope, randomUUID(), DIGEST).id();
        runs.advance(scope, id, 1, RUNNING);
        assertThatThrownBy(() -> runs.advance(scope, id, 1, SUCCEEDED)).isInstanceOf(RunStore.Conflict.class);
        var cancelled = runs.advance(scope, id, 2, CANCELLED);
        for (long version : new long[]{2, 3}) {
            assertThatThrownBy(() -> runs.advance(scope, id, version, SUCCEEDED))
                    .isInstanceOf(RunStore.Conflict.class);
        }
        assertThat(runs.snapshot(scope, id)).isEqualTo(cancelled);
        assertThat(runs.eventsAfter(scope, id, 3)).isEmpty();
    }

    @Test
    void badInputAndInvalidTransitionsDoNotAppendEvents() {
        var key = randomUUID();
        assertThatIllegalArgumentException().isThrownBy(() -> runs.create(scope, key, "not a digest"));
        assertThatIllegalArgumentException().isThrownBy(() -> runs.create(scope, null, DIGEST));
        var first = runs.create(scope, key, DIGEST);
        assertThatIllegalArgumentException().isThrownBy(() -> runs.eventsAfter(scope, first.id(), -1));
        assertThatThrownBy(() -> runs.advance(scope, first.id(), 1, SUCCEEDED))
                .isInstanceOf(RunStore.Conflict.class);
        assertThat(runs.snapshot(scope, first.id())).isEqualTo(first);
    }

    @Test
    void cursorPagesAreBoundedAndDoNotLoseEvents() {
        var id = runs.create(scope, randomUUID(), DIGEST).id();
        for (int version = 1; version <= 100; version++) {
            runs.advance(scope, id, version, version % 2 == 1 ? RUNNING : WAITING_JOB);
        }
        var page = runs.eventsAfter(scope, id, 0);
        assertThat(page).hasSize(100);
        for (int index = 0; index < page.size(); index++) {
            assertThat(page.get(index).version()).isEqualTo(index + 1);
        }
        var last = runs.advance(scope, id, 101, FAILED);
        assertThat(runs.eventsAfter(scope, id, page.getLast().version()))
                .extracting(RunStore.Snapshot::status).containsExactly(WAITING_JOB, FAILED);
        assertThatThrownBy(() -> runs.advance(scope, id, last.version(), RUNNING))
                .isInstanceOf(RunStore.Conflict.class);
    }

    @Test
    void rollbackRemovesBothTheRunAndItsEvents() {
        var key = randomUUID();
        var rolledBack = app.getBean(TransactionTemplate.class).execute(tx -> {
            var id = runs.create(scope, key, DIGEST).id();
            runs.advance(scope, id, 1, RUNNING);
            tx.setRollbackOnly();
            return id;
        });
        assertThatThrownBy(() -> runs.snapshot(scope, rolledBack)).isInstanceOf(RunStore.NotFound.class);
        assertThat(runs.create(scope, key, "b2".repeat(32)).id()).isNotEqualTo(rolledBack);
    }

    @Test
    void restartAndDatabaseCopyRecoverCursorAndAllowIndependentProgress() {
        // Use a separate, idle source database so PostgreSQL can take a consistent template copy.
        var admin = new JdbcTemplate(db.getPostgresDatabase());
        admin.execute("create database original");
        var key = randomUUID();
        UUID id;
        try (var original = open("original")) {
            var store = original.getBean(RunStore.class);
            id = store.create(scope, key, DIGEST).id();
            store.advance(scope, id, 1, RUNNING);
            store.advance(scope, id, 2, WAITING_USER);
        }
        admin.execute("create database restored template original");
        for (var name : List.of("original", "restored")) {
            try (var restarted = open(name)) {
                var store = restarted.getBean(RunStore.class);
                assertThat(store.create(scope, key, DIGEST).id()).isEqualTo(id);
                var waiting = store.snapshot(scope, id);
                assertThat(waiting.status()).isEqualTo(WAITING_USER);
                var resumed = store.advance(scope, id, 3, RUNNING);
                var done = store.advance(scope, id, 4, SUCCEEDED);
                assertThat(store.eventsAfter(scope, id, 2)).containsExactly(waiting, resumed, done);
                assertThat(store.snapshot(scope, id)).isEqualTo(done);
            }
        }
    }
}
