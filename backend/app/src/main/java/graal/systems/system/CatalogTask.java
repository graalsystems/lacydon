// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.util.List;

/** An action on a data catalog, OpenMetadata today (ADR 0102). */
@Data
public class CatalogTask extends Task {
    public static final String OPENMETADATA = "openmetadata";

    private String provider;
    private String connectionId;
    private String action;
    private String pipeline;
    private Boolean wait;
    private String entity;
    private String entityType;
    private List<String> upstream;
    private Integer maxFailures;
    private Integer pollIntervalSeconds;
}
