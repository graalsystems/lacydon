package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Where statements are read (ADR 0139). Reading one costs CPU time, seconds for a hostile one: never on the threads that
 * answer requests, and one at a time for a person, each in turn. Whatever somebody sends at once, they hold one thread.
 */
final class StatementReaders {

    static final int THREADS = 8;
    /** For one person, behind the one being read; a dashboard sends a few dozen at once. */
    static final int WAITING = 100;
    private static final long STACK_BYTES = 1 << 20;

    /** At most one piece of work for a person: what it holds is bounded by the number of people. */
    private final ExecutorService threads;
    /** What each person has waiting; a person without an entry has nothing being read either. */
    private final Map<String, Queue<Runnable>> waiting = new HashMap<>();

    StatementReaders() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(), work -> {
            Thread thread = new Thread(null, work, "sql-endpoint-reader", STACK_BYTES);
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        this.threads = pool;
    }

    <T> Mono<T> read(Caller caller, Callable<T> work) {
        return Mono.<T>create(answer -> {
                    AtomicBoolean gone = new AtomicBoolean();
                    answer.onCancel(() -> gone.set(true));
                    boolean taken = take(caller.userId(), () -> {
                        if (gone.get()) {
                            return;
                        }
                        try {
                            answer.success(work.call());
                        } catch (Throwable e) {
                            answer.error(e);
                        }
                    });
                    if (!taken) {
                        answer.error(new SqlEndpointRelay.Failed("QUERY_QUEUE_FULL", "too many statements at once: retry"));
                    }
                })
                // What follows only waits for others, and does not hold a reader.
                .publishOn(Schedulers.parallel());
    }

    private boolean take(String person, Runnable work) {
        synchronized (this.waiting) {
            Queue<Runnable> theirs = this.waiting.get(person);
            if (theirs != null) {
                return theirs.size() < WAITING && theirs.add(work);
            }
            this.waiting.put(person, new ArrayDeque<>());
        }
        run(person, work);
        return true;
    }

    private void run(String person, Runnable work) {
        this.threads.execute(() -> {
            try {
                work.run();
            } finally {
                next(person);
            }
        });
    }

    /** Behind the work of everybody else: a person with much to read does not pass before one with little. */
    private void next(String person) {
        Runnable work;
        synchronized (this.waiting) {
            work = this.waiting.get(person).poll();
            if (work == null) {
                this.waiting.remove(person);
                return;
            }
        }
        run(person, work);
    }
}
