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
     * A 404 from the Keycloak administration, bare ({@code NotFoundException}) or wrapped by resteasy
     * ({@code ProcessingException} whose cause is one) — the case measured on 2026-10-03.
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
                                // Already absent: the goal is reached on the Keycloak side (2026-10-03). Before, the
                                // deletion failed and the application could NEVER be deleted again.
                                log.warn("Client {}/{} missing from Keycloak ({}/{}): already deleted, deletion continues",
                                        application.getId(), application.getName(), tenant.getName(), tenant.getId());
                            } else {
                                log.warn("Can not delete client {}/{} on {}/{}, {} clients match", application.getId(), application.getName(), tenant.getName(), tenant.getId(), clients.size());
                                throw StandardErrorCodes.APPLICATION_DELETION_FAILED.wrapAsException(application.getId());
                            }
                        }
                        return true;
                    } catch (RuntimeException e) {
                        if (isNotFound(e)) {
                            log.warn("Client {}/{} missing from Keycloak ({}/{}): already deleted, deletion continues",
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
        // R2.1 (review of 2026-09-28): no more `user` mapper. It froze the `user` claim
        // on the CREATOR of the Application, which thus inherited all their permissions. The token now only
        // carries `tenant`; the Application only has its own assignments (`client`, its id).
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
