package graal.systems.firewall.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.FirewallCheckStatus;
import graal.systems.core.FirewallRule;
import graal.systems.firewall.StandardErrorCodes;
import graal.systems.firewall.api.common.TenantWebArgumentResolver;
import graal.systems.firewall.port.FirewallRuleManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.firewall.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class FirewallRuleHandler {

    private final FirewallRuleManagerInputPort ruleManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findFirewallRuleById(ServerRequest request) {
        String ruleId = request.pathVariable("rule_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ruleManagerInputPort.findFirewallRuleById(tenant, ruleId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_FIREWALL_RULE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.FIREWALL_RULE_NOT_FOUND.getError(ruleId))
                                ));
    }

    public Mono<ServerResponse> findFirewallRules(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ruleManagerInputPort.findFirewallRules(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_FIREWALL_RULE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createFirewallRule(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(FirewallRule.class)
                                .flatMap(rule -> this.ruleManagerInputPort.createFirewallRule(tenant, rule))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_FIREWALL_RULE)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteFirewallRuleById(ServerRequest request) {
        String ruleId = request.pathVariable("rule_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ruleManagerInputPort.deleteFirewallRuleById(tenant, ruleId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.FIREWALL_RULE_NOT_FOUND.getError(ruleId))
                                ));
    }

    private FirewallRule applyPatchToFirewallRule(JsonPatch patch, FirewallRule targetFirewallRule) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetFirewallRule, FirewallRule.class);
    }

    public Mono<ServerResponse> updateFirewallRule(ServerRequest request) {
        String ruleById = request.pathVariable("rule_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ruleManagerInputPort.findFirewallRuleById(tenant, ruleById)
                                .flatMap(firewallRule ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.ruleManagerInputPort.updateFirewallRule(tenant, firewallRule, applyPatchToFirewallRule(p, firewallRule))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_FIREWALL_RULE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.FIREWALL_RULE_NOT_FOUND.getError(ruleById))
                                ));
    }

    /**
     * {@code GET /firewall/rules/check/{ip}} : une règle ENTRANTE du locataire dont la source (adresse ou bloc
     * CIDR) contient {@code ip} l'autorise. Ce que la route gouverne, relevé le 2026-10-06 : RIEN côté
     * plateforme — dans le legacy, la passerelle Spring Cloud Gateway (`FirewallGatewayFilterFactory`)
     * l'appelait sur chaque requête ; graal n'a pas de passerelle, et ni l'API, ni le relais des espaces de
     * travail, ni le serveur MCP, ni l'ingress ne l'appellent. Son seul appelant est l'écran « Vérifier une
     * adresse » de la console (administration du pare-feu). Lecture des règles sous {@code /tenant/admin}.
     *
     * <p>Avant le 2026-10-06, le sens était comparé à {@code "Ingress"} (majuscule) alors que le contrat, la
     * console et {@code FirewallRuleValidation} écrivent {@code ingress} : aucune règle n'accordait rien (seule
     * {@code 0.0.0.0}, cas legacy gardé, répondait vrai). Désormais le sens est normalisé comme à l'écriture.
     * L'adresse demandée et la source de la règle sont des littéraux IPv4 : un nom (qui partait en résolution
     * DNS sur la boucle d'événements) est refusé en 400, une source illisible ne correspond à rien.</p>
     */
    public Mono<ServerResponse> checkAccess(ServerRequest request) {
        var inputIpOptional = request.pathVariable("ip");
        if (!FirewallRule.isIpv4Address(inputIpOptional)) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("ip", "an IPv4 address", inputIpOptional));
        }
        return this.tenantWebArgumentResolver.getTenant(request)
               /* .flatMap(tenant -> ServerResponse.ok()
                        .contentType(SharedRestConstants.DATA_FIREWALL_RULE)
                        .bodyValue(new FirewallCheckStatus(true)) );*/
                .flatMap(tenant ->
                        this.ruleManagerInputPort.findFirewallRules(tenant)
                                .defaultIfEmpty(new FirewallRule())
                                .any(firewallRule ->  "0.0.0.0".equals(inputIpOptional) || checkIp(firewallRule, inputIpOptional) )
                                .flatMap(firewall -> ServerResponse.ok()
                                        .contentType(Constants.DATA_FIREWALL_RULE)
                                        .bodyValue(new FirewallCheckStatus(firewall))));

    }

    static boolean checkIp(FirewallRule firewallRule, String inputIpOptional) {
        return "ingress".equals(FirewallRule.normalizedType(firewallRule.getType()))
                && FirewallRule.isIpv4AddressOrCidr(firewallRule.getSource() == null ? null : firewallRule.getSource().trim())
                && matches(inputIpOptional, firewallRule.getSource().trim());
    }

    private static boolean matches(String ip, String subnet) {
        IpAddressMatcher ipAddressMatcher = new IpAddressMatcher(subnet);
        return ipAddressMatcher.matches(ip);
    }
}
