package graal.systems.firewall.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FirewallRule;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.firewall.adapter.FirewallRuleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les quatre {@code TODO} de {@code FirewallRuleManager#updateFirewallRule} (2026-10-06) : la règle
 * (sens, protocole), les ports et leurs plages (« start and end »), le côté externe en adresse ou bloc
 * CIDR (« internal ou CIDR »), le sens (« egress/ingress ») — à la création comme au PATCH, et après
 * le droit /tenant/admin.
 */
class FirewallRuleValidationTest {

    private final Tenant tenant = new Tenant();
    private FirewallRuleRepositoryAdapter repository;
    private RbacService rbac;
    private FirewallRuleManager manager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.repository = Mockito.mock(FirewallRuleRepositoryAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.repository.createFirewallRule(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(this.repository.updateFirewallRule(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        this.manager = new FirewallRuleManager(this.repository, new DefaultInstantFactory(), this.rbac);
    }

    private static FirewallRule rule(String type, String protocol, String ports, String source, String target) {
        FirewallRule rule = new FirewallRule();
        rule.setType(type);
        rule.setProtocol(protocol);
        rule.setPorts(ports);
        rule.setSource(source);
        rule.setTarget(target);
        return rule;
    }

    @Test
    @DisplayName("les règles de la console et du seed passent : entrante (CIDR → nom), sortante (nom → CIDR), « TCP » du seed")
    void validRulesAreAccepted() {
        FirewallRule ingress = this.manager.createFirewallRule(this.tenant, rule("ingress", "tcp", "443", "203.0.113.0/24", "console")).block();
        assertThat(ingress).isNotNull();
        assertThat(ingress.getTarget()).as("un nom de la plateforme n'est plus réécrit en <nom>/32").isEqualTo("console");
        assertThat(ingress.getDescription()).as("NOT NULL en base, facultative au contrat").isEmpty();

        FirewallRule egress = this.manager.createFirewallRule(this.tenant, rule("Egress", "TCP", "80,443,8000-8080", "internal", "198.51.100.7")).block();
        assertThat(egress).isNotNull();
        assertThat(egress.getType()).as("le contrat est une énumération en minuscules").isEqualTo("egress");
        assertThat(egress.getTarget()).as("une adresse seule reste un bloc /32 pour la NetworkPolicy").isEqualTo("198.51.100.7/32");

        assertThat(this.manager.createFirewallRule(this.tenant, rule("egress", "any", "*", "internal", "0.0.0.0/0")).block()).isNotNull();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"0", "65536", "8080-8000", "443-443", "80,,443", "1-2-3", "abc", "443\n    - port: 22"})
    @DisplayName("ports et plages : 1 à 65535, plage strictement croissante, rien d'autre")
    void badPortsAreRefused(String ports) {
        assertRefused(rule("egress", "tcp", ports, "internal", "10.0.0.0/8"), "WRONG_TYPE_PARAMETER");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"example.org", "10.0.0.0/33", "256.1.1.1", "10.0.0.0/8\n  - to:", "::1", "internal"})
    @DisplayName("le côté EXTERNE (cible d'une sortante) est une adresse ou un bloc CIDR IPv4 littéral — jamais un nom à résoudre")
    void externalSideMustBeAnAddress(String target) {
        assertRefused(rule("egress", "tcp", "443", "internal", target), "WRONG_TYPE_PARAMETER");
        assertRefused(rule("ingress", "tcp", "443", target, "console"), "WRONG_TYPE_PARAMETER");
    }

    @Test
    @DisplayName("le côté PLATEFORME est un nom (ou un CIDR, comme le legacy) ; le sens et le protocole sont des énumérations")
    void platformSideTypeAndProtocol() {
        assertThat(this.manager.createFirewallRule(this.tenant, rule("ingress", "udp", "53", "10.1.0.0/16", "10.2.0.0/16")).block()).isNotNull();
        assertRefused(rule("ingress", "tcp", "443", "10.1.0.0/16", "Console Publique"), "WRONG_TYPE_PARAMETER");
        assertRefused(rule("sideways", "tcp", "443", "10.1.0.0/16", "console"), "WRONG_TYPE_PARAMETER");
        assertRefused(rule("ingress", "icmp", "443", "10.1.0.0/16", "console"), "WRONG_TYPE_PARAMETER");
        assertRefused(rule(null, "tcp", "443", "10.1.0.0/16", "console"), "MISSING_PARAMETER");
        assertRefused(rule("ingress", "tcp", " ", "10.1.0.0/16", "console"), "MISSING_PARAMETER");
        assertRefused(rule("ingress", "tcp", "443", "10.1.0.0/16", null), "MISSING_PARAMETER");
    }

    @Test
    @DisplayName("un PATCH est revalidé, garde l'id et la date de création de la règle d'origine ; rien n'est écrit s'il est invalide")
    void patchIsValidatedAndKeepsItsIdentity() {
        FirewallRule old = rule("egress", "tcp", "443", "internal", "10.0.0.0/8");
        old.setId("regle-a");
        old.setCreated(Instant.parse("2026-01-01T00:00:00Z"));
        FirewallRule patched = rule("egress", "tcp", "443", "internal", "10.0.0.0/8");
        patched.setId("regle-b-d-un-autre");
        patched.setCreated(Instant.parse("2030-01-01T00:00:00Z"));

        FirewallRule written = this.manager.updateFirewallRule(this.tenant, old, patched).block();
        assertThat(written).isNotNull();
        assertThat(written.getId()).isEqualTo("regle-a");
        assertThat(written.getCreated()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));

        FirewallRule invalid = rule("egress", "tcp", "70000", "internal", "10.0.0.0/8");
        assertThatThrownBy(() -> this.manager.updateFirewallRule(this.tenant, old, invalid).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("WRONG_TYPE_PARAMETER");
        Mockito.verify(this.repository, Mockito.times(1)).updateFirewallRule(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("la validation passe APRÈS le droit : sans /tenant/admin, le refus de droit, pas un 400")
    void rightBeforeValidation() {
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenReturn(Mono.error(new IllegalStateException("refusé")));
        assertThatThrownBy(() -> this.manager.createFirewallRule(this.tenant, rule("x", "y", "z", "w", "v")).block())
                .isInstanceOf(IllegalStateException.class).hasMessage("refusé");
    }

    private void assertRefused(FirewallRule rule, String code) {
        assertThatThrownBy(() -> this.manager.createFirewallRule(this.tenant, rule).block())
                .isInstanceOf(InternalException.class).hasMessageContaining(code);
        Mockito.verify(this.repository, Mockito.never()).createFirewallRule(ArgumentMatchers.any(), ArgumentMatchers.argThat(r -> r == rule));
    }
}
