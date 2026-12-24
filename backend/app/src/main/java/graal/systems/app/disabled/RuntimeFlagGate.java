package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.ResourceLoaderAware;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The gate of the flags and conditions DECIDED AT STARTUP (native workstream, ADR 0107).
 *
 * <p>Spring AOT, a prerequisite for a GraalVM native image, engraves the bean graph at build: a
 * {@code @ConditionalOnProperty} is evaluated there once and for all. The module flags ({@code @RuntimeFlag})
 * and the conditions outside modules ({@code @RuntimeCondition}) therefore leave EVERYTHING in the engraved
 * graph, and this gate, at startup, REMOVES the definitions whose guard is false — before any of them is
 * instantiated. The result is that of the old condition: the switched-off configuration does not exist, its
 * background tasks do not start, its filters and routes serve nothing. Then, as {@link DisabledModulePorts} did
 * for an absent configuration, a 501 {@code feature_disabled} stub is placed on each port of a switched-off flag
 * that no definition provides anymore, and the hand-written stubs ({@code @RuntimeFlagFallback}) remain.</p>
 *
 * <p>Who provides what: {@link RuntimeFlagIndex} — computed here on the JVM, written at build in AOT mode. At
 * build itself ({@code spring.aot.processing}), the gate removes nothing: the engraved graph must be
 * complete.</p>
 *
 * <p>Lots 1 and 2 (2026-11-04/05) replaced the routers, filters and ports AFTER their creation
 * ({@code BeanPostProcessor}). Moving the domains, repositories and background tasks (lots 3 and 4) made that
 * impossible: 246 ports exposed under their concrete class, 22 background tasks. Removing the definition is both
 * simpler and exactly the old behavior.</p>
 */
