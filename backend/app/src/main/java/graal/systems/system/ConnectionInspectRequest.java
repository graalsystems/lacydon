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

import java.io.Serializable;

/** The body of {@code POST …/connections/{id}/inspect}. */
@Data
public class ConnectionInspectRequest implements Serializable {
    /** Table ({@code schema.table} or {@code table}), file or folder relative to the base path; absent: the list. */
    private String object;
    /** Preview rows, 1 to 100 (default 20). */
    private Integer limit;
    /** Rows skipped before the preview, 0 to 1000 (default 0); {@code offset + limit} ≤ 1000. */
    private Integer offset;
}
