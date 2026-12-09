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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Les notifications d'un utilisateur : sa boîte ({@code GET /notifications}) et le flux poussé sur
 * son websocket ({@code /push}).
 *
 * <h2>Ce qui a changé (audit R3.6, deux répliques)</h2>
 * <p>La boîte ET les flux vivaient dans deux {@code static HashMap} du processus : perdus au
 * redémarrage, non partagés entre répliques — une notification envoyée à la réplique A n'existait
 * ni pour le {@code GET} servi par B, ni pour le websocket ouvert sur B. Et une {@code HashMap}
 * écrite par plusieurs fils sans verrou.</p>
 * <ul>
 *   <li>la boîte est en base ({@link NotificationInboxAdapter}, {@code s_notification.notification}),
 *       toujours bornée aux {@link #MAX_NOTIFICATIONS_PAR_UTILISATEUR} plus récentes ;</li>
 *   <li>l'envoi publie le NUMÉRO de la notification sur le canal {@link #CHANNEL}
 *       ({@link ReplicaBus} : {@code NOTIFY} PostgreSQL). Chaque réplique l'écoute, et celle qui
 *       tient un websocket ouvert pour le destinataire relit la notification et la pousse. La
 *       réplique émettrice reçoit son propre message par le même chemin ;</li>
 *   <li>les flux locaux sont comptés par destinataire et retirés quand le dernier websocket se ferme :
 *       la table ne grossit plus avec chaque utilisateur jamais connecté.</li>
 * </ul>
 *
 * <p>Limite assumée : une notification publiée pendant que la réplique du websocket n'écoute pas
 * (base coupée) n'est pas poussée — elle reste dans la boîte, lue au prochain {@code GET}.</p>
 */
@Slf4j
@Service
public class NotificationManager implements NotificationManagerInputPort {

    /** Le canal de diffusion entre répliques : {@code <seq>:<destinataire>}. */
    public static final String CHANNEL = "graal_notification";

    /** Profondeur de la boite par destinataire. Le plafond de dix est hérité, arbitraire. */
    static final int MAX_NOTIFICATIONS_PAR_UTILISATEUR = 10;

    private final NotificationInboxAdapter inbox;
    private final ReplicaBus bus;
    private final Map<String, Local> locals = new ConcurrentHashMap<>();
    private final Disposable subscription;

    /** Les websockets ouverts SUR CETTE RÉPLIQUE pour un destinataire. */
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
                            log.warn("Notification {} non poussée : {}", payload, e.getMessage());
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
            // L'ancienne map la rangeait sous la clé `null`, où personne ne la lisait jamais.
            log.warn("Notification sans destinataire ignorée");
            return Mono.empty();
        }
        return this.inbox.append(tenant.getId(), notification, MAX_NOTIFICATIONS_PAR_UTILISATEUR)
                .flatMap(seq -> this.bus.publish(CHANNEL, seq + ":" + notification.getTo())
                        // La notification est en boîte : un canal en panne ne fait pas échouer l'envoi.
                        .onErrorResume(e -> {
                            log.warn("Notification {} rangée mais non diffusée : {}", seq, e.getMessage());
                            return Mono.empty();
                        }))
                .then();
    }

    /** Un message du canal : pousser la notification si un websocket local attend son destinataire. */
    private Mono<Void> deliver(String payload) {
        int colon = payload.indexOf(':');
        if (colon <= 0) {
            return Mono.empty(); // RESYNC ou message illisible : rien à rattraper, la boîte fait foi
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

    /** Le nombre de destinataires qui ont un websocket ouvert sur cette réplique. Visible pour les tests. */
    int localRecipients() {
        return this.locals.size();
    }

    @Override
    public Flux<Notification> findNotificationsByUser(Tenant tenant, String userId) {
        return this.inbox.latest(userId, MAX_NOTIFICATIONS_PAR_UTILISATEUR);
    }
}
