package graal.systems.system.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.RealmThemeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * F9.11 (2026-10-10) : reporte le theme choisi par le locataire sur SON realm (loginTheme et
 * emailTheme), par le client d'administration de Keycloak. Seul le theme change : le reste du realm
 * n'est pas reecrit (representation partielle). Sans client d'administration : 400 nomme, rien ecrit.
 */
@Slf4j
@Component
public class KeycloakRealmThemeAdapter implements RealmThemeAdapter {

    private final ObjectProvider<Keycloak> keycloak;
    private final String uiClientId;

    public KeycloakRealmThemeAdapter(ObjectProvider<Keycloak> keycloak) {
        this(keycloak, "graal-ui");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KeycloakRealmThemeAdapter(ObjectProvider<Keycloak> keycloak,
                                     @org.springframework.beans.factory.annotation.Value("${keycloak.ui-client-id:}") String uiClientId) {
        this.keycloak = keycloak;
        this.uiClientId = uiClientId == null || uiClientId.isBlank() ? "graal-ui" : uiClientId;
    }

    @Override
    public Mono<Void> applyCustomDomain(Tenant tenant, String oldDomain, String newDomain) {
        return Mono.fromRunnable(() -> {
                    Keycloak admin = this.keycloak.getIfAvailable();
                    if (admin == null || tenant.getRealm() == null) {
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                    try {
                        RealmResource realm = admin.realms().realm(tenant.getRealm());
                        var client = realm.clients().findByClientId(this.uiClientId).stream().findFirst()
                                .orElseThrow(() -> new IllegalStateException("client " + this.uiClientId + " absent du realm"));
                        java.util.List<String> redirects = new java.util.ArrayList<>(client.getRedirectUris() == null ? java.util.List.of() : client.getRedirectUris());
                        java.util.List<String> origins = new java.util.ArrayList<>(client.getWebOrigins() == null ? java.util.List.of() : client.getWebOrigins());
                        if (oldDomain != null) {
                            redirects.remove("https://" + oldDomain + "/*");
                            origins.remove("https://" + oldDomain);
                        }
                        if (newDomain != null) {
                            if (!redirects.contains("https://" + newDomain + "/*")) {
                                redirects.add("https://" + newDomain + "/*");
                            }
                            if (!origins.contains("https://" + newDomain)) {
                                origins.add("https://" + newDomain);
                            }
                        }
                        client.setRedirectUris(redirects);
                        client.setWebOrigins(origins);
                        realm.clients().get(client.getId()).update(client);
                    } catch (RuntimeException e) {
                        log.error("Domaine {} non admis par le realm du locataire {} ({})", newDomain, tenant.getId(), e.getClass().getSimpleName());
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    @Override
    public Mono<Void> applyLoginTheme(Tenant tenant, String theme) {
        return Mono.fromRunnable(() -> {
                    Keycloak admin = this.keycloak.getIfAvailable();
                    if (admin == null || tenant.getRealm() == null) {
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                    try {
                        RealmResource realm = admin.realms().realm(tenant.getRealm());
                        RealmRepresentation partial = new RealmRepresentation();
                        partial.setLoginTheme(theme);
                        partial.setEmailTheme(theme);
                        realm.update(partial);
                    } catch (RuntimeException e) {
                        log.error("Theme {} non pose sur le realm du locataire {} ({})", theme, tenant.getId(), e.getClass().getSimpleName());
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }
}
