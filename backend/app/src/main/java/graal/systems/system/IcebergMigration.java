package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The validation of an {@code iceberg-migration} job (ADR 0105, lot H4), on write. Identifiers (databases,
 * tables,
 * namespace) are allow-listed: the Spark script composes them into SQL, between backticks, without any other
 * escaping.
 */
public final class IcebergMigration {

    public static final List<String> ACTIONS = List.of("copy", "snapshot", "add_files", "migrate");
    public static final int MAX_TABLES = 100;

    private static final Pattern CONNECTION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_]{1,128}\\.[A-Za-z0-9_]{1,128}");

    private IcebergMigration() {
    }

    /** The effective action ({@code copy} by default). */
    public static String action(IcebergMigrationOptions options) {
        return StringUtils.isBlank(options.getAction()) ? "copy" : options.getAction().strip().toLowerCase(Locale.ROOT);
    }

    /** Validates and sets {@code options.connections} (metastore, then HDFS); no effect for another type. */
    public static void normalize(Job job) {
        if (job == null || !(job.getOptions() instanceof IcebergMigrationOptions options)) {
            return;
        }
        if (options.isGpu()) {
            throw invalid("GPU unavailable for the iceberg-migration runtime");
        }
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            throw invalid("docker_image: iceberg-migration runs the image of the platform");
        }
        List<String> connections = new ArrayList<>();
        connections.add(connectionId(options.getMetastoreConnectionId(), "metastore_connection_id", true));
        String hdfs = connectionId(options.getHdfsConnectionId(), "hdfs_connection_id", false);
        if (hdfs != null) {
            connections.add(hdfs);
        }
        tables(options);
        String action = action(options);
        if (!ACTIONS.contains(action)) {
            throw invalid("action: one of " + ACTIONS);
        }
        if ("migrate".equals(action) && !Boolean.TRUE.equals(options.getAllowMigrate())) {
            throw invalid("action migrate rewrites the tables IN the Hive metastore of the client: set allow_migrate to true");
        }
        // target_namespace is removed (2026-11-05): the Iceberg facade only opens t_<tenant> to the tenant, any other
        // value ended in 403 in the middle of the run. Refused here rather than silently ignored.
        if (StringUtils.isNotBlank(options.getTargetNamespace())) {
            throw invalid("target_namespace is retired: the Iceberg namespace is always the one of the tenant (t_<tenant>), remove the field");
        }
        options.setConnections(List.copyOf(new LinkedHashSet<>(connections)));
    }

    /** The {@code database.table} tables, distinct; explicit refusal if malformed. */
    public static List<String> tables(IcebergMigrationOptions options) {
        List<String> tables = options.getTables() == null ? List.of() : options.getTables();
        if (tables.isEmpty() || tables.size() > MAX_TABLES) {
            throw invalid("tables: 1 to " + MAX_TABLES + " Hive tables (database.table)");
        }
        Set<String> names = new LinkedHashSet<>();
        Set<String> targets = new LinkedHashSet<>();
        for (String table : tables) {
            if (table == null || !TABLE.matcher(table.strip()).matches()) {
                throw invalid("tables: database.table, letters, digits and _ only");
            }
            String t = table.strip();
            if (!names.add(t)) {
                continue;
            }
            // The target table keeps the table name: two databases with the same table name would collide.
            if (!targets.add(t.substring(t.indexOf('.') + 1).toLowerCase(Locale.ROOT))) {
                throw invalid("tables: two tables named " + t.substring(t.indexOf('.') + 1) + " would land on the same Iceberg table");
            }
        }
        return List.copyOf(names);
    }

    private static String connectionId(String id, String field, boolean required) {
        if (StringUtils.isBlank(id)) {
            if (required) {
                throw invalid(field + ": the id of a connection of the project");
            }
            return null;
        }
        if (!CONNECTION_ID.matcher(id.strip()).matches()) {
            throw invalid(field + ": [A-Za-z0-9-]{1,64}");
        }
        return id.strip();
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
