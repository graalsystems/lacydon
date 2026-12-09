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

import com.google.common.collect.Lists;
import graal.systems.core.Application;
import graal.systems.core.Tenant;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteApplicationRegistryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.keycloak.admin.client.Keycloak;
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
public class KeycloakRemoteApplicationRegistryAdapter implements RemoteApplicationRegistryAdapter {

    private final Keycloak keycloakAdminClient;

    @Override
    public Mono<Application> createApplication(Tenant tenant, Application application) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Create application {} on {}/{},", application.getName(), tenant.getName(), tenant.getId());
                    try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().create(mapToClientRepresentation(tenant, application))) {
                        if (response.getStatus() != 201) {
                            log.error("Can not create application {} on {}/{}, got {} ({})", application.getId(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), response.getEntity());
                            throw StandardErrorCodes.APPLICATION_CREATION_FAILED.wrapAsException(application.getId());
                        }
                        ClientRepresentation clientRepresentation = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(application.getId()).get(0);
                        var client = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(clientRepresentation.getId());
                        application.setRemoteApplicationId(clientRepresentation.getId());
                        application.setRemoteApplicationSecret(client.getSecret().getValue());
                        return application;
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Un 404 de l'administration Keycloak, nu ({@code NotFoundException}) ou enveloppé par resteasy
     * ({@code ProcessingException} dont la cause l'est) — le cas mesuré le 2026-10-03.
     */
    static boolean isNotFound(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof jakarta.ws.rs.NotFoundException) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Mono<Void> deleteApplication(Tenant tenant, Application application) {
        return Mono
                .fromCallable(() -> {
                    try {
                        // A remote application id has been specified...
                        if (!StringUtils.isEmpty(application.getRemoteApplicationId())) {
                            this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(application.getRemoteApplicationId()).remove();
                        } else {
                            // no remote application id, try by client_id
                            List<ClientRepresentation> clients = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(application.getId());
                            clients = clients.stream().filter(u -> u.getClientId().equalsIgnoreCase(application.getId())).toList();
                            if (clients != null && clients.size() == 1) {
                                this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(clients.get(0).getId()).remove();
                            } else if (clients == null || clients.isEmpty()) {
                                // Déjà absent : l'objectif est atteint côté Keycloak (2026-10-03). Avant, la
                                // suppression échouait et l'application ne pouvait plus JAMAIS être supprimée.
                                log.warn("Client {}/{} absent de Keycloak ({}/{}) : déjà supprimé, la suppression continue",
                                        application.getId(), application.getName(), tenant.getName(), tenant.getId());
                            } else {
                                log.warn("Can not delete client {}/{} on {}/{}, {} clients match", application.getId(), application.getName(), tenant.getName(), tenant.getId(), clients.size());
                                throw StandardErrorCodes.APPLICATION_DELETION_FAILED.wrapAsException(application.getId());
                            }
                        }
                        return true;
                    } catch (RuntimeException e) {
                        if (isNotFound(e)) {
                            log.warn("Client {}/{} absent de Keycloak ({}/{}) : déjà supprimé, la suppression continue",
                                    application.getId(), application.getName(), tenant.getName(), tenant.getId());
                            return true;
                        }
                        if (!(e instanceof ClientErrorException)) {
                            throw e;
                        }
                        ClientErrorException clientError = (ClientErrorException) e;
                        Response response = clientError.getResponse();
                        log.error("Can not delete client {}/{} on {}/{}, got {} ({})", application.getId(), application.getName(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), response.getEntity());
                        throw StandardErrorCodes.APPLICATION_DELETION_FAILED.wrapAsException(application.getId());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    private ClientRepresentation mapToClientRepresentation(Tenant tenant, Application application) {
        ClientRepresentation clientRepresentation = new ClientRepresentation();
        clientRepresentation.setEnabled(true);
        clientRepresentation.setBearerOnly(false);
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setClientId(application.getId());
        clientRepresentation.setName(application.getName());
        clientRepresentation.setDescription(application.getDescription());
        clientRepresentation.setServiceAccountsEnabled(true);
        clientRepresentation.setStandardFlowEnabled(false);
        clientRepresentation.setImplicitFlowEnabled(false);
        clientRepresentation.setDirectAccessGrantsEnabled(false);
        clientRepresentation.setAuthorizationServicesEnabled(false);
        clientRepresentation.setPublicClient(false);
        // R2.1 (revue du 2026-09-28) : plus de mappeur `user`. Il figeait la revendication `user`
        // sur le CREATEUR de l'Application, qui heritait ainsi de tous ses droits. Le jeton ne porte
        // plus que `tenant` ; l'Application n'a que ses propres affectations (`client`, son id).
        ProtocolMapperRepresentation tenantMapper = getTenantMaper(tenant);
        clientRepresentation.setProtocolMappers(Lists.newArrayList(tenantMapper));
        clientRepresentation.setProtocol("openid-connect");
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setNotBefore(0);
        clientRepresentation.setAccess(Map.of("configure", true, "manage", true, "view", true));
        clientRepresentation.setAttributes(Map.of(
                "use.refresh.tokens", "true",
                "client_credentials.use_refresh_token", "false"
        ));

        return clientRepresentation;
    }

    private ProtocolMapperRepresentation getTenantMaper(Tenant tenant) {
        ProtocolMapperRepresentation protocolMapperRepresentation = new ProtocolMapperRepresentation();
        protocolMapperRepresentation.setProtocol("openid-connect");
        protocolMapperRepresentation.setProtocolMapper("oidc-hardcoded-claim-mapper");
        Map<String, String> mapperConfig = new HashMap<>();
        mapperConfig.put("userinfo.token.claim", "true");
        mapperConfig.put("id.token.claim", "true");
        mapperConfig.put("access.token.claim", "true");
        mapperConfig.put("access.tokenResponse.claim", "false");
        protocolMapperRepresentation.setName("tenant");
        mapperConfig.put("claim.value", tenant.getId());
        mapperConfig.put("claim.name", "tenant");
        protocolMapperRepresentation.setConfig(mapperConfig);
        return protocolMapperRepresentation;
    }
}
