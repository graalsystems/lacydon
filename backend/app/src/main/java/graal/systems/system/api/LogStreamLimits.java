// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Caps on the live logs open on THIS replica: per user, per tenant, in
 * total. Each stream rereads the run log every second (RunLogStream): without a cap, dozens of
 * forgotten tabs would be enough to load the apiserver. Beyond it: 429, and the console then rereads
 * the log by cursor, every 5 s.
 *
 * <p>A lease never returned (response abandoned before subscribing to the body) expires after
 * {@link #MAX_DURATION}: it does not block a user forever.
 *
 * <p>When the replica stops ({@link #close()}), the open streams end without "end": the
 * client reconnects at once with Last-Event-ID, on a live replica. Otherwise graceful
 * shutdown waits for the end of every followed run, then cuts everything at the deadline.
 */
final class LogStreamLimits {

    /** Lifetime of a stream; the client then reconnects with Last-Event-ID. */
    static final Duration MAX_DURATION = Duration.ofMinutes(30);

    static final int PER_USER = 5;
    static final int PER_TENANT = 50;
    static final int PER_REPLICA = 200;

    final class Lease {
        private final String tenant;
        private final String user;
        private final Instant expires;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(String tenant, String user, Instant expires) {
            this.tenant = tenant;
            this.user = user;
            this.expires = expires;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                leases.remove(this);
            }
        }
    }

    private final Map<Lease, Boolean> leases = new ConcurrentHashMap<>();
    private final Sinks.Empty<Void> closing = Sinks.empty();

    synchronized Optional<Lease> acquire(String tenant, String user) {
        Instant now = Instant.now();
        leases.keySet().removeIf(l -> l.expires.isBefore(now));
        long byUser = leases.keySet().stream().filter(l -> l.tenant.equals(tenant) && l.user.equals(user)).count();
        long byTenant = leases.keySet().stream().filter(l -> l.tenant.equals(tenant)).count();
        if (byUser >= PER_USER || byTenant >= PER_TENANT || leases.size() >= PER_REPLICA) {
            return Optional.empty();
        }
        Lease lease = new Lease(tenant, user, now.plus(MAX_DURATION).plus(Duration.ofMinutes(1)));
        leases.put(lease, Boolean.TRUE);
        return Optional.of(lease);
    }

    /** Completes when the replica stops. */
    Mono<Void> closing() {
        return closing.asMono();
    }

    void close() {
        closing.tryEmitEmpty();
    }

    String describe() {
        return PER_USER + " per user, " + PER_TENANT + " per tenant";
    }

    int open() {
        return leases.size();
    }
}
