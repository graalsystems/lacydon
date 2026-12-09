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

/**
 * Le catalogue {@code hive} d'un Trino DÉDIÉ (ADR 0106, lot H2c) : le métastore Hive d'un projet, en LECTURE SEULE, et
 * la connexion {@code hdfs} du même projet où ses fichiers vivent (facultative : sans elle, seules les métadonnées se
 * lisent). Posé à la création du moteur, jamais changé ensuite ; le rattacher exige le droit d'écrire le projet.
 */
@Data
public class HiveCatalog {
    private String projectId;
    private String metastoreConnectionId;
    private String hdfsConnectionId;
}
