package graal.systems.iam.keycloak;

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

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteIdentityRegistryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.ProtocolMapperRepresentation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.core.Response;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KeycloakRemoteIdentityRegistryAdapter implements RemoteIdentityRegistryAdapter {

    private final Keycloak keycloakAdminClient;

    @Override
    public Mono<Identity> createIdentity(Tenant tenant, Identity identity) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Create identity {} on {}/{}", identity.getName(), tenant.getName(), tenant.getId());
                    try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().create(mapToClientRepresentation(tenant, identity))) {
                        if (response.getStatus() != 201) {
                            log.error("Can not create identity {} on {}/{}, got {} ({})", identity.getName(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), response.getEntity());
                            throw StandardErrorCodes.IDENTITY_CREATION_FAILED.wrapAsException(identity.getName());
                        }
                        ClientRepresentation clientRepresentation = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(identity.getId()).get(0);
                        ClientResource clientResource = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(clientRepresentation.getId());
                        identity.setRemoteIdentityId(clientRepresentation.getId());
                        identity.setSecret(clientResource.getSecret().getValue());
                        return identity;
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> deleteIdentity(Tenant tenant, Identity identity) {
        return Mono
                .fromCallable(() -> {
                    try {
                        // A remote identity id has been specified...
                        if (!StringUtils.isEmpty(identity.getRemoteIdentityId())) {
                            this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(identity.getRemoteIdentityId()).remove();
                        } else {
                            // no remote identity id, try by client_id
                            List<ClientRepresentation> clients = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(identity.getId());
                            clients = clients.stream().filter(u -> u.getClientId().equalsIgnoreCase(identity.getId())).toList();
                            if (clients != null && clients.size() == 1) {
                                this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(clients.get(0).getId()).remove();
                            } else if (clients == null || clients.isEmpty()) {
                                log.warn("Identité {} absente de Keycloak ({}/{}) : déjà supprimée, la suppression continue",
                                        identity.getId(), tenant.getName(), tenant.getId());
                            } else {
                                log.warn("Can not delete client {}/{} on {}/{}, {} clients match", identity.getId(), identity.getName(), tenant.getName(), tenant.getId(), clients.size());
                                throw StandardErrorCodes.IDENTITY_DELETION_FAILED.wrapAsException(identity.getId());
                            }
                        }
                        return true;
                    } catch (ClientErrorException e) {
                        Response response = e.getResponse();
                        if (response != null && response.getStatus() == 404) {
                            log.warn("Identité {} absente de Keycloak ({}/{}) : déjà supprimée, la suppression continue",
                                    identity.getId(), tenant.getName(), tenant.getId());
                            return true;
                        }
                        log.error("Can not delete client {}/{} on {}/{}, got {} ({})", identity.getId(), identity.getName(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), response.getEntity());
                        throw StandardErrorCodes.IDENTITY_DELETION_FAILED.wrapAsException(identity.getId());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                // Un 404 de l'administration Keycloak, nu ou enveloppé par resteasy : déjà absent, l'objectif est
                // atteint (2026-10-05, même règle que les applications) — sinon la ressource ne se supprime plus jamais.
                .onErrorResume(KeycloakRemoteApplicationRegistryAdapter::isNotFound, e -> {
                    log.warn("Identité {} absent(e) de Keycloak ({}/{}) : déjà supprimé(e), la suppression continue",
                            identity.getId(), tenant.getName(), tenant.getId());
                    return Mono.just(true);
                })
                .then();
    }

    /** Le client Keycloak d'une identité : par {@code remoteIdentityId} s'il est connu, sinon par son {@code clientId} (= id de l'identité). */
    private String clientUuid(Tenant tenant, Identity identity) {
        String clientUuid = identity.getRemoteIdentityId();
        if (StringUtils.isEmpty(clientUuid)) {
            List<ClientRepresentation> clients = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(identity.getId())
                    .stream().filter(c -> c.getClientId().equalsIgnoreCase(identity.getId())).toList();
            if (clients.size() != 1) {
                log.error("Can not rotate the secret of client {}/{} on {}/{}: client not found", identity.getId(), identity.getName(), tenant.getName(), tenant.getId());
                throw StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId());
            }
            clientUuid = clients.get(0).getId();
        }
        return clientUuid;
    }

    @Override
    public Mono<String> readSecret(Tenant tenant, Identity identity) {
        return Mono
                .fromCallable(() -> {
                    String secret = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients()
                            .get(clientUuid(tenant, identity)).getSecret().getValue();
                    if (StringUtils.isEmpty(secret)) {
                        throw StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId());
                    }
                    return secret;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * {@code POST /admin/realms/{realm}/clients/{id}/client-secret} : Keycloak tire un nouveau
     * secret et invalide l'ancien. Le client est retrouve par {@code remoteIdentityId} s'il est
     * connu, sinon par son {@code clientId} (= l'id de l'identite), a l'identique de la suppression.
     */
    @Override
    public Mono<String> regenerateSecret(Tenant tenant, Identity identity) {
        return Mono
                .fromCallable(() -> {
                    try {
                        String clientUuid = clientUuid(tenant, identity);
                        String secret = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(clientUuid).generateNewSecret().getValue();
                        if (StringUtils.isEmpty(secret)) {
                            log.error("Keycloak returned no secret for client {}/{} on {}/{}", identity.getId(), identity.getName(), tenant.getName(), tenant.getId());
                            throw StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId());
                        }
                        return secret;
                    } catch (ClientErrorException e) {
                        Response response = e.getResponse();
                        log.error("Can not rotate the secret of client {}/{} on {}/{}, got {}", identity.getId(), identity.getName(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase());
                        throw StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ClientRepresentation mapToClientRepresentation(Tenant tenant, Identity identity) {
        ClientRepresentation clientRepresentation = new ClientRepresentation();
        clientRepresentation.setEnabled(true);
        clientRepresentation.setBearerOnly(false);
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setClientId(identity.getId());
        clientRepresentation.setName(identity.getName());
        clientRepresentation.setDescription(identity.getDescription());
        clientRepresentation.setServiceAccountsEnabled(true);
        clientRepresentation.setStandardFlowEnabled(false);
        clientRepresentation.setImplicitFlowEnabled(false);
        clientRepresentation.setDirectAccessGrantsEnabled(false);
        clientRepresentation.setAuthorizationServicesEnabled(false);
        clientRepresentation.setPublicClient(false);
        clientRepresentation.setProtocol("openid-connect");
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setNotBefore(0);
        clientRepresentation.setAccess(Map.of("configure", true, "manage", true, "view", true));
        clientRepresentation.setAttributes(Map.of(
                "use.refresh.tokens", "true",
                "client_credentials.use_refresh_token", "false"
        ));
        clientRepresentation.setProtocolMappers(List.of(getTenantMaper(tenant)));
        return clientRepresentation;
    }

    private ProtocolMapperRepresentation getTenantMaper(Tenant tenant) {
        ProtocolMapperRepresentation protocolMapperRepresentation = new ProtocolMapperRepresentation();
        protocolMapperRepresentation.setProtocol("openid-connect");
        protocolMapperRepresentation.setProtocolMapper("oidc-hardcoded-claim-mapper");
        protocolMapperRepresentation.setName("tenant");
        Map<String, String> mapperConfig = new HashMap<>();
        mapperConfig.put("userinfo.token.claim", "true");
        mapperConfig.put("id.token.claim", "true");
        mapperConfig.put("access.token.claim", "true");
        mapperConfig.put("access.tokenResponse.claim", "false");
        mapperConfig.put("claim.value", tenant.getId());
        mapperConfig.put("claim.name", "tenant");
        protocolMapperRepresentation.setConfig(mapperConfig);
        return protocolMapperRepresentation;
    }
}
