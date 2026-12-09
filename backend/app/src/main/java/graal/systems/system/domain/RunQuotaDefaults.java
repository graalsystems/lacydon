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
 * Le plafond PAR DÉFAUT d'un locataire pour la somme de ses runs en cours (décision D6 du 2026-10-27) :
 * {@value Quotas#RUNS_CPU_MAX} (vCPU, défaut 8) et {@value Quotas#RUNS_MEMORY_MAX} (Gio, défaut 16), réglés par le
 * chart ({@code api.runQuotas} → {@code GRAAL_QUOTA_RUNS_CPU_MAX}, {@code GRAAL_QUOTA_RUNS_MEMORY_MAX}).
 *
 * <p>Ils remplacent la limite de la ligne de portée {@code default} de {@code s_system.quota} (seedée à 4 et 16 par
 * {@code job-updates-1.8-quotas-runs}), et en tiennent lieu si elle a disparu : le défaut s'applique toujours. L'ordre
 * de {@link QuotaManager} ne change pas — portée {@code tenant} (l'administrateur de la plateforme, pour un
 * locataire), puis {@code sku}, puis ce défaut.</p>
 *
 * <p>Un entier strictement positif. Une valeur VIDE n'est pas « pas de valeur » (la variable présente et vide
 * l'emporte sur le défaut de {@code ${VAR:8}}) : vide, non numérique ou nul, le démarrage s'arrête en nommant la
 * variable — jamais un plafond levé en silence.</p>
 */
@Component
public class RunQuotaDefaults {

    public static final String CPU_PROPERTY = "graal.quotas.runs.cpu-max";
    public static final String MEMORY_PROPERTY = "graal.quotas.runs.memory-max";

    /** La ligne de portée {@code default} que ce réglage remplace (et dont il tient lieu). */
    static final String DEFAULT_SCOPE = "default";

    private final Map<String, Integer> limits;

    public RunQuotaDefaults(String cpu, String memory) {
        this(cpu, memory, "8", "4096", "2");
    }

    /**
     * ADR 0105, lot H7 : les plafonds du pont YARN ({@code graal.yarn.max-*}, les MÊMES propriétés que
     * {@code YarnBridgeSettings}) tiennent lieu de ligne {@code default} des clés {@code yarn.*} : l'administrateur de
     * la plateforme peut donc poser, pour un locataire, un plafond plus bas (jamais plus haut : le réglage reste la borne).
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
            // traité ci-dessous
        }
        throw new IllegalArgumentException(property + " (" + variable + ") = « " + value
                + " » : entier strictement positif attendu (plafond par défaut d'un locataire : décision D6, ADR 0105 H7)");
    }

    /** Les clés réglées et leur plafond par défaut, dans l'ordre (vCPU, puis Gio). */
    public Map<String, Integer> limits() {
        return this.limits;
    }

    /** Vrai si la clé a un défaut de plateforme réglé ici. */
    public boolean covers(String key) {
        return key != null && this.limits.containsKey(key);
    }

    /** Une ligne de portée {@code default} d'une clé réglée prend le plafond du réglage ; toute autre est rendue telle quelle. */
    public Quota apply(Quota quota) {
        if (quota != null && DEFAULT_SCOPE.equals(quota.getScope()) && covers(quota.getKey())) {
            quota.setLimit(this.limits.get(quota.getKey()));
        }
        return quota;
    }

    /** La ligne de portée {@code default} dont le réglage tient lieu quand la base n'en a pas (supprimée à la main). */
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
