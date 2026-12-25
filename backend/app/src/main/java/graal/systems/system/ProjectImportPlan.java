package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * What an import would write into a project (ADR 0137). Nothing is written while {@link #missing()} is not empty.
 *
 * @param changes one for each item of the bundle, in the order they would be written
 * @param missing what the bundle cites and the project cannot reach, or not without ambiguity
 * @param digest  of what would be written and of what it replaces: the same twice as long as neither has changed
 */
public record ProjectImportPlan(List<Change> changes, List<Missing> missing, String digest) {

    public enum Action {CREATE, UPDATE, UNCHANGED}

    /**
     * @param before           what the project holds under this name, written as in a bundle; {@code null} for a creation
     * @param after            what it would hold, written the same way
     * @param fields           where they differ; empty for a creation and when nothing changes
     * @param scheduleHeldBack the bundle has a time schedule that this import does not set ({@link ProjectImportChoices})
     */
    public record Change(ProjectBundle.Kind kind, String name, Action action, JsonNode before, JsonNode after, List<Field> fields,
                         boolean scheduleHeldBack) {
        public Change {
            fields = List.copyOf(fields);
        }
    }

    /**
     * @param path   a JSON Pointer in the body
     * @param before {@code null} when the field is added
     * @param after  {@code null} when it is removed
     */
    public record Field(String path, JsonNode before, JsonNode after) {
    }

    /** @param citedBy the items that need it, as {@code kind/name} */
    public record Missing(ProjectBundle.Reference reference, String reason, List<String> citedBy) {
        public Missing {
            citedBy = List.copyOf(citedBy);
        }
    }

    public ProjectImportPlan {
        changes = List.copyOf(changes);
        missing = List.copyOf(missing);
    }

    public boolean applicable() {
        return this.missing.isEmpty();
    }
}
