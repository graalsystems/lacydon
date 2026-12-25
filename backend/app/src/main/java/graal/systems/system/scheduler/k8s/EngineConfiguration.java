package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The files a dedicated SQL engine is configured with when it restarts (ADR 0133, point 7).
 *
 * <p>Its pods keep the image they were created with, so its files stay as that image knows them. Two things follow the
 * platform: the access rules, whole, because what may be read must not depend on the day the engine was created; and the
 * addresses of the lake, because a restart is how an engine follows a platform, or a storage, that moved.</p>
 */
final class EngineConfiguration {

    /** The catalog of the lake; an engine created without the lake does not have it. */
    static final String LAKE = "iceberg.properties";

    private static final String COORDINATOR = "config-coordinator.properties";
    /** The only setting of the coordinator that belongs to the rules: which of them apply. */
    private static final String RULES_IN_FORCE = "access-control.config-files=";
    private static final Set<String> RULES = Set.of("access-control.properties", "access-control-opa.properties", "rules.json");

    private EngineConfiguration() {
    }

    /**
     * {@code present}: the files of the engine, none when they were lost; {@code today}: those an engine created now would
     * get. A file that only today's engines have is added: the volumes may name it.
     */
    static Map<String, String> restarted(Map<String, String> present, Map<String, String> today) {
        Map<String, String> files = new LinkedHashMap<>(today);
        present.forEach((file, content) -> {
            if (COORDINATOR.equals(file)) {
                files.put(file, withRulesOf(today.getOrDefault(file, ""), content));
            } else if (LAKE.equals(file)) {
                files.put(file, withValuesOf(today.getOrDefault(file, ""), content));
            } else if (!RULES.contains(file)) {
                files.put(file, content);
            }
        });
        return files;
    }

    /** The names of the files that were added, removed or rewritten. */
    static Set<String> changed(Map<String, String> before, Map<String, String> after) {
        Set<String> names = new TreeSet<>(before.keySet());
        names.addAll(after.keySet());
        names.removeIf(file -> Objects.equals(before.get(file), after.get(file)));
        return names;
    }

    private static String withRulesOf(String today, String present) {
        String others = present.lines().filter(line -> !line.startsWith(RULES_IN_FORCE)).map(line -> line + "\n").collect(Collectors.joining());
        return others + today.lines().filter(line -> line.startsWith(RULES_IN_FORCE)).map(line -> line + "\n").collect(Collectors.joining());
    }

    /** Each setting takes today's value; one the image of the engine may not know is not added. */
    private static String withValuesOf(String today, String present) {
        Map<String, String> settings = today.lines().filter(line -> line.contains("="))
                .collect(Collectors.toMap(EngineConfiguration::setting, line -> line, (first, last) -> last));
        return present.lines().map(line -> settings.getOrDefault(setting(line), line) + "\n").collect(Collectors.joining());
    }

    private static String setting(String line) {
        return line.substring(0, Math.max(0, line.indexOf('=')));
    }
}
