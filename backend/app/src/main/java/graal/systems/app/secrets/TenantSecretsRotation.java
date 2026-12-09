package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.jdbc.cluster.LeaderElection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * <strong>La rotation de la racine du coffre des locataires</strong> (ADR 0039, 2026-10-10) : relit
 * chaque valeur scellee de la base et la reprend sous la racine COURANTE — re-enveloppement de la cle
 * de donnees pour une valeur {@code enc:v2:} d'une racine precedente, rescellement complet pour une
 * valeur {@code enc:v1:} — puis dit combien de valeurs portent encore chaque racine. Quand plus aucune
 * ne porte l'ancienne, elle se retire de {@code GRAAL_SECRETS_PREVIOUS_SALT_KEYS}.
 *
 * <h2>Ou vivent les valeurs scellees (et leur donnee associee AES-GCM)</h2>
 * <table>
 *   <tr><td>{@code s_tenant.tenant.metadata}</td><td>objet JSON ; cle = le nom de la metadonnee</td></tr>
 *   <tr><td>{@code s_iam.identity_provider.client_secret}</td><td>{@code identity-provider:<id>:client_secret}</td></tr>
 *   <tr><td>{@code s_iam.identity.secret}</td><td>{@code identity:<id>}</td></tr>
 *   <tr><td>{@code s_system.secret.data}</td><td>{@code secret/<id>}</td></tr>
 *   <tr><td>{@code s_system.infrastructure.target}</td><td>champ {@code kubeconfig} ; {@code kubeconfig:infrastructure:<id>}</td></tr>
 *   <tr><td>{@code s_system.device.target}</td><td>champ {@code kubeconfig} ; {@code kubeconfig:device:<id>}</td></tr>
 *   <tr><td>{@code s_system.secret_store.credentials}</td><td>{@code secret-store:<locataire>:credentials} (ADR 0095)</td></tr>
 *   <tr><td>{@code s_system.infrastructure.metadata}</td><td>objet JSON ; {@code infrastructure:<id>:metadata:<cle>}, scelle
 *       sous le locataire de la ligne, {@code graal-admin} pour une infrastructure globale (2026-10-30)</td></tr>
 *   <tr><td>{@code s_system.infrastructure_tenant_configuration.metadata}</td><td>objet JSON ;
 *       {@code infrastructure-tenant-configuration:<id>:metadata:<cle>}, scelle sous le locataire de la ligne (2026-10-31)</td></tr>
 * </table>
 * Une nouvelle colonne scellee DOIT avoir sa ligne ici ({@code TenantSecretsRotationContextTest} les
 * parcourt toutes).
 *
 * <h2>Surete</h2>
 * <ul>
 *   <li>Chaque ecriture est CONDITIONNELLE ({@code where <colonne> = :ancienne}) : une ecriture
 *       concurrente gagne, la valeur sera reprise au passage suivant ; rejouer est sans effet.</li>
 *   <li>Une valeur illisible (racine inconnue, valeur corrompue) n'arrete pas la rotation : elle est
 *       comptee en {@code failed} et nommee (table, ligne) dans le journal — jamais sa valeur.</li>
 *   <li>Au demarrage, sur la replique LEADER seulement (meme election que le suivi des runs), et
 *       seulement si {@code graal.secrets.rotation.on-startup} ({@code true} par defaut).</li>
 * </ul>
 */
@Slf4j
@Component
public class TenantSecretsRotation {

    /** Une colonne qui porte une valeur scellee : {@code null} pour {@code jsonField} = la colonne elle-meme. */
    record Location(String table, String column, String jsonField, Function<String[], String> aad) {
    }

    /** idRow = {id, tenant_id}. */
    static final List<Location> LOCATIONS = List.of(
            new Location("s_iam.identity_provider", "client_secret", null, row -> "identity-provider:" + row[0] + ":client_secret"),
            new Location("s_iam.identity", "secret", null, row -> "identity:" + row[0]),
            new Location("s_system.secret", "data", null, row -> "secret/" + row[0]),
            new Location("s_system.infrastructure", "target", "kubeconfig", row -> "kubeconfig:infrastructure:" + row[0]),
            new Location("s_system.device", "target", "kubeconfig", row -> "kubeconfig:device:" + row[0]),
            // ADR 0095 : les identifiants du coffre externe d'un locataire (id = tenant_id).
            new Location("s_system.secret_store", "credentials", null, row -> "secret-store:" + row[1] + ":credentials"));

