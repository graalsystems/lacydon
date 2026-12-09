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
 * La porte des drapeaux et conditions DÉCIDÉS AU DÉMARRAGE (chantier natif, ADR 0107).
 *
 * <p>L'AOT de Spring, préalable à une image GraalVM native, grave au build le graphe des beans : une
 * {@code @ConditionalOnProperty} y est évaluée une fois pour toutes. Les drapeaux de modules ({@code @RuntimeFlag})
 * et les conditions hors modules ({@code @RuntimeCondition}) laissent donc TOUT dans le graphe gravé, et cette porte,
 * au démarrage, RETIRE les définitions dont la garde est fausse — avant qu'aucune ne soit instanciée. Le résultat est
 * celui de l'ancienne condition : la configuration coupée n'existe pas, ses tâches de fond ne démarrent pas, ses
 * filtres et ses routes ne servent rien. Puis, comme {@link DisabledModulePorts} le faisait pour une configuration
 * absente, un bouchon 501 {@code feature_disabled} est posé sur chaque port d'un drapeau coupé que plus aucune
 * définition ne fournit, et les bouchons écrits à la main ({@code @RuntimeFlagFallback}) restent.</p>
 *
 * <p>Qui fournit quoi : {@link RuntimeFlagIndex} — calculé ici sur la JVM, écrit au build en mode AOT. Au build même
 * ({@code spring.aot.processing}), la porte ne retire rien : le graphe gravé doit être complet.</p>
 *
 * <p>Lots 1 et 2 (2026-11-04/05) remplaçaient les routeurs, filtres et ports APRÈS leur création
 * ({@code BeanPostProcessor}). Le passage des domaines, dépôts et tâches de fond (lots 3 et 4) l'a rendu
 * impossible : 246 ports exposés sous leur classe concrète, 22 tâches de fond. Retirer la définition est à la fois
 * plus simple et exactement l'ancien comportement.</p>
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
    private String source = "aucun";

    @Override
    public int getOrder() {
        // Avant les autres post-processeurs de définitions (DisabledModulePorts compte ce qui reste).
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
        if (Boolean.getBoolean("spring.aot.processing") || !(registry instanceof ConfigurableListableBeanFactory factory)) {
            return;
        }
        // Drapeau coupé → la propriété qui le coupe (lui-même, ou une propriété de sa cascade).
        Map<String, String> disabled = new LinkedHashMap<>();
        for (RuntimeFlags.Flag flag : RuntimeFlags.flags()) {
            String off = RuntimeFlags.disablingProperty(flag, this.environment);
            if (off != null) {
                disabled.put(flag.name(), off);
                log.info("Drapeau {} coupé au démarrage ({}={})", flag.name(), off, this.environment.getProperty(off));
            }
        }
        long start = System.nanoTime();
        RuntimeFlagIndex index = index(factory, !disabled.isEmpty());

        // 1. Retirer ce dont la garde est fausse.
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
            if (reason.startsWith("drapeau ") && !entry.type().isEmpty()) {
                // Le nom de la fonction : celui de la PROPRIÉTÉ qui coupe, comme quand la configuration était absente
                // (shared.kubernetes-core, pas system.baremetal-k8s qu'elle coupe en cascade).
                String off = disabled.get(reason.substring("drapeau ".length()));
                featureOfType.putIfAbsent(entry.type(), DisabledModulePorts.Flag.feature(off));
            }
        }

        // 2. Un bouchon 501 pour chaque port d'un drapeau coupé que plus rien ne fournit.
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
        // 3. Les bouchons ÉCRITS À LA MAIN (@RuntimeFlagFallback) d'un drapeau coupé restent en place : leurs ports au
        // journal, sous la fonction du drapeau. Sans cette ligne, rien ne dit d'un binaire natif qu'il les a gardés
        // (preuve « port » de tools/native/flags-native.sh).
        for (RuntimeFlagIndex.Entry entry : index.entries().values()) {
            String off = entry.fallbackOf() == null ? null : disabled.get(entry.fallbackOf());
            if (off == null || !registry.containsBeanDefinition(entry.bean())) {
                continue;
            }
            Class<?> type;
            try {
                type = factory.getType(entry.bean(), false);
            } catch (RuntimeException | LinkageError unresolvable) {
                // Un journal ne fait jamais échouer le démarrage : le bouchon reste en place, simplement non nommé.
                log.debug("Type du bouchon {} non résolu : {}", entry.bean(), unresolvable.toString());
                continue;
            }
            if (type != null) {
                for (Class<?> port : DisabledModulePorts.portsOf(type)) {
                    this.fallbacks.putIfAbsent(port.getName(), DisabledModulePorts.Flag.feature(off));
                }
            }
        }
        if (!this.removed.isEmpty() || !this.stubs.isEmpty()) {
            log.info("Décidé au démarrage en {} ms (index : {}) : {} définitions retirées, {} ports en 501 feature_disabled {}",
                    (System.nanoTime() - start) / 1_000_000, this.source, this.removed.size(), this.stubs.size(), this.stubs);
        }
        if (!this.fallbacks.isEmpty()) {
            log.info("Bouchons écrits à la main gardés (drapeau coupé), ports en 501 feature_disabled {}", this.fallbacks);
        }
    }

    /** Pourquoi retirer cette définition, ou {@code null} pour la garder. */
    String reason(RuntimeFlagIndex.Entry entry, Set<String> disabledFlags) {
        if (!entry.flags().isEmpty() && disabledFlags.containsAll(entry.flags())) {
            return "drapeau " + entry.flags().iterator().next();
        }
        for (RuntimeFlagIndex.Condition condition : entry.conditions()) {
            if (!condition.matches(this.environment)) {
                return "condition " + condition + " fausse";
            }
        }
        if (entry.fallbackOf() != null && !disabledFlags.contains(entry.fallbackOf())) {
            return "bouchon de " + entry.fallbackOf() + ", drapeau actif";
        }
        return null;
    }

    /**
     * L'index : écrit au build (mode AOT), sinon lu dans les définitions — et, seulement si un drapeau est coupé,
     * complété par l'analyse exacte de ses configurations.
     */
    RuntimeFlagIndex index(ConfigurableListableBeanFactory factory, boolean flagsNeeded) {
        RuntimeFlagIndex generated = RuntimeFlagIndex.generated(this.classLoader);
        if (generated != null) {
            this.source = RuntimeFlagIndex.RESOURCE;
            return generated;
        }
        RuntimeFlagIndex index = RuntimeFlagIndex.annotations(factory);
        this.source = "métadonnées des définitions";
        if (flagsNeeded) {
            DisabledModulePorts probe = new DisabledModulePorts();
            probe.setEnvironment(this.environment);
            probe.setResourceLoader(this.resourceLoader);
            probe.setBeanClassLoader(this.classLoader);
            probe.setExcludeFiltersSource(factory);
            index = index.merge(RuntimeFlagIndex.flags(probe));
            this.source += " + analyse des configurations des drapeaux";
        }
        return index;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    }

    /** Ce que la porte a retiré au démarrage (définition → raison). Pour les tests et le diagnostic. */
    public Map<String, String> removed() {
        return Collections.unmodifiableMap(this.removed);
    }

    /** Les ports mis en 501 (port → fonction). */
    public Map<String, String> stubs() {
        return Collections.unmodifiableMap(this.stubs);
    }

    /** Les ports servis par un bouchon écrit à la main ({@code @RuntimeFlagFallback}) d'un drapeau coupé (port → fonction). */
    public Map<String, String> fallbacks() {
        return Collections.unmodifiableMap(this.fallbacks);
    }

    /** D'où vient l'index utilisé. */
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
