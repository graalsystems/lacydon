package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.port.RoleManagerInputPort;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les mandataires qu'un bouchon 501 fait naître AU DÉMARRAGE doivent être déclarés au build pour l'image native
 * (ADR 0107 « Natif »). Mesuré le 2026-11-07 par {@code tools/native/flags-native.sh} : avec
 * {@code graal.iam.domain.enabled=false}, le binaire ne démarrait pas — le bouchon de {@link RoleManagerInputPort}
 * (méthodes {@code @Transactional}) est enveloppé par Spring AOP, et ce mandataire-là n'était pas déclaré.
 */
class RuntimeFlagIndexAotProcessorTest {

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true) // comme Boot
    static class Transactions {
    }

    @Test
    void theAopProxyThatWrapsATransactionalStubIsDeclared() {
        Object wrapped;
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class);
            context.registerBean("stub", RoleManagerInputPort.class,
                    () -> (RoleManagerInputPort) DisabledModulePorts.stub(RoleManagerInputPort.class, "iam.domain"));
            context.refresh();
            wrapped = context.getBean("stub");
        }
        // Le bouchon est bien ENVELOPPÉ (sinon ce test ne prouverait rien) : un mandataire JDK autour d'un mandataire JDK.
        assertThat(Proxy.isProxyClass(wrapped.getClass())).isTrue();
        assertThat(wrapped.getClass().getInterfaces()).hasSizeGreaterThan(1);

        RuntimeHints hints = new RuntimeHints();
        RuntimeFlagIndexAotProcessor.registerStubHints(hints, RoleManagerInputPort.class);
        assertThat(RuntimeHintsPredicates.proxies().forInterfaces(RoleManagerInputPort.class)).accepts(hints);
        assertThat(RuntimeHintsPredicates.proxies().forInterfaces(wrapped.getClass().getInterfaces()))
                .as("mandataire de Spring AOP %s", java.util.Arrays.toString(wrapped.getClass().getInterfaces())).accepts(hints);
    }

    @Test
    void theInterfaceThatDeclaresAnInheritedDefaultMethodIsDeclared() {
        RuntimeHints hints = new RuntimeHints();
        RuntimeFlagIndexAotProcessor.registerStubHints(hints, DisabledModulePortsTest.Child.class);
        assertThat(RuntimeHintsPredicates.reflection().onType(DisabledModulePortsTest.Parent.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)).accepts(hints);
    }
}