@Slf4j
@Component
public class RuntimeFlagGate implements BeanDefinitionRegistryPostProcessor, EnvironmentAware, ResourceLoaderAware,
        BeanClassLoaderAware, Ordered {

    private Environment environment;
    private ResourceLoader resourceLoader;
    private ClassLoader classLoader = ClassUtils.getDefaultClassLoader();
    private final Map<String, String> removed = new TreeMap<>();
    private final Map<String, String> stubs = new TreeMap<>();
    private final Map<String, String> fallbacks = new TreeMap<>();
    private String source = "none";

    @Override
    public int getOrder() {
        // Before the other definition post-processors (DisabledModulePorts counts what remains).
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
        if (Boolean.getBoolean("spring.aot.processing") || !(registry instanceof ConfigurableListableBeanFactory factory)) {
            return;
        }
        // Flag off → the property that switches it off (itself, or a property of its cascade).
        Map<String, String> disabled = new LinkedHashMap<>();
        for (RuntimeFlags.Flag flag : RuntimeFlags.flags()) {
            String off = RuntimeFlags.disablingProperty(flag, this.environment);
            if (off != null) {
                disabled.put(flag.name(), off);
                log.info("Flag {} disabled at startup ({}={})", flag.name(), off, this.environment.getProperty(off));
            }
        }
        long start = System.nanoTime();
        RuntimeFlagIndex index = index(factory, !disabled.isEmpty());

        // 1. Remove whatever has a false guard.
        Map<String, String> featureOfType = new LinkedHashMap<>();
        for (RuntimeFlagIndex.Entry entry : index.entries().values()) {
            if (!registry.containsBeanDefinition(entry.bean())) {
                continue;
            }
            String reason = reason(entry, disabled.keySet());
            if (reason == null) {
                continue;
            }
            registry.removeBeanDefinition(entry.bean());
            this.removed.put(entry.bean(), reason);
            if (reason.startsWith("flag ") && !entry.type().isEmpty()) {
                // The feature name: that of the PROPERTY that switches off, as when the configuration was absent
                // (shared.kubernetes-core, not system.baremetal-k8s, which it switches off in cascade).
                String off = disabled.get(reason.substring("flag ".length()));
                featureOfType.putIfAbsent(entry.type(), DisabledModulePorts.Flag.feature(off));
            }
        }

        // 2. A 501 stub for each port of a switched-off flag that nothing provides anymore.
        for (Map.Entry<String, String> removedType : featureOfType.entrySet()) {
            Class<?> type = ClassUtils.resolveClassName(removedType.getKey(), this.classLoader);
            for (Class<?> port : DisabledModulePorts.portsOf(type)) {
                String name = DisabledModulePorts.BEAN_NAME_PREFIX + port.getName();
                if (registry.containsBeanDefinition(name) || factory.getBeanNamesForType(port, true, false).length > 0) {
                    continue;
                }
                registry.registerBeanDefinition(name, DisabledModulePorts.definition(port, removedType.getValue()));
                this.stubs.put(port.getName(), removedType.getValue());
            }
        }
        // 3. The HAND-WRITTEN stubs (@RuntimeFlagFallback) of a switched-off flag stay in place: their ports go to the
        // log, under the feature of the flag. Without this line, nothing says that a native binary kept them
        // ("port" proof of tools/native/flags-native.sh).
        for (RuntimeFlagIndex.Entry entry : index.entries().values()) {
            String off = entry.fallbackOf() == null ? null : disabled.get(entry.fallbackOf());
            if (off == null || !registry.containsBeanDefinition(entry.bean())) {
                continue;
            }
            Class<?> type;
            try {
                type = factory.getType(entry.bean(), false);
            } catch (RuntimeException | LinkageError unresolvable) {
                // A log line never makes startup fail: the stub stays in place, simply unnamed.
                log.debug("Type of stub {} not resolved: {}", entry.bean(), unresolvable.toString());
                continue;
            }
            if (type != null) {
                for (Class<?> port : DisabledModulePorts.portsOf(type)) {
                    this.fallbacks.putIfAbsent(port.getName(), DisabledModulePorts.Flag.feature(off));
                }
            }
        }
        if (!this.removed.isEmpty() || !this.stubs.isEmpty()) {
            log.info("Decided at startup in {} ms (index: {}): {} definitions removed, {} ports in 501 feature_disabled {}",
                    (System.nanoTime() - start) / 1_000_000, this.source, this.removed.size(), this.stubs.size(), this.stubs);
        }
        if (!this.fallbacks.isEmpty()) {
            log.info("Hand-written stubs kept (flag disabled), ports in 501 feature_disabled {}", this.fallbacks);
        }
    }

    /** Why remove this definition, or {@code null} to keep it. */
    String reason(RuntimeFlagIndex.Entry entry, Set<String> disabledFlags) {
        if (!entry.flags().isEmpty() && disabledFlags.containsAll(entry.flags())) {
            return "flag " + entry.flags().iterator().next();
        }
        for (RuntimeFlagIndex.Condition condition : entry.conditions()) {
            if (!condition.matches(this.environment)) {
                return "condition " + condition + " false";
            }
        }
        if (entry.fallbackOf() != null && !disabledFlags.contains(entry.fallbackOf())) {
            return "stub of " + entry.fallbackOf() + ", flag enabled";
        }
        return null;
    }

    /**
     * The index: written at build (AOT mode), otherwise read from the definitions — and, only if a flag is off,
     * completed by the exact analysis of its configurations.
     */
    RuntimeFlagIndex index(ConfigurableListableBeanFactory factory, boolean flagsNeeded) {
        RuntimeFlagIndex generated = RuntimeFlagIndex.generated(this.classLoader);
        if (generated != null) {
            this.source = RuntimeFlagIndex.RESOURCE;
            return generated;
        }
        RuntimeFlagIndex index = RuntimeFlagIndex.annotations(factory);
        this.source = "definition metadata";
        if (flagsNeeded) {
            DisabledModulePorts probe = new DisabledModulePorts();
            probe.setEnvironment(this.environment);
            probe.setResourceLoader(this.resourceLoader);
            probe.setBeanClassLoader(this.classLoader);
            probe.setExcludeFiltersSource(factory);
            index = index.merge(RuntimeFlagIndex.flags(probe));
            this.source += " + analysis of the flag configurations";
        }
        return index;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    }

    /** What the gate removed at startup (definition → reason). For tests and diagnosis. */
    public Map<String, String> removed() {
        return Collections.unmodifiableMap(this.removed);
    }

    /** The ports set to 501 (port → function). */
    public Map<String, String> stubs() {
        return Collections.unmodifiableMap(this.stubs);
    }

    /** The ports served by a hand-written stub ({@code @RuntimeFlagFallback}) of a switched-off flag (port → feature). */
    public Map<String, String> fallbacks() {
        return Collections.unmodifiableMap(this.fallbacks);
    }

    /** Where the index used comes from. */
    public String source() {
        return this.source;
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void setResourceLoader(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    @Override
    public void setBeanClassLoader(ClassLoader classLoader) {
        this.classLoader = classLoader;
    }
}
