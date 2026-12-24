package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aop.SpringProxy;
import org.springframework.aop.framework.Advised;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.beans.factory.aot.BeanFactoryInitializationAotContribution;
import org.springframework.beans.factory.aot.BeanFactoryInitializationAotProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.DecoratingProxy;
import org.springframework.core.env.Environment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * At the AOT build (native workstream, ADR 0107): computes the index of {@link RuntimeFlagGate} — who provides
 * what, under which guard — while the definitions still carry their metadata and the classes can be re-read, and
 * writes it to {@value RuntimeFlagIndex#RESOURCE}. At the startup of an application processed by AOT (JVM or
 * native image), the gate reads it instead of redoing the analysis.
 *
 * <p>Also declares for the native image what the gate creates at run time: the index resource, one JDK proxy
 * per port that a switched-off flag can leave without an adapter (the 501 stubs of {@link DisabledModulePorts}),
 * and the Spring AOP proxy that wraps it ({@link #registerStubHints}).</p>
 */
public class RuntimeFlagIndexAotProcessor implements BeanFactoryInitializationAotProcessor {

    @Override
    public BeanFactoryInitializationAotContribution processAheadOfTime(ConfigurableListableBeanFactory beanFactory) {
        // Only the application context: the management child context (administration port) also goes through
        // AOT, without gate or flags — and it would rewrite the same resource (measured: "already exists").
        if (beanFactory.getBeanNamesForType(RuntimeFlagGate.class, false, false).length == 0) {
            return null;
        }
        Environment environment = beanFactory.getBean(Environment.class);
        ClassLoader classLoader = beanFactory.getBeanClassLoader() != null ? beanFactory.getBeanClassLoader()
                : ClassUtils.getDefaultClassLoader();
        DisabledModulePorts probe = new DisabledModulePorts();
        probe.setEnvironment(environment);
        probe.setResourceLoader(new DefaultResourceLoader(classLoader));
        probe.setBeanClassLoader(classLoader);
        RuntimeFlagIndex index = RuntimeFlagIndex.annotations(beanFactory).merge(RuntimeFlagIndex.flags(probe));
        String text = index.write();
        Set<Class<?>> ports = new LinkedHashSet<>();
        for (RuntimeFlagIndex.Entry entry : index.entries().values()) {
            if (!entry.flags().isEmpty() && !entry.type().isEmpty()) {
                ports.addAll(DisabledModulePorts.portsOf(ClassUtils.resolveClassName(entry.type(), classLoader)));
            }
        }
        return (generationContext, code) -> {
            generationContext.getGeneratedFiles().addResourceFile(RuntimeFlagIndex.RESOURCE, text);
            RuntimeHints hints = generationContext.getRuntimeHints();
            hints.resources().registerPattern(RuntimeFlagIndex.RESOURCE);
            for (Class<?> port : ports) {
                registerStubHints(hints, port);
            }
        };
    }

    /**
     * The two proxies of a 501 stub: its own ({@link DisabledModulePorts#stub}), and that of Spring AOP which
     * wraps it when an advisor applies to the port — a {@code @Transactional} on one method of the port is enough
     * (target = JDK proxy, hence JDK proxy [port, SpringProxy, Advised, DecoratingProxy]). AOT only declares
     * this second proxy for the definitions it sees; the stub is born at startup, it does not see it.
     * Measured on 2026-11-07 (flags-native.sh): {@code graal.iam.domain.enabled=false} and
     * {@code graal.iam.jdbc-iam-storage.enabled=false}, the binary refused to start on
     * {@code RoleManagerInputPort} (MissingReflectionRegistrationError).
     */
    static void registerStubHints(RuntimeHints hints, Class<?> port) {
        hints.proxies().registerJdkProxy(port);
        hints.proxies().registerJdkProxy(port, SpringProxy.class, Advised.class, DecoratingProxy.class);
        hints.reflection().registerType(port, MemberCategory.INVOKE_PUBLIC_METHODS);
        // The stub's `default` methods go through a MethodHandle on their DECLARING interface
        // (DisabledModulePorts#stub), which may be a parent interface of the port.
        for (Method method : port.getMethods()) {
            if (method.isDefault() && method.getDeclaringClass() != port) {
                hints.reflection().registerType(method.getDeclaringClass(), MemberCategory.INVOKE_PUBLIC_METHODS);
            }
        }
    }
}
