package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.Map;

/**
 * {@code POST /projects/{project_id}/imports/oozie} (ADR 0105, lot H5) : une application Oozie, en texte. Les jars
 * de {@code lib/} sont attendus en bibliothèques déjà déposées ({@code libraries} : nom du fichier → clé de la
 * bibliothèque) ; les scripts (HiveQL, shell) en {@code files} (nom → contenu). Essai à blanc par défaut.
 */
@Data
public class OozieImportRequest {
    private String workflowXml;
    private String coordinatorXml;
    private String bundleXml;
    /** {@code job.properties} : les valeurs des {@code ${…}}. */
    private Map<String, String> properties;
    private Map<String, String> files;
    private Map<String, String> libraries;
    /** Réécriture des chemins par préfixe ({@code hdfs://nn:8020/data} → {@code s3a://lac/hdfs/data}, plan de H3). */
    private Map<String, String> pathRewrites;
    /** Préfixe des noms des jobs et du workflow créés ; absent : le nom du workflow Oozie. */
    private String namePrefix;
    /** Le type d'instance des jobs créés (exigé pour appliquer). */
    private String instanceType;
    /** L'identité sous laquelle les jobs et le workflow tournent (exigée pour appliquer). */
    private String identityId;
    /** Où tournent les runs planifiés quand l'import porte un coordinateur (exigée alors pour appliquer, 2026-11-05). */
    private String infrastructureId;
    /** Faux : appliquer ; absent ou vrai : essai à blanc, rien n'est écrit. */
    private Boolean dryRun;
}
