package graal.systems.notification.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.notification.Notification;
import graal.systems.notification.adapter.NotificationInboxAdapter;
import graal.systems.notification.port.NotificationManagerInputPort;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * A user's notifications: their inbox ({@code GET /notifications}) and the stream pushed on
 * their websocket ({@code /push}).
 *
 * <h2>What changed (audit R3.6, two replicas)</h2>
 * <p>The inbox AND the streams lived in two {@code static HashMap}s of the process: lost at
 * restart, not shared between replicas — a notification sent to replica A existed
 * neither for the {@code GET} served by B, nor for the websocket open on B. And a {@code HashMap}
 * written by several threads without a lock.</p>
 * <ul>
 *   <li>the inbox is in the database ({@link NotificationInboxAdapter}, {@code s_notification.notification}),
 *       still bounded to the {@link #MAX_NOTIFICATIONS_PER_USER} most recent;</li>
 *   <li>sending publishes the NUMBER of the notification on the channel {@link #CHANNEL}
 *       ({@link ReplicaBus}: PostgreSQL {@code NOTIFY}). Each replica listens to it, and the one that
 *       holds an open websocket for the recipient re-reads the notification and pushes it. The
 *       sending replica receives its own message through the same path;</li>
 *   <li>the local streams are counted per recipient and removed when the last websocket closes:
 *       the table no longer grows with every user who ever connected.</li>
 * </ul>
 *
 * <p>Accepted limit: a notification published while the websocket's replica is not listening
 * (database down) is not pushed — it stays in the inbox, read at the next {@code GET}.</p>
 */
@Slf4j
@Service
public class NotificationManager implements NotificationManagerInputPort {

    /** The broadcast channel between replicas: {@code <seq>:<recipient>}. */
    public static final String CHANNEL = "graal_notification";

    private static final int MAX_LINK_LENGTH = 500;

    /** A path segment that a browser reads as "here" or "one level up", written plainly or encoded. */
    private static final Pattern DOT_SEGMENT = Pattern.compile("(?i)(\\.|%2e){1,2}");

    private final NotificationInboxAdapter inbox;
    private final ReplicaBus bus;
    private final Map<String, Local> locals = new ConcurrentHashMap<>();
    private final Disposable subscription;

    /** The websockets open ON THIS REPLICA for a recipient. */
    private static final class Local {
        final Sinks.Many<Notification> sink = Sinks.many().multicast().directBestEffort();
        final AtomicInteger subscribers = new AtomicInteger();
    }

    @Autowired
    public NotificationManager(NotificationInboxAdapter inbox, ReplicaBus bus) {
        this.inbox = inbox;
        this.bus = bus;
        this.subscription = bus.listen(CHANNEL)
                .concatMap(payload -> deliver(payload)
                        .onErrorResume(e -> {
                            log.warn("Notification {} not pushed: {}", payload, e.getMessage());
                            return Mono.empty();
                        }))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe();
    }

    @PreDestroy
    public void close() {
        this.subscription.dispose();
    }

    @Override
    public Mono<Void> sendNotification(Tenant tenant, Notification notification) {
        // TODO from application/admin only
        if (StringUtils.isBlank(notification.getTo())) {
            // The old map filed it under the key `null`, where nobody ever read it.
            log.warn("Notification without a recipient ignored");
            return Mono.empty();
        }
        if (notification.getLink() != null && !isConsolePath(notification.getLink())) {
            // The value is not logged: it is the sender's content.
            log.warn("Notification link dropped: not a path of the console");
            notification.setLink(null);
        }
        return this.inbox.append(tenant.getId(), notification, INBOX_DEPTH)
                .flatMap(seq -> this.bus.publish(CHANNEL, seq + ":" + notification.getTo())
                        // The notification is in the inbox: a broken channel does not fail the send.
                        .onErrorResume(e -> {
                            log.warn("Notification {} stored but not broadcast: {}", seq, e.getMessage());
                            return Mono.empty();
                        }))
                .then();
    }

    /**
     * Whether {@code link} stays inside the organization once the console puts its prefix before it:
     * one leading {@code /}, so no scheme and no other host, and no way up.
     */
    static boolean isConsolePath(String link) {
        if (link.length() > MAX_LINK_LENGTH || !link.startsWith("/") || link.startsWith("//")
                || link.indexOf('\\') >= 0 || link.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        String path = link.split("[?#]", 2)[0];
        return Arrays.stream(path.split("/")).noneMatch(segment -> DOT_SEGMENT.matcher(segment).matches());
    }

    /** A channel message: push the notification if a local websocket is waiting for its recipient. */
    private Mono<Void> deliver(String payload) {
        int colon = payload.indexOf(':');
        if (colon <= 0) {
            return Mono.empty(); // RESYNC or unreadable message: nothing to catch up, the inbox is authoritative
        }
        String recipient = payload.substring(colon + 1);
        Local local = this.locals.get(recipient);
        if (local == null) {
            return Mono.empty();
        }
        long seq;
        try {
            seq = Long.parseLong(payload.substring(0, colon));
        } catch (NumberFormatException e) {
            return Mono.empty();
        }
        return this.inbox.find(seq)
                .doOnNext(notification -> local.sink.tryEmitNext(notification))
                .then();
    }

    @Override
    public Flux<Notification> streamNotificationsByUser(Tenant tenant, String userId) {
        return Flux.defer(() -> {
            Local local = this.locals.compute(userId, (k, existing) -> {
                Local value = existing == null ? new Local() : existing;
                value.subscribers.incrementAndGet();
                return value;
            });
            return local.sink.asFlux()
                    .doFinally(signal -> this.locals.computeIfPresent(userId,
                            (k, value) -> value.subscribers.decrementAndGet() <= 0 ? null : value));
        });
    }

    /** The number of recipients that have an open websocket on this replica. Visible for tests. */
    int localRecipients() {
        return this.locals.size();
    }

    @Override
    public Flux<Notification> findNotificationsByUser(Tenant tenant, String userId, int size) {
        return this.inbox.latest(userId, size);
    }
}
