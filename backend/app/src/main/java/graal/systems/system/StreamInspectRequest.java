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

/** Le corps de {@code POST /streams/{id}/inspect} : sans sujet, la liste des sujets ; avec, ses partitions et ses derniers messages. */
@Data
public class StreamInspectRequest implements Serializable {
    /** Nom du sujet (topic) ; absent, les sujets sont listés. */
    private String topic;
    /** Derniers messages à lire, 1 à 100 (défaut 20). */
    private Integer limit;
}
