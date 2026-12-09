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
import lombok.EqualsAndHashCode;

/**
 * Un job SQL (F3.3, lot L05) : une instruction de LECTURE exécutée sur un entrepôt du locataire par la
 * façade SQL de graal-api (son classifieur, sa garde de plan Trino), sans pod. Le résultat va :
 * <ul>
 *   <li>{@code output = "table"} : dans une table Iceberg du schéma de l'entrepôt ({@code CREATE TABLE
 *       … AS}), Trino de la plateforme seulement ;</li>
 *   <li>{@code output = "file"} (défaut) : dans un fichier CSV ou JSON (une ligne par enregistrement) du
 *       lac de données du locataire, sous {@code path} (défaut {@code sql-results/<job>/<run>/}).</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class SqlOptions extends Options {

    public static final String OUTPUT_FILE = "file";
    public static final String OUTPUT_TABLE = "table";
    public static final String MODE_CREATE = "create";
    public static final String MODE_REPLACE = "replace";
    public static final String FORMAT_CSV = "csv";
    public static final String FORMAT_JSON = "json";

    private String datawarehouseId;
    private String statement;
    private String output = OUTPUT_FILE;
    private String table;
    private String mode = MODE_CREATE;
    private String format = FORMAT_CSV;
    private String path;
    private Integer maxRows;
}
