// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.AiNotification;
import graal.systems.system.Notification;
import graal.systems.system.Notifications;
import graal.systems.system.WebHookNotification;
import graal.systems.system.adapter.NotificationDeliveryRepositoryAdapter;
import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The webhook signing secret of a job or a workflow (2026-10-19, P2 workstream "product
 * alerts"), on the model of that of triggers ({@code TriggerManager}, ADR 0046):
 * <ul>
 *   <li>32 random bytes in hexadecimal, generated SERVER-SIDE on the first write of a
 *   {@code webhook} notification (job creation or PATCH), with its {@code id};</li>
 *   <li>sealed by the tenant's vault (ADR 0015) in {@code s_system.notification_secret}, never
 *   in the job's JSON; a {@code secret} sent by the client is ignored;</li>
 *   <li>returned ONCE, in the response of the write that created them ({@link #reveal});</li>
 *   <li>an {@code id} unknown to the source (copied from another job, made up) counts as a NEW
 *   notification: new {@code id}, new secret — a job never signs with another's secret;</li>
 *   <li>a removed notification loses its secret.</li>
 * </ul>
 * The {@code ai} type (Azure Log Analytics) was never implemented: {@link #refuseUnsupported} returns
 * 501 {@code feature_disabled}.
 */
@Slf4j
@Service
public class NotificationSecrets {

    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";
    /** The name of the disabled feature, in the 501 message. */
    public static final String AI_FEATURE = "notifications.ai";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final NotificationDeliveryRepositoryAdapter repository;
    private final TenantSecretStore secretStore;
    private final InstantFactory instantFactory;

    @Autowired
    public NotificationSecrets(@Lazy NotificationDeliveryRepositoryAdapter repository, @Lazy TenantSecretStore secretStore,
                               InstantFactory instantFactory) {
        this.repository = repository;
        this.secretStore = secretStore;
        this.instantFactory = instantFactory;
    }

    public static String secretKey(String notificationId) {
        return "notification:" + notificationId + ":secret";
    }

    static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static List<Notification> all(Notifications notifications) {
        List<Notification> out = new ArrayList<>();
        if (notifications != null) {
            for (List<Notification> list : java.util.Arrays.asList(notifications.getOnStart(), notifications.getOnSuccess(), notifications.getOnFailure(),
                    notifications.getOnAlert())) {
                if (list != null) {
                    list.stream().filter(Objects::nonNull).forEach(out::add);
                }
            }
        }
        return out;
    }

    public static List<WebHookNotification> webhooks(Notifications notifications) {
        return all(notifications).stream()
                .filter(WebHookNotification.class::isInstance)
                .map(WebHookNotification.class::cast)
                .toList();
    }

    /** 501 {@code feature_disabled} if a notification is of a type never implemented ({@code ai}). */
    public static Mono<Void> refuseUnsupported(Notifications notifications) {
        return all(notifications).stream().anyMatch(AiNotification.class::isInstance)
                ? Mono.error(new FeatureDisabledException(AI_FEATURE))
                : Mono.empty();
    }

    /**
     * To be called BEFORE writing the job or the workflow: sets the {@code id}s, generates and seals the secrets
     * of new webhooks, erases any {@code secret} coming from the client, forgets those of removed webhooks.
     *
     * @return the clear-text secrets to return once ({@code id} → secret), empty if there are none
     */
    public Mono<Map<String, String>> prepare(Tenant tenant, String kind, String sourceId, Notifications previous, Notifications next) {
        List<WebHookNotification> hooks = webhooks(next);
        hooks.forEach(h -> h.setSecret(null));
        // A webhook from before 2026-10-19 (without an id) that the write sends back AS IS stays without id or secret:
        // otherwise an unrelated write (schedule, description) would create for it a secret that nobody would
        // see (the response of that write is not read for that) and its alerts would become
        // unverifiable. It is signed by removing it and then adding it again.
        List<String> legacy = webhooks(previous).stream()
                .filter(h -> StringUtils.isBlank(h.getId()))
                .map(NotificationSecrets::fingerprint)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        return this.repository.secretIds(tenant.getId(), kind, sourceId).collectList()
                .flatMap(known -> {
                    Set<String> knownIds = new HashSet<>(known);
                    Map<String, String> created = new LinkedHashMap<>();
                    for (WebHookNotification hook : hooks) {
                        if (StringUtils.isBlank(hook.getId()) && legacy.remove(fingerprint(hook))) {
                            continue;
                        }
                        if (StringUtils.isBlank(hook.getId()) || !knownIds.contains(hook.getId())) {
                            String id = UUID.randomUUID().toString();
                            hook.setId(id);
                            created.put(id, newSecret());
                        }
                    }
                    Set<String> kept = new HashSet<>();
                    hooks.stream().map(WebHookNotification::getId).filter(Objects::nonNull).forEach(kept::add);
                    List<String> removed = known.stream().filter(id -> !kept.contains(id)).toList();
                    return Flux.fromIterable(created.entrySet())
                            .concatMap(e -> Mono.fromCallable(() -> this.secretStore.seal(tenant, secretKey(e.getKey()), e.getValue()))
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .flatMap(sealed -> this.repository.saveSecret(tenant.getId(), kind, sourceId, e.getKey(), sealed,
                                            this.instantFactory.now())))
                            .then(forget(tenant, kind, sourceId, kept, removed))
                            .thenReturn(created);
                });
    }

    /** What identifies a webhook without an id: its destination and its method. */
    static String fingerprint(WebHookNotification hook) {
        return StringUtils.defaultString(hook.getUrl()) + " " + StringUtils.defaultString(hook.getMethod(), "POST").toUpperCase(java.util.Locale.ROOT);
    }

    /** Forgets all the secrets of a source (deleted job or workflow). */
    public Mono<Void> forgetAll(Tenant tenant, String kind, String sourceId) {
        return this.repository.secretIds(tenant.getId(), kind, sourceId).collectList()
                .flatMap(known -> forget(tenant, kind, sourceId, Set.of(), known));
    }

    private Mono<Void> forget(Tenant tenant, String kind, String sourceId, Set<String> kept, List<String> removed) {
        if (removed.isEmpty()) {
            return Mono.empty();
        }
        return Mono.fromRunnable(() -> removed.forEach(id -> this.secretStore.forget(tenant, secretKey(id))))
                .subscribeOn(Schedulers.boundedElastic())
                .then(this.repository.forgetSecretsExcept(tenant.getId(), kind, sourceId, kept));
    }

    /** Erases any {@code secret} coming from the client: it is never written into the job's JSON. */
    public static void strip(Notifications notifications) {
        webhooks(notifications).forEach(h -> h.setSecret(null));
    }

    /** Puts the created secrets on the notifications of the RESPONSE (never before the write). */
    public static <T> T reveal(T owner, Notifications notifications, Map<String, String> created) {
        if (created != null && !created.isEmpty()) {
            webhooks(notifications).forEach(h -> h.setSecret(created.get(h.getId())));
        }
        return owner;
    }

    /** The clear-text secret of a notification, if it exists (otherwise empty: webhook from before 2026-10-19). */
    public Mono<String> open(Tenant tenant, String notificationId) {
        if (StringUtils.isBlank(notificationId)) {
            return Mono.empty();
        }
        return this.repository.sealedSecret(tenant.getId(), notificationId)
                .flatMap(sealed -> Mono.fromCallable(() -> this.secretStore.open(tenant, secretKey(notificationId), sealed))
                        .subscribeOn(Schedulers.boundedElastic()));
    }
}
