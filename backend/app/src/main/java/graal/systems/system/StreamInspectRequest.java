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

/** The body of {@code POST /streams/{id}/inspect}: without a topic, the list of topics; with one, its partitions and last messages. */
@Data
public class StreamInspectRequest implements Serializable {
    /** Topic name; when absent, the topics are listed. */
    private String topic;
    /** Last messages to read, 1 to 100 (default 20). */
    private Integer limit;
}
