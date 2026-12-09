package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Which SQL engine serves a data warehouse (ADR 0100, lot 2). A {@code trino} warehouse is either a SCHEMA of the
 * platform's Trino (D-O12, ADR 0020 §3) or a DEDICATED Trino deployed by graal in the namespace of a trusted
 * infrastructure of the tenant; a {@code starburst} warehouse is always dedicated. The difference is persisted by the
 * server: a dedicated engine carries the host graal set at creation ({@link ManagedDataWarehouseOptions#getHost()}),
 * never chosen by the caller and never changed by a PATCH.
 */
public final class DataWarehouseEngines {

    /** The account graal-api reads a dedicated engine with: password file, read-only, never an administrator. */
    public static final String DEDICATED_USER = "graal_ro";
    /** The only catalog of a dedicated engine in lot 2 (generated data, no egress). */
    public static final String DEDICATED_CATALOG = "tpch";
    /** The HTTPS port of the coordinator of a dedicated engine (HTTP is for its nodes only). */
    public static final int DEDICATED_HTTPS_PORT = 8443;

    private DataWarehouseEngines() {
    }

    /** The Service of an engine graal deploys: {@code dw-<sig40>}, a letter first (DNS-1035). */
    public static String serviceName(String dataWarehouseId) {
        return "dw-" + graal.systems.core.Utils.sig40(dataWarehouseId);
    }

    /**
     * A dedicated Trino or Starburst, deployed by graal: managed, ON an infrastructure, host set by the server. The
     * infrastructure is required too (security review of #439): a host alone, on a row that has none, would point the
     * JDBC path of graal-api at an address nobody deployed.
     */
    public static boolean isDedicatedSqlEngine(DataWarehouse dataWarehouse) {
        return dataWarehouse != null
                && "managed".equals(dataWarehouse.getType())
                && hasText(dataWarehouse.getInfrastructureId())
                && isSqlEngine(dataWarehouse)
                && hasText(((ManagedDataWarehouseOptions) dataWarehouse.getOptions()).getHost());
    }

    /** A {@code trino} or {@code starburst} warehouse, whatever its type and wherever it runs. */
    public static boolean isSqlEngine(DataWarehouse dataWarehouse) {
        return dataWarehouse != null
                && (dataWarehouse.getOptions() instanceof TrinoOptions || dataWarehouse.getOptions() instanceof StarburstOptions);
    }

    /**
     * Forgets what only the server sets on a dedicated engine ({@code host}, {@code port}, {@code tls_certificate}): on
     * every {@code trino} or {@code starburst} written by a caller, whatever its {@code type} — the server sets them again
     * when it deploys a dedicated engine. On a JDBC engine (postgresql, mysql, mariadb…), {@code tls_certificate} only:
     * the server sets it when it deploys a managed database (ADR 0100, follow-up of lot 1).
     */
    public static void clearServerFields(DataWarehouse dataWarehouse) {
        if (isSqlEngine(dataWarehouse)) {
            ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
            options.setHost(null);
            options.setPort(null);
            options.setTlsCertificate(null);
        }
        // Le certificat d'une base gérée (postgresql, mysql, mariadb) n'est jamais celui d'un appelant : effacé sur
        // TOUT moteur JDBC, externe compris (graal-api n'épingle que celui d'une base qu'il a déployée).
        if (dataWarehouse != null && dataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions external) {
            external.setTlsCertificate(null);
        }
    }

    /** A schema of the platform's Trino: a {@code trino} warehouse that is not dedicated. */
    public static boolean isPlatformTrino(DataWarehouse dataWarehouse) {
        return dataWarehouse != null && dataWarehouse.getOptions() instanceof TrinoOptions && !isDedicatedSqlEngine(dataWarehouse);
    }

    /** A dedicated Trino (not a Starburst): the engine ADR 0104 serves the tenant's lake with. */
    public static boolean isDedicatedTrino(DataWarehouse dataWarehouse) {
        return isDedicatedSqlEngine(dataWarehouse) && dataWarehouse.getOptions() instanceof TrinoOptions;
    }

    /** The dedicated Trinos of a list, the oldest first (no date last, then by id: a stable order). */
    public static java.util.List<DataWarehouse> tenantTrinoCandidates(java.util.Collection<DataWarehouse> all) {
        return all.stream().filter(DataWarehouseEngines::isDedicatedTrino)
                .sorted(java.util.Comparator
                        .comparing(DataWarehouse::getCreated, java.util.Comparator.nullsLast(java.util.Comparator.<java.time.Instant>naturalOrder()))
                        .thenComparing(DataWarehouse::getId, java.util.Comparator.nullsLast(java.util.Comparator.<String>naturalOrder())))
                .toList();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
