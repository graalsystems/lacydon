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
 * The proxies that a 501 stub creates AT STARTUP must be declared at build time for the native image
 * (ADR 0107 "Native"). Measured on 2026-11-07 by {@code tools/native/flags-native.sh}: with
 * {@code graal.iam.domain.enabled=false}, the binary did not start — the stub of {@link RoleManagerInputPort}
 * ({@code @Transactional} methods) is wrapped by Spring AOP, and that proxy was not declared.
 */
class RuntimeFlagIndexAotProcessorTest {

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true) // like Boot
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
        // The stub is indeed WRAPPED (otherwise this test would prove nothing): a JDK proxy around a JDK proxy.
        assertThat(Proxy.isProxyClass(wrapped.getClass())).isTrue();
        assertThat(wrapped.getClass().getInterfaces()).hasSizeGreaterThan(1);

        RuntimeHints hints = new RuntimeHints();
        RuntimeFlagIndexAotProcessor.registerStubHints(hints, RoleManagerInputPort.class);
        assertThat(RuntimeHintsPredicates.proxies().forInterfaces(RoleManagerInputPort.class)).accepts(hints);
        assertThat(RuntimeHintsPredicates.proxies().forInterfaces(wrapped.getClass().getInterfaces()))
                .as("Spring AOP proxy %s", java.util.Arrays.toString(wrapped.getClass().getInterfaces())).accepts(hints);
    }

    @Test
    void theInterfaceThatDeclaresAnInheritedDefaultMethodIsDeclared() {
        RuntimeHints hints = new RuntimeHints();
        RuntimeFlagIndexAotProcessor.registerStubHints(hints, DisabledModulePortsTest.Child.class);
        assertThat(RuntimeHintsPredicates.reflection().onType(DisabledModulePortsTest.Parent.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)).accepts(hints);
    }
}
