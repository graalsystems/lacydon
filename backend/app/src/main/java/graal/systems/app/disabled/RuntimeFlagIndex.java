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
 * What each bean definition owes to a decision taken AT STARTUP (native workstream, ADR 0107, lots 3 to 6):
 * the {@code @RuntimeFlag} flags that provide it, the {@link RuntimeCondition} it carries, and the flag whose
 * stub it is ({@link RuntimeFlagFallback}). {@link RuntimeFlagGate} reads it at startup and removes the
 * definitions whose guard is false.
 *
 * <h2>Where the index comes from</h2>
 * <ul>
 *   <li><b>Flags</b>: from the EXACT analysis of each flag's configurations ({@link
 *       DisabledModulePorts#provided}, Spring's {@code ConfigurationClassPostProcessor} in a throwaway factory:
 *       imports, scans and their filters, {@code @Bean} methods). A definition provided by several flags is only
 *       removed if they are ALL off; a definition also provided by a configuration without a flag never is. No
 *       approximate rule (package): the S3 configurations of four flags share one package.</li>
 *   <li><b>Conditions and stubs</b>: from the annotation metadata of the definitions ({@code @Bean} method, then
 *       the class that declares it or the component class).</li>
 * </ul>
 * <p>On the JVM, the index is computed at startup (the flag analysis only if one of them is off). In AOT
 * mode, the definitions no longer carry metadata and a native image could not re-read the classes: the index
 * is computed AT BUILD by {@link RuntimeFlagIndexAotProcessor} and written to {@value #RESOURCE}.</p>
 */
public final class RuntimeFlagIndex {

    /** The index produced at build by Spring AOT. */
    public static final String RESOURCE = "META-INF/graal/runtime-flag-index.tsv";

    private static final String HEADER = "# Index of the flags and conditions decided at startup (ADR 0107), written by graal's AOT.\n"
            + "# bean <TAB> type <TAB> flags that provide it (OR) <TAB> conditions (AND) <TAB> flag it is the stub of\n";

    /** A condition on a property, {@code @ConditionalOnProperty} rule or "non-empty". */
    public record Condition(String property, String havingValue, boolean matchIfMissing, boolean nonBlank) {

        static Condition of(MergedAnnotation<RuntimeCondition> annotation) {
            return new Condition(annotation.getString("name"), annotation.getString("havingValue"),
                    annotation.getBoolean("matchIfMissing"), annotation.getBoolean("nonBlank"));
        }

        public boolean matches(PropertyResolver environment) {
            String value = environment.getProperty(this.property);
            if (this.nonBlank) {
                // "<no value>": what Infisical sets for a key declared without a value (StripeConfigured refused it).
                return value != null && !value.isBlank() && !"<no value>".equals(value.trim());
            }
            return value == null ? this.matchIfMissing : value.equalsIgnoreCase(this.havingValue);
        }

        @Override
        public String toString() {
            return this.nonBlank ? this.property + " not empty" : this.property + "=" + this.havingValue
                    + (this.matchIfMissing ? " (or absent)" : "");
        }

        String write() {
            return this.property + "|" + this.havingValue + "|" + this.matchIfMissing + "|" + this.nonBlank;
        }

        static Condition read(String text) {
            String[] cells = text.split("\\|", -1);
            return new Condition(cells[0], cells[1], Boolean.parseBoolean(cells[2]), Boolean.parseBoolean(cells[3]));
        }
    }

    /** The guard of a definition. */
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
     * The "flags" part: each definition that the configurations of a run-time flag provide, according to
     * the exact analysis. What the configurations WITHOUT a flag also provide is not attributed to any flag.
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

    /** The "conditions and stubs" part, read from the metadata of this factory's definitions. */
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
            // For a @Bean method: the class that declares it; for a component: its class.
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

    // --- written form --------------------------------------------------------------------------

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

    /** The index written at build, if it is on the classpath (AOT mode), otherwise {@code null}. */
    public static RuntimeFlagIndex generated(ClassLoader classLoader) {
        try (InputStream in = classLoader.getResourceAsStream(RESOURCE)) {
            return in == null ? null : read(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unreadable flag index: " + RESOURCE, unreadable);
        }
    }

    @Override
    public String toString() {
        Map<String, Integer> byGuard = new LinkedHashMap<>();
        this.entries.values().forEach(e -> {
            e.flags().forEach(f -> byGuard.merge(f, 1, Integer::sum));
            e.conditions().forEach(c -> byGuard.merge(c.toString(), 1, Integer::sum));
        });
        return this.entries.size() + " guarded definitions " + byGuard;
    }
}
