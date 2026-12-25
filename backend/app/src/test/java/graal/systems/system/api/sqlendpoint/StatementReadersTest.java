package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.Disposable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Statements take CPU time to read (ADR 0139): one person, one thread, and the threads that answer requests none. */
class StatementReadersTest {

    private static final Duration SOON = Duration.ofSeconds(30);

    private final StatementReaders readers = new StatementReaders();
    /** Opened at the end of each test, so that no reader stays behind. */
    private final List<CountDownLatch> doors = new ArrayList<>();

    private static Caller caller(String person) {
        return new Caller(new Tenant(), person, null, Instant.now().plusSeconds(60));
    }

    private CountDownLatch door() {
        CountDownLatch door = new CountDownLatch(1);
        this.doors.add(door);
        return door;
    }

    @AfterEach
    void open() {
        this.doors.forEach(CountDownLatch::countDown);
    }

    /** A statement that takes until the door opens to be read. */
    private CompletableFuture<String> slow(String person, CountDownLatch door, List<String> read, String name) {
        return this.readers.read(caller(person), () -> {
            read.add(name);
            door.await(2, TimeUnit.MINUTES);
            return name;
        }).toFuture();
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 600 && !condition.getAsBoolean(); i++) {
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    @DisplayName("whatever one person sends, they hold one thread, and everybody else is served")
    void oneThreadForOnePerson() throws Exception {
        CountDownLatch door = door();
        List<String> read = new CopyOnWriteArrayList<>();
        List<CompletableFuture<String>> hostile = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            hostile.add(slow("hostile", door, read, "h" + i));
        }
        await(() -> !read.isEmpty());
        for (int i = 0; i < 100; i++) {
            assertThat(this.readers.read(caller("person-" + i), () -> "read").block(SOON)).isEqualTo("read");
        }
        assertThat(read).containsExactly("h0");
        door.countDown();
        for (int i = 0; i < 50; i++) {
            assertThat(hostile.get(i).get(1, TimeUnit.MINUTES)).isEqualTo("h" + i);
        }
        assertThat(read).as("in the order they came").isEqualTo(java.util.stream.IntStream.range(0, 50).mapToObj(i -> "h" + i).toList());
    }

    @Test
    @DisplayName("when every thread is taken, the next one free goes to who waits, not to the next statement of the same person")
    void eachInTurn() throws Exception {
        List<String> read = new CopyOnWriteArrayList<>();
        List<CountDownLatch> held = new ArrayList<>();
        for (int i = 0; i < StatementReaders.THREADS; i++) {
            held.add(door());
            slow("busy-" + i, held.get(i), read, "busy-" + i + " first");
            slow("busy-" + i, door(), read, "busy-" + i + " second");
        }
        await(() -> read.size() == StatementReaders.THREADS);
        CompletableFuture<String> late = slow("late", held.getFirst(), read, "late");
        held.getFirst().countDown();
        assertThat(late.get(1, TimeUnit.MINUTES)).isEqualTo("late");
        await(() -> read.size() == StatementReaders.THREADS + 2);
        assertThat(read.subList(StatementReaders.THREADS, read.size())).containsExactly("late", "busy-0 second");
    }

    @Test
    @DisplayName("too many statements waiting for one person are refused at once; the others are not concerned")
    void bounded() throws Exception {
        CountDownLatch door = door();
        List<String> read = new CopyOnWriteArrayList<>();
        List<CompletableFuture<String>> taken = new ArrayList<>();
        for (int i = 0; i <= StatementReaders.WAITING; i++) {
            taken.add(slow("eager", door, read, "s" + i));
        }
        assertThatThrownBy(() -> this.readers.read(caller("eager"), () -> "one too many").block(SOON))
                .isInstanceOfSatisfying(SqlEndpointRelay.Failed.class, e -> assertThat(e.errorName()).isEqualTo("QUERY_QUEUE_FULL"));
        assertThat(this.readers.read(caller("other"), () -> "read").block(SOON)).isEqualTo("read");
        door.countDown();
        for (CompletableFuture<String> each : taken) {
            each.get(1, TimeUnit.MINUTES);
        }
        assertThat(this.readers.read(caller("eager"), () -> "again").block(SOON)).isEqualTo("again");
        assertThat(read).hasSize(StatementReaders.WAITING + 1);
    }

    @Test
    @DisplayName("read on a thread of its own, and what follows does not hold it")
    void threads() {
        String[] names = new String[2];
        this.readers.read(caller("p"), () -> names[0] = Thread.currentThread().getName())
                .doOnNext(ignored -> names[1] = Thread.currentThread().getName()).block(SOON);
        assertThat(names[0]).startsWith("sql-endpoint-reader");
        assertThat(names[1]).startsWith("parallel-");
    }

    @Test
    @DisplayName("a statement whose client is gone is not read when its turn comes; a failure is told to who asked only")
    void goneAndFailed() throws Exception {
        CountDownLatch door = door();
        List<String> read = new CopyOnWriteArrayList<>();
        CompletableFuture<String> first = slow("p", door, read, "first");
        await(() -> !read.isEmpty());
        AtomicInteger useless = new AtomicInteger();
        Disposable gone = this.readers.read(caller("p"), useless::incrementAndGet).subscribe();
        CompletableFuture<String> failing = this.readers.<String>read(caller("p"), () -> {
            throw new IllegalStateException("unreadable");
        }).toFuture();
        CompletableFuture<String> last = this.readers.read(caller("p"), () -> "last").toFuture();
        gone.dispose();
        door.countDown();
        assertThat(first.get(1, TimeUnit.MINUTES)).isEqualTo("first");
        assertThatThrownBy(() -> failing.get(1, TimeUnit.MINUTES)).isInstanceOf(ExecutionException.class).hasRootCauseMessage("unreadable");
        assertThat(last.get(1, TimeUnit.MINUTES)).isEqualTo("last");
        assertThat(useless).hasValue(0);
        Map<?, ?> waiting = (Map<?, ?>) ReflectionTestUtils.getField(this.readers, "waiting");
        await(waiting::isEmpty);
    }
}
