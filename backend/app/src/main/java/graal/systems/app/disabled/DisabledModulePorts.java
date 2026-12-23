package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.CatalogModule;
import graal.systems.app.modules.EngagementModule;
import graal.systems.app.modules.IdentityModule;
import graal.systems.app.modules.IntelligenceModule;
import graal.systems.app.modules.PlatformCoreModule;
import graal.systems.app.modules.WorkloadsModule;
import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.ResourceLoaderAware;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The ports of a module <strong>switched off by its flag</strong>, which no module provides anymore:
 * a stub that answers 501 {@code feature_disabled}, so that {@code graal-api} starts anyway
 * and the switched-off operation says so.
 *
 * <h2>The problem (C7, verification of 2026-09-28)</h2>
 * <p>Rule 2 of {@code CLAUDE.md}: {@code graal.<service>.<module>.enabled=false} switches the module off,
 * and its operations answer 501. Measured by {@code FeatureFlagsContractTest}: 26 flags out of 64
 * prevented STARTUP, because another module injects a port that only the switched-off module
 * provided — billing domain switched off, and {@code BillingBridges} no longer finds billing's
 * {@code TenantManagerInputPort}; JDBC storage switched off, and the domain no longer finds
 * its repository. {@link DisabledModuleAdapters} writes these stubs by hand, port by port, for the
 * five S3 storages: with a hundred ports per domain, hand-writing cannot keep up.</p>
 *
 * <h2>The mechanism</h2>
 * <ol>
 *   <li>The flags are read from the {@code *Module} classes themselves (the same reading as
 *       {@code FeatureFlagsContractTest}) and evaluated against the {@link Environment} with the rule of
 *       {@link ConditionalOnProperty} ({@code havingValue = "true"}, {@code matchIfMissing}): a
 *       cascading flag is off as soon as ONE of its names is.</li>
 *   <li>For each switched-off module, its configurations are analyzed in a THROWAWAY bean
 *       factory, by Spring's own {@link ConfigurationClassPostProcessor}: scans and
 *       their exclude filters, {@code @Import}, {@code @Bean} methods, conditions. Nothing is
 *       instantiated there; only the TYPES of the definitions are read.</li>
 *   <li>The {@code graal.systems.*} interfaces of these types are the module's ports. A stub
 *       is only registered for a port that NO definition of the real context provides anymore:
 *       another module that implements it keeps priority, and so does a hand-written stub
 *       ({@link DisabledModuleAdapters}, {@link DisabledAdapters}).</li>
 * </ol>
 *
 * <p>It runs AFTER the analysis of the real context's configurations (it is an ordinary
 * {@link BeanDefinitionRegistryPostProcessor}, which Spring calls after the priority
 * {@code ConfigurationClassPostProcessor}): this is what lets it see all the
 * definitions, where a {@code @ConditionalOnMissingBean} on a class of {@code app} would be
 * evaluated too early (see {@link DisabledModuleAdapters}).</p>
 *
 * <h2>What a stub answers</h2>
 * <ul>
 *   <li>{@code Mono}, {@code Flux}, any {@code Publisher}: the {@link FeatureDisabledException} error,
 *       translated into 501 by {@link FeatureDisabledWebExceptionHandler};</li>
 *   <li>{@code isSupported…}/{@code supports…}: {@code true} — it is the stub that answers for the
 *       tenant, otherwise the domain would answer "tenant configuration in error", which is
 *       false (same choice as {@link DisabledModuleAdapters});</li>
 *   <li>a {@code default} method of the interface: itself (it ends up calling an abstract
 *       method, hence the stub);</li>
 *   <li>everything else: throws {@link FeatureDisabledException}.</li>
 * </ul>
 *
 * <p>With the default flags, no module is switched off and this class registers NO
 * stub: the definition inventory ({@code BeanDefinitionInventoryTest}) only gains the class itself.</p>
 */
