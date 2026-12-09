package graal.systems.support.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.support.SubscriptionTicketSecrets;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Scelle au démarrage les mots de passe de contact écrits EN CLAIR dans les tickets d'abonnement avant le
 * 2026-10-19 ({@code details.contact.password}, {@link SubscriptionTicketSecrets}).
 *
 * <p><b>Pourquoi sceller et pas effacer</b> : un ticket ouvert attend encore la création de son locataire,
 * qui a besoin du mot de passe ; l'effacer forcerait l'administrateur à recréer la demande. Liquibase ne
 * peut pas sceller (la clé vient du coffre de l'application, pas de la base) : d'où un traitement au
 * démarrage, comme {@code IdentityProviderSecretSealing}. Les tickets fermés n'en portent plus
 * ({@code ActionManager} l'efface à la création de l'utilisateur) ; s'il en reste, ils sont scellés aussi.</p>
 *
 * <p>Idempotent : une valeur déjà scellée n'est pas touchée, et chaque ligne n'est réécrite que si elle
 * porte encore le JSON lu ({@code where details = :old}) — deux répliques qui démarrent ensemble ne scellent
 * pas deux fois, une écriture concurrente n'est pas écrasée. Ne journalise que des COMPTES, jamais une
 * valeur. Sans coffre (module coupé), ne fait rien.</p>
 */
@Slf4j
@Component
public class SubscriptionTicketPasswordSealing {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> tenantSecretStoreProvider;

    public SubscriptionTicketPasswordSealing(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> tenantSecretStoreProvider) {
        this.databaseClient = databaseClient;
        this.tenantSecretStoreProvider = tenantSecretStoreProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sealOnStartup() {
        sealPlaintextPasswords().subscribe(
                count -> {
                    if (count > 0) {
                        log.info("Mots de passe de tickets d'abonnement scellés au démarrage : {}", count);
                    }
                },
                error -> log.error("Scellement des mots de passe des tickets d'abonnement interrompu ({})",
                        error.getClass().getSimpleName()));
    }

    /** Scelle les mots de passe encore en clair ; rend le nombre de lignes réécrites. */
    public Mono<Long> sealPlaintextPasswords() {
        TenantSecretStore store = this.tenantSecretStoreProvider.getIfAvailable();
        if (store == null) {
            return Mono.just(0L);
        }
        return this.databaseClient
                .sql("select id, details from s_support.ticket where details like '%\"password\"%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("details", String.class)})
                .all()
                .concatMap(r -> {
                    String sealed = sealDetails(store, r[1]);
                    if (sealed == null) {
                        return Mono.just(0L);
                    }
                    return this.databaseClient
                            .sql("update s_support.ticket set details = :sealed where id = :id and details = :old")
                            .bind("sealed", sealed)
                            .bind("id", r[0])
                            .bind("old", r[1])
                            .fetch()
                            .rowsUpdated();
                })
                .reduce(0L, Long::sum)
                .switchIfEmpty(Mono.just(0L));
    }

    /**
     * Le JSON des détails avec {@code contact.password} scellé, ou {@code null} s'il n'y a rien à faire
     * (pas de mot de passe, déjà scellé, JSON illisible — laissé tel quel, la lecture du ticket en décidera).
     */
    static String sealDetails(TenantSecretStore store, String details) {
        if (details == null) {
            return null;
        }
        JsonNode root;
        try {
            root = JSON.readTree(details);
        } catch (RuntimeException e) {
            return null;
        }
        JsonNode contact = root == null ? null : root.get("contact");
        if (!(contact instanceof ObjectNode node)) {
            return null;
        }
        JsonNode password = node.get("password");
        if (password == null || !password.isString() || store.isSealed(password.asString())) {
            return null;
        }
        node.put("password", SubscriptionTicketSecrets.sealPassword(store, password.asString()));
        return JSON.writeValueAsString(root);
    }
}
