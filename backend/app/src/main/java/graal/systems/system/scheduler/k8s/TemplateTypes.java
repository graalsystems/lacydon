package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Job;
import graal.systems.system.json.JsonTypeNames;
import freemarker.template.TemplateScalarModel;

import java.util.Map;

/**
 * The type discriminants that the templates read INSTEAD OF a Java class name.
 *
 * <p>The templates compared {@code job.options.class.name} and {@code task.class.name} to 96 FQCNs
 * {@code "graal.systems.system.XxxOptions"}: strings that the compiler does not see. A
 * package rename compiled, started, and every {@code <#if>} silently became false. They
 * now compare the type's JSON name ({@link JsonTypeNames}, the {@code @JsonTypeName} that
 * the API exposes): {@code jobType == "spark"}, {@code taskType == "job"}.</p>
 *
 * <p>Invariant: every model that carries a {@code job} carries its {@code jobType}.</p>
 */
final class TemplateTypes {

    /** The JSON name of the options of the model's job: {@code spark}, {@code database-migration}... */
    static final String JOB_TYPE = "jobType";

    private TemplateTypes() {
    }

    /**
     * Sets {@code jobType}, read AT RENDERING TIME on the model's job. Lazy on purpose:
     * {@code preLowCode} replaces the model's job with its translation (pyspark, pandas...) then renders
     * templates; a discriminant computed when the model is created would then say {@code lowcode}
     * on a job that has become {@code spark}, silently.
     */
    static Map<String, Object> withJobType(Map<String, Object> root) {
        root.put(JOB_TYPE, (TemplateScalarModel) () -> JsonTypeNames.of(((Job) root.get("job")).getOptions()));
        return root;
    }
}
