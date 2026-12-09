package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.app.modules.RuntimeFlagFallback;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.annotation.MergedAnnotation;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.type.MethodMetadata;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Ce que chaque définition de bean doit à une décision prise AU DÉMARRAGE (chantier natif, ADR 0107, lots 3 à 6) :
 * les drapeaux {@code @RuntimeFlag} qui la fournissent, les {@link RuntimeCondition} qu'elle porte, et le drapeau dont
 * elle est le bouchon ({@link RuntimeFlagFallback}). {@link RuntimeFlagGate} le lit au démarrage et retire les
 * définitions dont la garde est fausse.
 *
 * <h2>D'où vient l'index</h2>
 * <ul>
 *   <li><b>Drapeaux</b> : de l'analyse EXACTE des configurations de chaque drapeau ({@link DisabledModulePorts#provided},
 *       le {@code ConfigurationClassPostProcessor} de Spring dans une fabrique jetable : imports, balayages et leurs
 *       filtres, méthodes {@code @Bean}). Une définition fournie par plusieurs drapeaux n'est retirée que s'ils sont
 *       TOUS coupés ; une définition aussi fournie par une configuration sans drapeau ne l'est jamais. Pas de règle
 *       approchée (paquet) : les configurations S3 de quatre drapeaux partagent un paquet.</li>
 *   <li><b>Conditions et bouchons</b> : des métadonnées d'annotation des définitions (méthode {@code @Bean}, puis classe
 *       qui la déclare ou classe du composant).</li>
 * </ul>
 * <p>Sur la JVM, l'index est calculé au démarrage (l'analyse des drapeaux seulement si l'un d'eux est coupé). En mode
 * AOT, les définitions ne portent plus de métadonnées et une image native ne saurait pas relire les classes : l'index
 * est calculé AU BUILD par {@link RuntimeFlagIndexAotProcessor} et écrit dans {@value #RESOURCE}.</p>
 */
public final class RuntimeFlagIndex {

    /** L'index produit au build par l'AOT de Spring. */
    public static final String RESOURCE = "META-INF/graal/runtime-flag-index.tsv";

    private static final String HEADER = "# Index des drapeaux et conditions décidés au démarrage (ADR 0107), écrit par l'AOT de graal.\n"
            + "# bean <TAB> type <TAB> drapeaux qui le fournissent (OU) <TAB> conditions (ET) <TAB> drapeau dont il est le bouchon\n";

    /** Une condition sur une propriété, règle de {@code @ConditionalOnProperty} ou « non vide ». */
    public record Condition(String property, String havingValue, boolean matchIfMissing, boolean nonBlank) {

        static Condition of(MergedAnnotation<RuntimeCondition> annotation) {
            return new Condition(annotation.getString("name"), annotation.getString("havingValue"),
                    annotation.getBoolean("matchIfMissing"), annotation.getBoolean("nonBlank"));
        }

        public boolean matches(PropertyResolver environment) {
            String value = environment.getProperty(this.property);
            if (this.nonBlank) {
                // « <no value> » : ce qu'Infisical pose pour une clé déclarée sans valeur (StripeConfigured le refusait).
                return value != null && !value.isBlank() && !"<no value>".equals(value.trim());
            }
            return value == null ? this.matchIfMissing : value.equalsIgnoreCase(this.havingValue);
        }

        @Override
        public String toString() {
            return this.nonBlank ? this.property + " non vide" : this.property + "=" + this.havingValue
                    + (this.matchIfMissing ? " (ou absente)" : "");
        }

        String write() {
            return this.property + "|" + this.havingValue + "|" + this.matchIfMissing + "|" + this.nonBlank;
        }

        static Condition read(String text) {
            String[] cells = text.split("\\|", -1);
            return new Condition(cells[0], cells[1], Boolean.parseBoolean(cells[2]), Boolean.parseBoolean(cells[3]));
        }
    }

    /** La garde d'une définition. */
    public record Entry(String bean, String type, Set<String> flags, List<Condition> conditions, String fallbackOf) {

        Entry merge(Entry other) {
            Set<String> flags = new LinkedHashSet<>(this.flags);
            flags.addAll(other.flags);
            List<Condition> conditions = new ArrayList<>(this.conditions);
            other.conditions.stream().filter(c -> !conditions.contains(c)).forEach(conditions::add);
            return new Entry(this.bean, this.type.isEmpty() ? other.type : this.type, flags, conditions,
                    this.fallbackOf != null ? this.fallbackOf : other.fallbackOf);
        }
    }

    private final Map<String, Entry> entries;

    RuntimeFlagIndex(Map<String, Entry> entries) {
        this.entries = entries;
    }

    public Map<String, Entry> entries() {
        return this.entries;
    }

    public RuntimeFlagIndex merge(RuntimeFlagIndex other) {
        Map<String, Entry> merged = new TreeMap<>(this.entries);
        other.entries.forEach((bean, entry) -> merged.merge(bean, entry, Entry::merge));
        return new RuntimeFlagIndex(merged);
    }

    // --- construction -------------------------------------------------------------------------

    /**
     * La part « drapeaux » : chaque définition que les configurations d'un drapeau à l'exécution fournissent, d'après
     * l'analyse exacte. Ce que les configurations SANS drapeau fournissent aussi n'est attribué à aucun drapeau.
     */
    public static RuntimeFlagIndex flags(DisabledModulePorts probe) {
        Map<String, Entry> entries = new TreeMap<>();
        for (RuntimeFlags.Flag flag : RuntimeFlags.flags()) {
            probe.provided(flag.configurations()).forEach((bean, type) -> entries.merge(bean,
                    new Entry(bean, type.getName(), Set.of(flag.name()), List.of(), null), Entry::merge));
        }
        List<Class<?>> always = RuntimeFlags.alwaysConfigurations();
        if (!always.isEmpty()) {
            probe.provided(always).keySet().forEach(entries::remove);
        }
        return new RuntimeFlagIndex(entries);
    }

    /** La part « conditions et bouchons », lue dans les métadonnées des définitions de cette fabrique. */
    public static RuntimeFlagIndex annotations(ConfigurableListableBeanFactory factory) {
        Map<String, Entry> entries = new TreeMap<>();
        for (String bean : factory.getBeanDefinitionNames()) {
            BeanDefinition definition = factory.getBeanDefinition(bean);
            if (!(definition instanceof AnnotatedBeanDefinition annotated)) {
                continue;
            }
            List<MergedAnnotations> sources = new ArrayList<>();
            MethodMetadata method = annotated.getFactoryMethodMetadata();
            if (method != null) {
                sources.add(method.getAnnotations());
            }
            // Pour une méthode @Bean : la classe qui la déclare ; pour un composant : sa classe.
            sources.add(annotated.getMetadata().getAnnotations());
            List<Condition> conditions = new ArrayList<>();
            String fallback = null;
            for (MergedAnnotations annotations : sources) {
                MergedAnnotation<RuntimeCondition> condition = annotations.get(RuntimeCondition.class);
                if (condition.isPresent() && !conditions.contains(Condition.of(condition))) {
                    conditions.add(Condition.of(condition));
                }
                MergedAnnotation<RuntimeFlagFallback> of = annotations.get(RuntimeFlagFallback.class);
                if (of.isPresent() && fallback == null) {
                    fallback = of.getString("value");
                }
            }
            if (!conditions.isEmpty() || fallback != null) {
                entries.put(bean, new Entry(bean, "", Set.of(), List.copyOf(conditions), fallback));
            }
        }
        return new RuntimeFlagIndex(entries);
    }

    // --- forme écrite --------------------------------------------------------------------------

    public String write() {
        StringBuilder out = new StringBuilder(HEADER);
        for (Entry entry : this.entries.values()) {
            out.append(entry.bean()).append('\t').append(entry.type()).append('\t')
                    .append(String.join(",", entry.flags())).append('\t')
                    .append(String.join(";", entry.conditions().stream().map(Condition::write).toList())).append('\t')
                    .append(entry.fallbackOf() == null ? "" : entry.fallbackOf()).append('\n');
        }
        return out.toString();
    }

    public static RuntimeFlagIndex read(String text) {
        Map<String, Entry> entries = new TreeMap<>();
        for (String line : text.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cells = line.split("\t", -1);
            Set<String> flags = cells[2].isEmpty() ? Set.of() : new LinkedHashSet<>(Arrays.asList(cells[2].split(",")));
            List<Condition> conditions = cells[3].isEmpty() ? List.of()
                    : Arrays.stream(cells[3].split(";")).map(Condition::read).toList();
            entries.put(cells[0], new Entry(cells[0], cells[1], flags, conditions, cells[4].isEmpty() ? null : cells[4]));
        }
        return new RuntimeFlagIndex(entries);
    }

    /** L'index écrit au build, s'il est sur le classpath (mode AOT), sinon {@code null}. */
    public static RuntimeFlagIndex generated(ClassLoader classLoader) {
        try (InputStream in = classLoader.getResourceAsStream(RESOURCE)) {
            return in == null ? null : read(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Index des drapeaux illisible : " + RESOURCE, unreadable);
        }
    }

    @Override
    public String toString() {
        Map<String, Integer> byGuard = new LinkedHashMap<>();
        this.entries.values().forEach(e -> {
            e.flags().forEach(f -> byGuard.merge(f, 1, Integer::sum));
            e.conditions().forEach(c -> byGuard.merge(c.toString(), 1, Integer::sum));
        });
        return this.entries.size() + " définitions sous garde " + byGuard;
    }
}