@Slf4j
@Component
public class DisabledModulePorts implements BeanDefinitionRegistryPostProcessor, EnvironmentAware,
        ResourceLoaderAware, BeanClassLoaderAware {

    /** The five classes that carry the flags, in the order of {@code GraalApplication}. */
    public static final List<Class<?>> MODULES = List.of(
            PlatformCoreModule.class, IdentityModule.class, WorkloadsModule.class, CatalogModule.class, EngagementModule.class,
            IntelligenceModule.class);

    /** Prefix of the bean names of the stubs (a bean name cannot be an interface FQCN that is already taken). */
    public static final String BEAN_NAME_PREFIX = "disabledModulePort:";

    private Environment environment;
    private ResourceLoader resourceLoader;
    private ClassLoader classLoader = ClassUtils.getDefaultClassLoader();
    private ConfigurableListableBeanFactory excludeFiltersSource;

    /** The factory whose analysis takes up the scan exclude filters ({@link TypeExcludeFilter}). */
    public void setExcludeFiltersSource(ConfigurableListableBeanFactory source) {
        this.excludeFiltersSource = source;
    }

    /** A flag read from a {@code *Module}: its property (or properties, in cascade) and its configurations. */
    public record Flag(List<String> properties, List<Class<?>> configurations) {

        /** {@code graal.billing.domain.enabled} → {@code billing.domain}: the feature name in the 501 response. */
        public static String feature(String property) {
            return property.replaceFirst("^graal\\.", "").replaceFirst("\\.enabled$", "");
        }
    }

    /** The flags of the five {@code *Module}, one per conditional inner class that imports a configuration. */
    public static List<Flag> flags() {
        List<Flag> flags = new ArrayList<>();
        for (Class<?> module : MODULES) {
            for (Class<?> inner : module.getDeclaredClasses()) {
                ConditionalOnProperty condition = inner.getAnnotation(ConditionalOnProperty.class);
                Import imports = inner.getAnnotation(Import.class);
                if (condition == null || imports == null) {
                    continue;
                }
                String[] names = condition.name().length > 0 ? condition.name() : condition.value();
                String prefix = condition.prefix().isEmpty() ? "" : condition.prefix() + ".";
                flags.add(new Flag(Arrays.stream(names).map(name -> prefix + name).toList(), List.of(imports.value())));
            }
        }
        return flags;
    }

    /**
     * The property that switches this flag off in this environment, or {@code null} if it is on. Same
     * rule as {@code OnPropertyCondition} for {@code havingValue = "true", matchIfMissing = true}.
     */
    static String disablingProperty(Flag flag, Environment environment) {
        for (String property : flag.properties()) {
            String value = environment.getProperty(property);
            if (value != null && !"true".equalsIgnoreCase(value)) {
                return property;
            }
        }
        return null;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        if (!(registry instanceof ConfigurableListableBeanFactory factory)) {
            return;
        }
        Map<Class<?>, String> ports = new LinkedHashMap<>();
        for (Flag flag : flags()) {
            String property = disablingProperty(flag, this.environment);
            if (property == null) {
                continue;
            }
            String feature = Flag.feature(property);
            Set<Class<?>> provided;
            try {
                setExcludeFiltersSource(factory);
                provided = providedTypes(flag.configurations());
            } catch (RuntimeException | LinkageError unreadable) {
                // Without a stub, startup will fail on the first missing port, with its cause:
                // that is the behavior from before this class, not a new failure mode.
                log.warn("Disabled feature '{}': unreadable configurations, no stub ({})", feature, unreadable.toString());
                continue;
            }
            for (Class<?> port : ports(provided)) {
                ports.putIfAbsent(port, feature);
            }
        }
        for (Map.Entry<Class<?>, String> entry : ports.entrySet()) {
            Class<?> port = entry.getKey();
            if (factory.getBeanNamesForType(port, true, false).length > 0) {
                continue;
            }
            registry.registerBeanDefinition(BEAN_NAME_PREFIX + port.getName(), definition(port, entry.getValue()));
            log.info("Feature \"{}\" turned off: {} answers 501 feature_disabled", entry.getValue(), port.getName());
        }
    }

    /**
     * The types that these configurations would define if they were active, read by Spring's
     * {@link ConfigurationClassPostProcessor} in a throwaway factory. No instances.
     */
    public Set<Class<?>> providedTypes(List<Class<?>> configurations) {
        return new LinkedHashSet<>(provided(configurations).values());
    }

    /**
     * The definitions (name → type) that these configurations would register, excluding Spring
     * infrastructure ({@link BeanDefinition#ROLE_INFRASTRUCTURE}: the post-processors that the throwaway
     * factory registers by default). No instances.
     */
    public Map<String, Class<?>> provided(List<Class<?>> configurations) {
        DefaultListableBeanFactory probe = new DefaultListableBeanFactory();
        probe.setBeanClassLoader(this.classLoader);
        // The scan exclude filters (TypeExcludeFilter) are BEANS of the real context: without them, the
        // throwaway factory would see what the real context discards (the TestApplication of the former modules, on the
        // test classpath — measured on 2026-11-05: R2dbcConfiguration attributed to eight flags instead of one).
        if (this.excludeFiltersSource != null) {
            for (String name : this.excludeFiltersSource.getBeanNamesForType(TypeExcludeFilter.class, false, false)) {
                Object filter = this.excludeFiltersSource.getSingleton(name);
                if (filter != null && !probe.containsSingleton(name)) {
                    probe.registerSingleton(name, filter);
                }
            }
        }
        AnnotatedBeanDefinitionReader reader = new AnnotatedBeanDefinitionReader(probe, this.environment);
        reader.setBeanNameGenerator(FullyQualifiedAnnotationBeanNameGenerator.INSTANCE);
        configurations.forEach(reader::register);
        ConfigurationClassPostProcessor parser = new ConfigurationClassPostProcessor();
        parser.setEnvironment(this.environment);
        parser.setResourceLoader(this.resourceLoader);
        parser.setBeanClassLoader(this.classLoader);
        parser.setBeanNameGenerator(FullyQualifiedAnnotationBeanNameGenerator.INSTANCE);
        parser.postProcessBeanDefinitionRegistry(probe);
        Map<String, Class<?>> definitions = new LinkedHashMap<>();
        for (String name : probe.getBeanDefinitionNames()) {
            if (probe.getBeanDefinition(name).getRole() == BeanDefinition.ROLE_INFRASTRUCTURE) {
                continue;
            }
            try {
                Class<?> type = probe.getType(name, false);
                if (type != null) {
                    definitions.put(name, type);
                }
            } catch (RuntimeException | LinkageError unresolvable) {
                log.debug("Type of {} not resolved in the throwaway factory: {}", name, unresolvable.toString());
            }
        }
        return definitions;
    }

    /**
     * The ports among these types: their {@code graal.systems.*} interfaces (outside {@code app}) that
     * declare at least one abstract method — a constants interface is not a port.
     */
    static Set<Class<?>> ports(Set<Class<?>> types) {
        Set<Class<?>> ports = new LinkedHashSet<>();
        for (Class<?> type : types) {
            Set<Class<?>> candidates = new LinkedHashSet<>(ClassUtils.getAllInterfacesForClassAsSet(type));
            if (type.isInterface()) {
                candidates.add(type);
            }
            for (Class<?> candidate : candidates) {
                if (candidate.getName().startsWith("graal.systems.")
                        && !candidate.getName().startsWith("graal.systems.app.")
                        && Arrays.stream(candidate.getMethods()).anyMatch(DisabledModulePorts::isAbstract)) {
                    ports.add(candidate);
                }
            }
        }
        return ports;
    }

    /** The ports that this type provides (see {@link #ports(Set)}). */
    public static Set<Class<?>> portsOf(Class<?> type) {
        return ports(Set.of(type));
    }

    private static boolean isAbstract(Method method) {
        return Modifier.isAbstract(method.getModifiers());
    }

    @SuppressWarnings("unchecked")
    static RootBeanDefinition definition(Class<?> port, String feature) {
        RootBeanDefinition definition = new RootBeanDefinition((Class<Object>) port, () -> stub(port, feature));
        definition.setTargetType(port);
        definition.setAttribute(FeatureDisabledException.CODE, feature);
        return definition;
    }

    /** The stub of a port: 501 {@code feature_disabled} for {@code feature}. */
    public static Object stub(Class<?> port, String feature) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "501 feature_disabled " + feature + " (" + port.getName() + ")";
                    default -> throw new UnsupportedOperationException(method.toString());
                };
            }
            if (method.isDefault()) {
                // Not InvocationHandler.invokeDefault: in a native image it calls by reflection the private method
                // `proxyClassLookup` of the GENERATED proxy class, which no declaration can name
                // (measured on 2026-11-07, flags-native.sh, `graal.iam.domain.enabled=false`: RbacService, response
                // never returned). A MethodHandle on the PORT only requires reflection on the port, declared at build
                // (RuntimeFlagIndexAotProcessor#registerStubHints).
                Class<?> declaring = method.getDeclaringClass();
                return MethodHandles.privateLookupIn(declaring, MethodHandles.lookup())
                        .unreflectSpecial(method, declaring)
                        .bindTo(proxy)
                        .invokeWithArguments(args == null ? new Object[0] : args);
            }
            Class<?> returned = method.getReturnType();
            if (Mono.class.isAssignableFrom(returned)) {
                return Mono.error(new FeatureDisabledException(feature));
            }
            if (Publisher.class.isAssignableFrom(returned)) {
                return Flux.error(new FeatureDisabledException(feature));
            }
            if (CompletionStage.class.isAssignableFrom(returned)) {
                return CompletableFuture.failedFuture(new FeatureDisabledException(feature));
            }
            if ((returned == boolean.class || returned == Boolean.class)
                    && (method.getName().startsWith("isSupported") || method.getName().startsWith("supports"))) {
                return true;
            }
            throw new FeatureDisabledException(feature);
        };
        return Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[]{port}, handler);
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
