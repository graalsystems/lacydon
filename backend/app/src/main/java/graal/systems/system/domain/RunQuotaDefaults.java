package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;
import graal.systems.system.Quota;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A tenant's DEFAULT ceiling for the sum of its running runs (decision D6 of 2026-10-27):
 * {@value Quotas#RUNS_CPU_MAX} (vCPU, default 8) and {@value Quotas#RUNS_MEMORY_MAX} (GiB, default 16), set by
 * the
 * chart ({@code api.runQuotas} → {@code GRAAL_QUOTA_RUNS_CPU_MAX}, {@code GRAAL_QUOTA_RUNS_MEMORY_MAX}).
 *
 * <p>They replace the limit of the {@code default}-scoped row of {@code s_system.quota} (seeded to 4 and 16 by
 * {@code job-updates-1.8-quotas-runs}), and stand in for it if it has disappeared: the default always applies.
 * The order
 * of {@link QuotaManager} does not change — scope {@code tenant} (the platform administrator, for one
 * tenant), then {@code sku}, then this default.</p>
 *
 * <p>A strictly positive integer. An EMPTY value is not "no value" (the variable present and empty
 * wins over the default of {@code ${VAR:8}}): empty, non-numeric or zero, startup stops and names the
 * variable — never a ceiling lifted silently.</p>
 */
@Component
public class RunQuotaDefaults {

    public static final String CPU_PROPERTY = "graal.quotas.runs.cpu-max";
    public static final String MEMORY_PROPERTY = "graal.quotas.runs.memory-max";

    /** The {@code default}-scoped row that this setting replaces (and stands in for). */
    static final String DEFAULT_SCOPE = "default";

    private final Map<String, Integer> limits;

    public RunQuotaDefaults(String cpu, String memory) {
        this(cpu, memory, "8", "4096", "2");
    }

    /**
     * ADR 0105, lot H7: the ceilings of the YARN bridge ({@code graal.yarn.max-*}, the SAME properties as
     * {@code YarnBridgeSettings}) stand in for the {@code default} row of the {@code yarn.*} keys: the platform
     * administrator can therefore set, for one tenant, a lower ceiling (never higher: the setting remains the
     * bound).
     */
    @Autowired
    public RunQuotaDefaults(@Value("${" + CPU_PROPERTY + ":8}") String cpu,
                            @Value("${" + MEMORY_PROPERTY + ":16}") String memory,
                            @Value("${graal.yarn.max-containers:8}") String yarnContainers,
                            @Value("${graal.yarn.max-container-memory-mb:4096}") String yarnMemoryMb,
                            @Value("${graal.yarn.max-container-vcores:2}") String yarnVcores) {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put(Quotas.RUNS_CPU_MAX, parse(CPU_PROPERTY, "GRAAL_QUOTA_RUNS_CPU_MAX", cpu));
        map.put(Quotas.RUNS_MEMORY_MAX, parse(MEMORY_PROPERTY, "GRAAL_QUOTA_RUNS_MEMORY_MAX", memory));
        map.put(Quotas.YARN_CONTAINERS_MAX, parse("graal.yarn.max-containers", "GRAAL_YARN_MAX_CONTAINERS", yarnContainers));
        map.put(Quotas.YARN_CONTAINER_MEMORY_MAX, parse("graal.yarn.max-container-memory-mb", "GRAAL_YARN_MAX_CONTAINER_MEMORY_MB", yarnMemoryMb));
        map.put(Quotas.YARN_CONTAINER_VCORES_MAX, parse("graal.yarn.max-container-vcores", "GRAAL_YARN_MAX_CONTAINER_VCORES", yarnVcores));
        this.limits = Collections.unmodifiableMap(map);
    }

    static int parse(String property, String variable, String raw) {
        String value = raw == null ? "" : raw.trim();
        try {
            int parsed = Integer.parseInt(value);
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // handled below
        }
        throw new IllegalArgumentException(property + " (" + variable + ") is '" + value
                + "': strictly positive integer expected (default quota of a tenant: decision D6, ADR 0105 H7)");
    }

    /** The configured keys and their default ceiling, in order (vCPU, then GiB). */
    public Map<String, Integer> limits() {
        return this.limits;
    }

    /** True if the key has a platform default configured here. */
    public boolean covers(String key) {
        return key != null && this.limits.containsKey(key);
    }

    /** A {@code default}-scoped row of a configured key takes the ceiling of the setting; any other is returned as is. */
    public Quota apply(Quota quota) {
        if (quota != null && DEFAULT_SCOPE.equals(quota.getScope()) && covers(quota.getKey())) {
            quota.setLimit(this.limits.get(quota.getKey()));
        }
        return quota;
    }

    /** The {@code default}-scoped row that the setting stands in for when the database has none (deleted by hand). */
    public Quota synthesize(String key) {
        Quota quota = new Quota();
        quota.setId(key + "-default");
        quota.setKey(key);
        quota.setLevel("tenant");
        quota.setScope(DEFAULT_SCOPE);
        if (Quotas.RUNS_CPU_MAX.equals(key)) {
            quota.setName("Max CPU for running jobs");
            quota.setDescription("Max CPU reserved by all the running jobs of a tenant (in vCPU)");
        } else if (Quotas.YARN_CONTAINERS_MAX.equals(key)) {
            quota.setName("Max YARN containers per request");
            quota.setDescription("Max containers an ApplicationMaster may request at once through the YARN bridge");
        } else if (Quotas.YARN_CONTAINER_MEMORY_MAX.equals(key)) {
            quota.setName("Max memory of a YARN container");
            quota.setDescription("Max memory of one container started through the YARN bridge (in MiB)");
        } else if (Quotas.YARN_CONTAINER_VCORES_MAX.equals(key)) {
            quota.setName("Max vCPU of a YARN container");
            quota.setDescription("Max vCPU of one container started through the YARN bridge");
        } else {
            quota.setName("Max memory for running jobs");
            quota.setDescription("Max memory reserved by all the running jobs of a tenant (in GB)");
        }
        quota.setLimit(this.limits.get(key));
        return quota;
    }
}
