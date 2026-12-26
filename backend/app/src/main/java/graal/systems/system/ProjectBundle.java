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

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The definitions of a project, out of the platform (ADR 0137): what an export holds, what an import reads.
 *
 * <p>Nothing in it only means something here: an object is named, never identified, and what it cites is a
 * {@link Reference}. No secret either: a bundle names the secrets it needs.</p>
 *
 * @param format  {@link #FORMAT}; another one is refused, never guessed
 * @param project what describes the project itself: name, description, labels
 * @param items   sorted by kind, then by name
 * @param leftOut what the project holds and a bundle does not, by kind, with its number: never silent
 */
public record ProjectBundle(String format, JsonNode project, List<Item> items, Map<String, Integer> leftOut) {

    public static final String FORMAT = "graal.project/1";

    /** The order is the one an import follows: an item only cites items of the kinds before it, or of its own. */
    public enum Kind {
        CONNECTION, JOB, WORKFLOW, TRIGGER;

        /** As a reference, a path of the archive and a message write it. */
        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * @param name  the only one of its kind in the project
     * @param body  what {@code PUT /projects/{id}/apply/{kind}/{name}} takes, each identifier replaced by its reference
     * @param cites the references of the body, without repetition, sorted
     */
    public record Item(Kind kind, String name, JsonNode body, List<Reference> cites) {
        public Item {
            cites = cites.stream().distinct().sorted().toList();
        }
    }

    /**
     * An object of the platform, by its name.
     *
     * @param kind {@code connection}, {@code job}, {@code secret}, {@code identity}, {@code infrastructure}, {@code bucket}…
     */
    public record Reference(String kind, String name) implements Comparable<Reference> {
        @Override
        public int compareTo(Reference other) {
            return Comparator.comparing(Reference::kind).thenComparing(Reference::name).compare(this, other);
        }
    }

    public ProjectBundle {
        items = items.stream().sorted(Comparator.comparing(Item::kind).thenComparing(Item::name)).toList();
        leftOut = Map.copyOf(leftOut);
    }

    /** The same bundle with these items only: the caller chooses, an import then says what is missing. */
    public ProjectBundle keeping(java.util.function.Predicate<Item> wanted) {
        return new ProjectBundle(this.format, this.project, this.items.stream().filter(wanted).toList(), this.leftOut);
    }
}
