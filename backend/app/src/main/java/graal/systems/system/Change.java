package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;

@Data
public class Change implements Serializable {

    private String id;
    private String author;
    private String filename;
    private Instant executed;
    private String type;
    private Integer order;
    private String hash;
    private String description;
    private String comments;
    private String tag;

}
