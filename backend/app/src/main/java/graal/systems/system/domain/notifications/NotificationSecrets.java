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
 * Le secret de signature des webhooks d'un job ou d'un workflow (2026-10-19, chantier P2 « alertes
 * produit »), sur le modèle de celui des déclencheurs ({@code TriggerManager}, ADR 0046) :
 * <ul>
 *   <li>32 octets aléatoires en hexadécimal, générés CÔTÉ SERVEUR à la première écriture d'une
 *   notification {@code webhook} (création ou PATCH du job), avec son {@code id} ;</li>
 *   <li>scellés par le coffre du locataire (ADR 0015) dans {@code s_system.notification_secret}, jamais
 *   dans le JSON du job ; un {@code secret} envoyé par le client est ignoré ;</li>
 *   <li>rendus UNE fois, dans la réponse de l'écriture qui les a créés ({@link #reveal}) ;</li>
 *   <li>un {@code id} inconnu de la source (copié d'un autre job, inventé) vaut une notification
 *   NOUVELLE : nouvel {@code id}, nouveau secret — un job ne signe jamais avec le secret d'un autre ;</li>
 *   <li>une notification retirée perd son secret.</li>
 * </ul>
 * Le type {@code ai} (Azure Log Analytics) n'a jamais été implémenté : {@link #refuseUnsupported} rend
 * 501 {@code feature_disabled}.
 */
@Slf4j
@Service
public class NotificationSecrets {

    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";
    /** Le nom de la fonction coupée, dans le message du 501. */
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

    static String secretKey(String notificationId) {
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

    /** 501 {@code feature_disabled} si une notification est d'un type jamais implémenté ({@code ai}). */
    public static Mono<Void> refuseUnsupported(Notifications notifications) {
        return all(notifications).stream().anyMatch(AiNotification.class::isInstance)
                ? Mono.error(new FeatureDisabledException(AI_FEATURE))
                : Mono.empty();
    }

    /**
     * À appeler AVANT d'écrire le job ou le workflow : pose les {@code id}, génère et scelle les secrets
     * des webhooks nouveaux, efface tout {@code secret} venu du client, oublie ceux des webhooks retirés.
     *
     * @return les secrets en clair à rendre une fois ({@code id} → secret), vide s'il n'y en a pas
     */
    public Mono<Map<String, String>> prepare(Tenant tenant, String kind, String sourceId, Notifications previous, Notifications next) {
        List<WebHookNotification> hooks = webhooks(next);
        hooks.forEach(h -> h.setSecret(null));
        // Un webhook d'avant le 2026-10-19 (sans id) que l'écriture renvoie TEL QUEL reste sans id ni secret :
        // sinon une écriture sans rapport (planification, description) lui créerait un secret que personne ne
        // verrait (la réponse de cette écriture n'est pas lue pour cela) et ses alertes deviendraient
        // invérifiables. Il se signe en le retirant puis en l'ajoutant de nouveau.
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

    /** Ce qui identifie un webhook sans id : sa destination et sa méthode. */
    static String fingerprint(WebHookNotification hook) {
        return StringUtils.defaultString(hook.getUrl()) + " " + StringUtils.defaultString(hook.getMethod(), "POST").toUpperCase(java.util.Locale.ROOT);
    }

    /** Oublie tous les secrets d'une source (job ou workflow supprimé). */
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

    /** Efface tout {@code secret} venu du client : il ne s'écrit jamais dans le JSON du job. */
    public static void strip(Notifications notifications) {
        webhooks(notifications).forEach(h -> h.setSecret(null));
    }

    /** Pose les secrets créés sur les notifications de la RÉPONSE (jamais avant l'écriture). */
    public static <T> T reveal(T owner, Notifications notifications, Map<String, String> created) {
        if (created != null && !created.isEmpty()) {
            webhooks(notifications).forEach(h -> h.setSecret(created.get(h.getId())));
        }
        return owner;
    }

    /** Le secret en clair d'une notification, s'il existe (sinon vide : webhook d'avant le 2026-10-19). */
    public Mono<String> open(Tenant tenant, String notificationId) {
        if (StringUtils.isBlank(notificationId)) {
            return Mono.empty();
        }
        return this.repository.sealedSecret(tenant.getId(), notificationId)
                .flatMap(sealed -> Mono.fromCallable(() -> this.secretStore.open(tenant, secretKey(notificationId), sealed))
                        .subscribeOn(Schedulers.boundedElastic()));
    }
}
