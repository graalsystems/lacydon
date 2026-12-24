package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.regex.Pattern;

/**
 * The broadcast channel BETWEEN {@code graal-api} replicas (audit R3.6): what one replica
 * publishes, all of them receive — itself included.
 *
 * <p>Production implementation: {@link PostgresReplicaBus}, {@code LISTEN}/{@code NOTIFY} of the
 * database that the application already uses — no new component (neither Redis nor a broker). Fallback:
 * {@link LocalReplicaBus}, in memory, which is only valid for ONE replica.</p>
 *
 * <h2>What this channel is not</h2>
 * <ul>
 *   <li><strong>not durable</strong>: a message published while a replica is not listening (database
 *       unreachable, restart) is lost for it. What must survive lives in the database (the notification
 *       inbox); the channel only says "go and look". On reconnection, each subscriber
 *       receives {@link #RESYNC}: it is up to them to resynchronize (empty a cache, re-read);</li>
 *   <li><strong>not a data transport</strong>: the payload of a {@code NOTIFY} is
 *       bounded to {@link #MAX_PAYLOAD_BYTES} bytes. We publish an id, never a document.</li>
 * </ul>
 */
public interface ReplicaBus {

    /** Received by each subscriber when listening resumes after a cut: messages may have been lost. */
    String RESYNC = "*";

    /** {@code NOTIFY} refuses beyond 8000 bytes; we keep a margin. */
    int MAX_PAYLOAD_BYTES = 7900;

    /** A channel name is an unquoted PostgreSQL identifier: it goes as is into {@code LISTEN}. */
    Pattern CHANNEL = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /** Publishes {@code payload} on {@code channel}, to all the replicas. */
    Mono<Void> publish(String channel, String payload);

    /**
     * The messages of {@code channel}, from the moment listening is effective. Hot flux:
     * one only receives what is published after subscribing.
     */
    Flux<String> listen(String channel);

    /** Completes when {@code channel} is actually listened to by this replica. */
    Mono<Void> listening(String channel);

    static String checkChannel(String channel) {
        if (channel == null || !CHANNEL.matcher(channel).matches()) {
            throw new IllegalArgumentException("invalid channel name: " + channel);
        }
        return channel;
    }
}
