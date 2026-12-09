package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;

/**
 * La règle de cardinalité des métriques de graal-api, partagée par les tests : aucune clé de tag ne
 * nomme un locataire, un run, un job, un utilisateur ou un projet. Ces identifiants sont illimités ;
 * ils vont aux traces (attributs de span), aux journaux et en base.
 */
public final class MeterTagRules {

    private MeterTagRules() {
    }

    /**
     * {@code tenant*}, {@code run} / {@code run_*} / {@code runid}, {@code job_id}, {@code user*},
     * {@code project*} (casse et séparateurs ignorés). « run » est un MOT : {@code runtime} (le tag de
     * {@code jvm.info}) n'est pas un identifiant de run.
     */
    public static boolean forbidden(String key) {
        String k = key.toLowerCase(Locale.ROOT).replace('.', '_').replace('-', '_');
        return k.startsWith("tenant") || k.equals("run") || k.startsWith("run_") || k.equals("runid")
                || k.equals("job_id") || k.equals("jobid") || k.startsWith("user") || k.startsWith("project");
    }
}
