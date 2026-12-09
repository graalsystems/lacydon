package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.DbmateOptions;
import graal.systems.system.DbmatePrograms;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Le modèle d'un run {@code dbmate} (ADR 0118) pour {@code dbmate.run.sh.ftl}. Calculé par la MÊME méthode en
 * production ({@code KubernetesJobSchedulerAdapter.preDbmate}) et dans les tests ({@code TemplateModels}). Le dépôt
 * lui-même passe par {@link GitCloneModel} ({@code gitClone}).
 *
 * <ul>
 *   <li>{@code command} : {@code up} (ou {@code migrate}, son synonyme), {@code status}, {@code rollback} ;</li>
 *   <li>{@code migrationsDir}, {@code after}, {@code pythonPath} : relatifs au dépôt ;</li>
 *   <li>{@code noDumpSchema} : vrai par défaut ;</li>
 *   <li>{@code urlVar} : le NOM de la variable {@code <prefixe>_URL} de la liaison {@code destination} (ADR 0109), dont
 *       la valeur devient {@code DATABASE_URL} ; vide sans liaison (alors {@code DATABASE_URL} vient de l'environnement
 *       du job ou de ses secrets). La valeur n'entre jamais dans le modèle.</li>
 * </ul>
 */
final class DbmateRunModel {

    static final String MODEL = "dbmateRun";

    private DbmateRunModel() {
    }

    static Map<String, Object> model(DbmateOptions options) {
        Map<String, Object> model = new LinkedHashMap<>();
        String command = DbmatePrograms.command(options);
        model.put("command", command.equals("migrate") ? "up" : command);
        model.put("migrationsDir", DbmatePrograms.migrationsDir(options));
        model.put("noDumpSchema", options.getNoDumpSchema() == null || options.getNoDumpSchema());
        model.put("after", StringUtils.trimToEmpty(options.getAfter()));
        model.put("pythonPath", StringUtils.trimToEmpty(options.getPythonPath()));
        ConnectionBinding destination = DbmatePrograms.destination(options);
        model.put("urlVar", destination == null ? "" : ConnectionBindingRules.name(destination.getPrefix(), "URL"));
        return model;
    }
}
