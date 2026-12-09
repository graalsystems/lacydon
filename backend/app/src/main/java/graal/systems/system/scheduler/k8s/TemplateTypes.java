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
 * Les discriminants de type que les gabarits lisent A LA PLACE d'un nom de classe Java.
 *
 * <p>Les gabarits comparaient {@code job.options.class.name} et {@code task.class.name} a 96 FQCN
 * {@code "graal.systems.system.XxxOptions"} : des chaines que le compilateur ne voit pas. Un
 * renommage de paquet compilait, demarrait, et chaque {@code <#if>} devenait faux sans bruit. Ils
 * comparent desormais le nom JSON du type ({@link JsonTypeNames}, le {@code @JsonTypeName} que
 * l'API expose) : {@code jobType == "spark"}, {@code taskType == "job"}.</p>
 *
 * <p>Invariant : tout modele qui porte un {@code job} porte son {@code jobType}.</p>
 */
final class TemplateTypes {

    /** Le nom JSON des options du job du modele : {@code spark}, {@code database-migration}... */
    static final String JOB_TYPE = "jobType";

    private TemplateTypes() {
    }

    /**
     * Pose {@code jobType}, lu AU MOMENT DU RENDU sur le job du modele. Paresseux expres :
     * {@code preLowCode} remplace le job du modele par sa traduction (pyspark, pandas...) puis rend
     * des gabarits ; un discriminant calcule a la creation du modele dirait alors {@code lowcode}
     * sur un job devenu {@code spark}, sans bruit.
     */
    static Map<String, Object> withJobType(Map<String, Object> root) {
        root.put(JOB_TYPE, (TemplateScalarModel) () -> JsonTypeNames.of(((Job) root.get("job")).getOptions()));
        return root;
    }
}
