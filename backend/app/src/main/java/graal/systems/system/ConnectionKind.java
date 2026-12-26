package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * A kind of database that an add-on module declares, as {@code GET /connections/kinds} lists it (ADR 0140): what
 * the console needs to offer it. {@code database} is {@code none}, {@code optional} or {@code required};
 * {@code driver_instructions} is present only when the driver is missing.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ConnectionKind(
        @JsonProperty("id") String id,
        @JsonProperty("label") String label,
        @JsonProperty("database") String database,
        @JsonProperty("default_port") int defaultPort,
        @JsonProperty("default_ssl_mode") String defaultSslMode,
        @JsonProperty("ssl_modes") List<SslMode> sslModes,
        @JsonProperty("uses") List<String> uses,
        @JsonProperty("driver_present") boolean driverPresent,
        @JsonProperty("driver_instructions") String driverInstructions,
        @JsonProperty("verified") boolean verified) {

    /** An encryption mode the kind knows, and the port of a connection that gives none with it. */
    public record SslMode(
            @JsonProperty("mode") String mode,
            @JsonProperty("default_port") int defaultPort) {
    }
}
