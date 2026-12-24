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
 * Seals at startup the contact passwords written IN CLEAR in subscription tickets before
 * 2026-10-19 ({@code details.contact.password}, {@link SubscriptionTicketSecrets}).
 *
 * <p><b>Why seal and not erase</b>: an open ticket is still waiting for its tenant to be created,
 * which needs the password; erasing it would force the administrator to recreate the request. Liquibase
 * cannot seal (the key comes from the application's vault, not the database): hence a processing at
 * startup, like {@code IdentityProviderSecretSealing}. Closed tickets no longer carry any
 * ({@code ActionManager} erases it at user creation); if any remain, they are sealed too.</p>
 *
 * <p>Idempotent: an already sealed value is not touched, and each row is only rewritten if it
 * still carries the JSON read ({@code where details = :old}) — two replicas starting together do not seal
 * twice, a concurrent write is not overwritten. Only logs COUNTS, never a
 * value. Without a vault (module off), does nothing.</p>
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
                        log.info("Subscription ticket passwords sealed at startup: {}", count);
                    }
                },
                error -> log.error("Sealing of the subscription ticket passwords interrupted ({})",
                        error.getClass().getSimpleName()));
    }

    /** Seals the passwords still in clear; returns the number of rows rewritten. */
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
     * The details JSON with {@code contact.password} sealed, or {@code null} if there is nothing to do
     * (no password, already sealed, unreadable JSON — left as is, the ticket read will decide).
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
