package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.time.Duration;

/**
 * The platform's Iceberg REST catalog, Apache Polaris (ADR 0087, which amends ADR 0084), as seen by
 * graal-api ({@code graal.iceberg.polaris.*}, {@code graal.iceberg.catalog}).
 *
 * @param mode            the switchover flag (ADR 0084 §5): {@link Mode#JDBC} (default) or {@link Mode#REST}
 * @param url             Polaris, qualified Service name, API port (empty = absent: nothing is projected)
 * @param catalog         the SINGLE catalog of the installation (the "warehouse" of Iceberg clients)
 * @param realm           the Polaris realm bootstrapped by the administration tool ({@code POLARIS})
 * @param shadowRegister  step 2: every table of the JDBC catalog is registered in Polaris
 * @param reconcileEvery  reconciliation period (leader replica)
 * @param storage         the storage profile declared at catalog creation
 * @param facadeFrozen    step 4.1: the JDBC facade refuses writes (explicit 503)
 */
public record PolarisSettings(Mode mode, String url, String catalog, String realm, boolean shadowRegister, Duration reconcileEvery,
                              Storage storage, boolean facadeFrozen, boolean reverse) {

    /** The {@code graal.iceberg.catalog} flag. */
    public enum Mode {
        JDBC, REST;

        /** {@code jdbc} or {@code rest}; any other value makes startup be refused (no silent fallback). */
        public static Mode parse(String value) {
            String v = StringUtils.trimToEmpty(value).toLowerCase(java.util.Locale.ROOT);
            return switch (v) {
                case "", "jdbc" -> JDBC;
                case "rest" -> REST;
                default -> throw new IllegalStateException("graal.iceberg.catalog is '" + value
                        + "': expected jdbc or rest (ADR 0084 §5)");
            };
        }
    }

    /**
     * The catalog's S3 profile (ADR 0087): credentials VENDED by AssumeRole (RGW's STS), bounded to the
     * table by Polaris. {@code endpoint} is the one Polaris VENDS to clients (runs, Trino),
     * {@code endpointInternal} the one Polaris itself reaches (empty = the same). The keys are those of the
     * RGW account with which Polaris does AssumeRole; graal-api uses them to READ metadata
     * (graal's catalog, reverse reconciliation), never to write.
     */
    public record Storage(String bucket, String keyPrefix, String endpoint, String endpointInternal, String region,
                          String stsRoleArn, String stsEndpoint, String accessKey, String secretKey) {

        public boolean credentialsPresent() {
            return StringUtils.isNoneBlank(this.accessKey, this.secretKey);
        }

        /** The RGW address as seen from Polaris. */
        public String internalEndpoint() {
            return StringUtils.defaultIfBlank(this.endpointInternal, this.endpoint);
        }

        /** Never the keys in a log or an exception. */
        @Override
        public String toString() {
            return "Storage[bucket=" + this.bucket + ", keyPrefix=" + this.keyPrefix + ", endpoint=" + this.endpoint
                    + ", endpointInternal=" + internalEndpoint() + ", role=" + this.stsRoleArn
                    + ", keys=" + (credentialsPresent() ? "***" : "absent") + "]";
        }
    }

    public boolean enabled() {
        return StringUtils.isNotBlank(this.url);
    }

    public boolean rest() {
        return this.mode == Mode.REST;
    }

    /** {@code http://…:8181} without a trailing slash. */
    public String base() {
        return StringUtils.removeEnd(StringUtils.trimToEmpty(this.url), "/");
    }

    /** The URI of the Iceberg REST catalog served by Polaris ({@code <base>/api/catalog}). */
    public String catalogUri() {
        return base() + "/api/catalog";
    }
}
