package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/**
 * What an import wrote (ADR 0137). An import stops at the first item that is refused: what is written stays, and the same
 * import again finishes the work.
 *
 * @param items one for each item of the plan, in its order
 */
public record ProjectImportResult(List<Item> items) {

    public enum Outcome {CREATED, UPDATED, UNCHANGED, REFUSED, NOT_REACHED}

    /**
     * @param id    the identifier of the object in the project; {@code null} when it was not written
     * @param error the code and the message of the refusal; {@code null} otherwise
     */
    public record Item(ProjectBundle.Kind kind, String name, Outcome outcome, String id, String error) {
    }

    public ProjectImportResult {
        items = List.copyOf(items);
    }

    public boolean complete() {
        return this.items.stream().noneMatch(i -> i.outcome() == Outcome.REFUSED || i.outcome() == Outcome.NOT_REACHED);
    }
}
