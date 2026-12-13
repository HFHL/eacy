package com.eacy.api.runs;

import com.eacy.api.runs.StepQueue.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.*;

/** One poll by a trusted host. No automatic polling, ambient user session or built-in tools. */
@Service
public class RunWorker {
    public enum Outcome { IDLE, COMPLETED, FAILED, LOST_LEASE }

    @FunctionalInterface
    public interface Handler {
        /** Return only a result reference. Repeated attempts must deduplicate on work.stepId(). */
        UUID execute(Work work) throws Exception;
    }

    private final StepQueue queue;
    private final long timeoutNanos;

    public RunWorker(StepQueue queue, @Value("${eacy.worker.timeout-seconds:900}") int timeoutSeconds) {
        if (timeoutSeconds < 1 || timeoutSeconds > 86400) throw new IllegalArgumentException("Invalid step timeout");
        this.queue = queue;
        this.timeoutNanos = SECONDS.toNanos(timeoutSeconds);
    }

    public Outcome runOnce(UUID binding, Tool tool, Handler handler) throws InterruptedException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Worker must start outside a transaction");
        }
        Objects.requireNonNull(handler);
        var claim = queue.claim(binding, tool);
        if (claim.isEmpty()) return Outcome.IDLE;
        var lease = claim.get();
        var task = new FutureTask<>(() -> Objects.requireNonNull(handler.execute(lease.work())));
        long deadline = System.nanoTime() + timeoutNanos;
        long heartbeat = MILLISECONDS.toNanos(lease.heartbeatMillis());
        // A heartbeat may block in JDBC. The deadline must still interrupt the handler on time.
        var alarm = Thread.startVirtualThread(() -> {
            try {
                NANOSECONDS.sleep(deadline - System.nanoTime());
                task.cancel(true);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            Thread.startVirtualThread(task);
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    var ref = task.get(Math.min(heartbeat, remaining), NANOSECONDS);
                    if (deadline - System.nanoTime() <= 0) break;
                    queue.complete(lease, ref);
                    return Outcome.COMPLETED;
                } catch (TimeoutException waiting) {
                    if (deadline - System.nanoTime() <= 0) break;
                    queue.renew(lease);
                } catch (CancellationException timedOut) {
                    break;
                } catch (ExecutionException failed) {
                    // Do not persist or log the handler's exception text or inputs.
                    queue.fail(lease, Failure.HANDLER_ERROR);
                    return Outcome.FAILED;
                }
            }
            task.cancel(true);
            queue.fail(lease, Failure.TIMEOUT);
            return Outcome.FAILED;
        } catch (LostLease lost) {
            return Outcome.LOST_LEASE;
        } finally {
            alarm.interrupt();
            // Interrupt cooperative handlers on cancellation, lost authorization or host shutdown.
            // Uncooperative handlers still cannot write results through a stale lease.
            task.cancel(true);
        }
    }
}
