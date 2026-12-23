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
 * The model of a {@code dbmate} run (ADR 0118) for {@code dbmate.run.sh.ftl}. Computed by the SAME method in
 * production ({@code KubernetesJobSchedulerAdapter.preDbmate}) and in tests ({@code TemplateModels}). The
 * repository itself goes through {@link GitCloneModel} ({@code gitClone}).
 *
 * <ul>
 *   <li>{@code command}: {@code up} (or {@code migrate}, its synonym), {@code status}, {@code rollback};</li>
 *   <li>{@code migrationsDir}, {@code after}, {@code pythonPath}: relative to the repository;</li>
 *   <li>{@code noDumpSchema}: true by default;</li>
 *   <li>{@code urlVar}: the NAME of the variable {@code <prefix>_URL} of the {@code destination} binding
 *   (ADR 0109), whose
 *       value becomes {@code DATABASE_URL}; empty without a binding (then {@code DATABASE_URL} comes from the
 *       job's environment or its secrets). The value never enters the model.</li>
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
