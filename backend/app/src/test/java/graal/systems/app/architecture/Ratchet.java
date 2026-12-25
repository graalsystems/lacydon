package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.fail;

/**
 * A <strong>ratchet</strong>: a versioned list of deviations that can only go down.
 *
 * <p>The OBSERVED deviations are compared with those of the file:</p>
 * <ul>
 *   <li>a deviation observed and absent from the file is NEW: failure, it must be fixed;</li>
 *   <li>a deviation of the file that is no longer observed has been FIXED: failure too, as long as its line
 *       remains — so that the list really goes down. {@code GAPS_UPDATE=true} removes those lines;
 *       it NEVER adds any (a new deviation remains a failure in this mode).</li>
 * </ul>
 * <p>The file must exist, even empty: a missing one (renamed, moved) would read as "no deviation" and
 * silently drop the list it was meant to hold.</p>
 * <p>Adding a deviation therefore requires editing the file by hand: this is intended, and it shows in
 * review.</p>
 */
final class Ratchet {

    static final boolean UPDATE = Boolean.getBoolean("gaps.update")
            || Boolean.parseBoolean(System.getenv("GAPS_UPDATE"));

    private Ratchet() {
    }

    static void check(String what, Path file, Collection<String> observed) {
        List<String> header = new ArrayList<>();
        TreeSet<String> expected = new TreeSet<>();
        if (!Files.exists(file)) {
            fail(String.format("%s: the list of violations (%s) does not exist.", what, file));
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.startsWith("#")) {
                    header.add(line);
                } else if (!line.isBlank()) {
                    expected.add(line.strip());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        TreeSet<String> current = new TreeSet<>(observed);
        TreeSet<String> added = new TreeSet<>(current);
        added.removeAll(expected);
        TreeSet<String> fixed = new TreeSet<>(expected);
        fixed.removeAll(current);

        System.out.printf("%s: %d violations observed, %d in %s (%d new, %d fixed)%n",
                what, current.size(), expected.size(), file, added.size(), fixed.size());

        if (UPDATE && added.isEmpty() && !fixed.isEmpty()) {
            TreeSet<String> kept = new TreeSet<>(expected);
            kept.removeAll(fixed);
            try {
                Files.writeString(file, String.join("\n", header) + "\n" + String.join("\n", kept) + (kept.isEmpty() ? "" : "\n"),
                        StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return;
        }
        if (!added.isEmpty() || !fixed.isEmpty()) {
            fail(String.format("%s: the list of violations (%s) has changed.%n"
                            + "NEW VIOLATIONS (%d) — to be fixed, the list can only shrink:%n  %s%n"
                            + "FIXED VIOLATIONS (%d) — remove their line (GAPS_UPDATE=true):%n  %s%n",
                    what, file, added.size(), String.join("\n  ", added), fixed.size(), String.join("\n  ", fixed)));
        }
    }
}
