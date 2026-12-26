package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectBundle.Reference;

import java.util.Map;

/**
 * What the person who imports decides (ADR 0137).
 *
 * @param names          what a reference of the bundle is called in the target; one that is not here keeps its name
 * @param startSchedules false: an item the import creates is written without its time schedule, one it updates keeps the
 *                       schedule the target has. A copy of a project must not run its jobs a second time by surprise.
 *                       A new {@code object_created} trigger is then written disabled, for the same reason (its schedule is
 *                       the arrival of files); one that is updated stays enabled or disabled as it is
 */
public record ProjectImportChoices(Map<Reference, Reference> names, boolean startSchedules) {

    public ProjectImportChoices {
        names = Map.copyOf(names);
    }

    public Reference inTarget(Reference reference) {
        return this.names.getOrDefault(reference, reference);
    }
}