    /** Le bilan d'un passage (ou d'un etat, sans ecriture). */
    public record Report(String currentKeyId, List<String> knownKeyIds, Map<String, Long> valuesByKeyId,
                         long resealed, long failed, boolean complete) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> stores;
    private final ObjectProvider<LeaderElection> leaderElection;
    private final boolean onStartup;
    private final AtomicBoolean running = new AtomicBoolean();

    public TenantSecretsRotation(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> stores,
                                 ObjectProvider<LeaderElection> leaderElection,
                                 @Value("${graal.secrets.rotation.on-startup:true}") boolean onStartup) {
        this.databaseClient = databaseClient;
        this.stores = stores;
        this.leaderElection = leaderElection;
        this.onStartup = onStartup;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void rotateOnStartup() {
        LeaderElection election = this.leaderElection.getIfAvailable();
        if (!this.onStartup || (election != null && !election.isLeader())) {
            return;
        }
        rotate().subscribe(
                report -> {
                    if (report.resealed() > 0 || report.failed() > 0) {
                        log.info("Coffre des locataires : {} valeur(s) reprise(s) sous la racine {}, {} illisible(s) ; reste par racine : {}",
                                report.resealed(), report.currentKeyId(), report.failed(), report.valuesByKeyId());
                    }
                },
                error -> log.error("Rotation du coffre des locataires interrompue ({})", error.getClass().getSimpleName()));
    }

    /** L'etat sans rien ecrire : combien de valeurs portent chaque racine. */
    public Mono<Report> status() {
        return pass(false);
    }

    /** Reprend toutes les valeurs qui ne sont pas sous la racine courante, puis rend l'etat. */
    public Mono<Report> rotate() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.error(new IllegalStateException("une rotation est deja en cours sur cette replique"));
        }
        return pass(true).doFinally(signal -> this.running.set(false));
    }

    private Mono<Report> pass(boolean write) {
        TenantSecretStore store = this.stores.getIfAvailable();
        if (store == null) {
            return Mono.just(new Report(null, List.of(), Map.of(), 0, 0, true));
        }
        Map<String, Long> byKid = new TreeMap<>();
        long[] resealed = {0};
        long[] failed = {0};
        Flux<Void> work = Flux.concat(
                tenants(store, write, byKid, resealed, failed),
                infrastructureMetadata(store, write, byKid, resealed, failed, "s_system.infrastructure", "infrastructure:"),
                infrastructureMetadata(store, write, byKid, resealed, failed, "s_system.infrastructure_tenant_configuration",
                        "infrastructure-tenant-configuration:"),
                Flux.fromIterable(LOCATIONS).concatMap(location -> location(store, location, write, byKid, resealed, failed)));
        return work.then(Mono.fromCallable(() -> {
            String current = store instanceof graal.systems.vault.RoutingTenantSecretStore routing ? routing.currentKeyId() : null;
            List<String> known = new ArrayList<>(byKid.keySet());
            boolean complete = current != null && byKid.keySet().stream().allMatch(current::equals) && failed[0] == 0;
            return new Report(current, known, Map.copyOf(byKid), resealed[0], failed[0], complete);
        }));
    }

    private Flux<Void> tenants(TenantSecretStore store, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return this.databaseClient.sql("select id, metadata from s_tenant.tenant where metadata like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("metadata", String.class)})
                .all()
                .concatMap(row -> {
                    try {
                        JsonNode node = JSON.readTree(row[1]);
                        if (!(node instanceof ObjectNode object)) {
                            return Mono.<Void>empty();
                        }
                        boolean changed = false;
                        for (String field : new ArrayList<>(object.propertyNames())) {
                            JsonNode value = object.get(field);
                            if (value == null || !value.isString() || !store.isSealed(value.asString())) {
                                continue;
                            }
                            String next = reseal(store, write, tenant(row[0]), field, value.asString(), "s_tenant.tenant", row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        String json = JSON.writeValueAsString(object);
                        return update("update s_tenant.tenant set metadata = :next where id = :id and metadata = :old", row[0], json, row[1],
                                countDiff(object, row[1], store), resealed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation : metadonnees du locataire {} illisibles ({})", row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    /**
     * Les metadonnees secretes d'une infrastructure (2026-10-30) : un objet JSON comme celles d'un locataire,
     * mais la donnee associee nomme la ligne ET la cle — meme format que
     * {@code graal.systems.system.storage.job.jdbc.InfrastructureMetadataSecrets#key} — et une infrastructure
     * GLOBALE (sans locataire) est scellee sous {@link graal.systems.core.SharedConstants#ADMIN_TENANT}.
     */
    private Flux<Void> infrastructureMetadata(TenantSecretStore store, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed,
                                              String table, String keyPrefix) {
        return this.databaseClient.sql("select id, tenant_id, metadata from " + table + " where metadata like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("metadata", String.class)})
                .all()
                .concatMap(row -> {
                    try {
                        JsonNode node = JSON.readTree(row[2]);
                        if (!(node instanceof ObjectNode object)) {
                            return Mono.<Void>empty();
                        }
                        Tenant owner = tenant(row[1] == null || row[1].isBlank() ? graal.systems.core.SharedConstants.ADMIN_TENANT : row[1]);
                        boolean changed = false;
                        for (String field : new ArrayList<>(object.propertyNames())) {
                            JsonNode value = object.get(field);
                            if (value == null || !value.isString() || !store.isSealed(value.asString())) {
                                continue;
                            }
                            String next = reseal(store, write, owner, keyPrefix + row[0] + ":metadata:" + field, value.asString(),
                                    table, row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        return update("update " + table + " set metadata = :next where id = :id and metadata = :old", row[0],
                                JSON.writeValueAsString(object), row[2], countDiff(object, row[2], store), resealed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation : metadonnees de {} {} illisibles ({})", table, row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    private Flux<Void> location(TenantSecretStore store, Location location, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return this.databaseClient.sql("select id, tenant_id, " + location.column() + " as v from " + location.table()
                        + " where " + location.column() + " like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("v", String.class)})
                .all()
                .concatMap(row -> {
                    if (row[1] == null || row[1].isBlank()) {
                        return Mono.<Void>empty();
                    }
                    try {
                        String key = location.aad().apply(row);
                        String next;
                        if (location.jsonField() == null) {
                            if (!store.isSealed(row[2])) {
                                return Mono.<Void>empty();
                            }
                            next = reseal(store, write, tenant(row[1]), key, row[2], location.table(), row[0], byKid, failed);
                        } else {
                            JsonNode node = JSON.readTree(row[2]);
                            if (!(node instanceof ObjectNode object) || !object.path(location.jsonField()).isString()
                                    || !store.isSealed(object.get(location.jsonField()).asString())) {
                                return Mono.<Void>empty();
                            }
                            String stored = object.get(location.jsonField()).asString();
                            String value = reseal(store, write, tenant(row[1]), key, stored, location.table(), row[0], byKid, failed);
                            if (value.equals(stored)) {
                                return Mono.<Void>empty();
                            }
                            object.put(location.jsonField(), value);
                            next = JSON.writeValueAsString(object);
                        }
                        if (next.equals(row[2])) {
                            return Mono.<Void>empty();
                        }
                        return update("update " + location.table() + " set " + location.column() + " = :next where id = :id and "
                                + location.column() + " = :old", row[0], next, row[2], 1, resealed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation : {} {} illisible ({})", location.table(), row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    /** La valeur reprise (si {@code write}) et comptee sous la racine qu'elle porte APRES ce passage. */
    private static String reseal(TenantSecretStore store, boolean write, Tenant tenant, String key, String stored,
                                 String table, String id, Map<String, Long> byKid, long[] failed) {
        String next = stored;
        if (write && store.needsResealing(stored)) {
            try {
                next = store.reseal(tenant, key, stored);
            } catch (RuntimeException e) {
                failed[0]++;
                log.error("Rotation : {} {} ({}) non repris ({})", table, id, key, e.getClass().getSimpleName());
            }
        }
        String kid = store.keyIdOf(next);
        if (kid != null) {
            byKid.merge(kid, 1L, Long::sum);
        }
        return next;
    }

    private static long countDiff(ObjectNode next, String old, TenantSecretStore store) {
        JsonNode before = JSON.readTree(old);
        long count = 0;
        for (String field : next.propertyNames()) {
            JsonNode value = next.get(field);
            if (value != null && value.isString() && store.isSealed(value.asString())
                    && !value.equals(before.get(field))) {
                count++;
            }
        }
        return count;
    }

    private Mono<Void> update(String sql, String id, String next, String old, long values, long[] resealed) {
        return this.databaseClient.sql(sql).bind("next", next).bind("id", id).bind("old", old)
                .fetch().rowsUpdated()
                .doOnNext(rows -> {
                    if (rows > 0) {
                        resealed[0] += values;
                    }
                })
                .then();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }
}
