package graal.systems.notification.domain;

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

import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsProperties;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import graal.systems.notification.Message;
import graal.systems.notification.StandardErrorCodes;
import graal.systems.notification.adapter.MessageChannelAdapter;
import graal.systems.notification.port.MessageManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MessageManager implements MessageManagerInputPort {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final List<MessageChannelAdapter> messageRepositoryAdapters;
    private final FreemarkerRenderer freemarkerRenderer;
    private final SharedPublicUrlsProperties sharedPublicUrlsProperties;

    @PostConstruct
    public void init() {
        log.info("Found {} message channels", this.messageRepositoryAdapters.size());
    }

    /**
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Message> sendMessage(Tenant tenant, Message message, Optional<Blob> attachment) {
        return isAdmin().flatMap(isAdmin -> {
            if (isAdmin) {
                return internalSendMessage(message, attachment, isAdmin);
            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }

    protected Mono<Message> internalSendMessage(Message message, Optional<Blob> attachment, Boolean fromInternal) {
        Map<String, Object> vars = message.getVars();

        Map<String, Object> map = new HashMap<>(vars);
        map.put("console_url", this.sharedPublicUrlsProperties.getConsole());
        map.put("access_url", this.sharedPublicUrlsProperties.getAccess());
        map.put("admin_url", this.sharedPublicUrlsProperties.getAdmin());
        map.put("documentation_url", this.sharedPublicUrlsProperties.getDocumentation());
        map.put("examples_url", this.sharedPublicUrlsProperties.getExamples());

        if (StringUtils.isNotBlank(message.getBody()) && message.getBody().startsWith("template:")) {
            String templateName = message.getBody().replace("template:", "") + ".html";
            message.setBody(this.freemarkerRenderer.renderFromTemplateAsString(templateName, map));
        }

        String[] split = message.getTo().split(":");
        if (split.length != 2) {
            log.error("Invalid destination: {}", message.getTo());
            return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
        }
        String protocol = split[0];
        String to = split[1];
        message.setTo(to);

        MessageChannelAdapter messageRepositoryAdapter = this.messageRepositoryAdapters.stream()
                .filter(e -> e.isSupported(protocol))
                .findFirst()
                .orElseThrow(() -> {
                    log.error("Protocol unknown: {}", protocol);
                    return StandardErrorCodes.UNKNOWN.wrapAsException();
                });

        return messageRepositoryAdapter.sendMessage(message, attachment);
    }
}
