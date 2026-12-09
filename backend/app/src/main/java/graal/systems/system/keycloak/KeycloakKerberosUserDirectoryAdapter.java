package graal.systems.system.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import jakarta.ws.rs.NotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which users of a tenant's realm are gone from Keycloak (lot KG2c, daily reconciliation of the managed KDC's users). The
 * realm is read FIRST: a realm that does not answer, or is not found, is an error — never « every user is gone ». Then a
 * user is missing only on a 404 of {@code users/<sub>}; any other failure stops the round for this tenant.
 */
@Slf4j
@Component
public class KeycloakKerberosUserDirectoryAdapter implements KerberosUserDirectoryAdapter {

    private final ObjectProvider<Keycloak> keycloak;

    public KeycloakKerberosUserDirectoryAdapter(ObjectProvider<Keycloak> keycloak) {
        this.keycloak = keycloak;
    }

    @Override
    public Mono<Set<String>> missingUsers(Tenant tenant, Collection<String> subjects) {
        return Blocking.call(() -> {
            Keycloak admin = this.keycloak.getIfAvailable();
            if (admin == null || tenant.getRealm() == null || tenant.getRealm().isBlank()) {
                throw new IllegalStateException("no Keycloak administration client, or the tenant has no realm");
            }
            RealmResource realm = admin.realm(tenant.getRealm());
            // Throws (404 included) when the realm is not there: the round stops, nothing is revoked.
            realm.toRepresentation();
            Set<String> missing = new LinkedHashSet<>();
            for (String subject : subjects) {
                try {
                    realm.users().get(subject).toRepresentation();
                } catch (NotFoundException e) {
                    missing.add(subject);
                }
            }
            return missing;
        });
    }

    /**
     * Revue de DK1 (2026-12-06) : the name of a principal created in advance is the user name of the KEYCLOAK account (what
     * its tokens carry as {@code preferred_username}), never the one of graal's record. One call per subject
     * ({@code users/<sub>}) and, for the broker of the platform administrators, its federated identities — only for the
     * persons a round has to create, never every minute for everyone.
     */
    @Override
    public Mono<Map<String, Account>> accounts(Tenant tenant, Collection<String> subjects) {
        return Blocking.call(() -> {
            Keycloak admin = this.keycloak.getIfAvailable();
            if (admin == null || tenant.getRealm() == null || tenant.getRealm().isBlank()) {
                throw new IllegalStateException("no Keycloak administration client, or the tenant has no realm");
            }
            RealmResource realm = admin.realm(tenant.getRealm());
            realm.toRepresentation();
            Map<String, Account> accounts = new LinkedHashMap<>();
            for (String subject : subjects) {
                UserResource user = realm.users().get(subject);
                UserRepresentation representation;
                try {
                    representation = user.toRepresentation();
                } catch (NotFoundException e) {
                    continue;
                }
                boolean broker = user.getFederatedIdentity().stream()
                        .anyMatch(link -> SharedConstants.ADMIN_IDP_ALIAS.equals(link.getIdentityProvider()));
                accounts.put(subject, new Account(representation.getUsername(), Boolean.TRUE.equals(representation.isEnabled()), broker));
            }
            return accounts;
        });
    }
}
