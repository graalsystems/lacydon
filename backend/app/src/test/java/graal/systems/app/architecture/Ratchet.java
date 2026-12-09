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
 * Un <strong>cliquet</strong> : une liste d'ecarts versionnee qui ne peut que baisser.
 *
 * <p>Les ecarts OBSERVES sont compares a ceux du fichier :</p>
 * <ul>
 *   <li>un ecart observe et absent du fichier est NOUVEAU : echec, il faut le corriger ;</li>
 *   <li>un ecart du fichier qui n'est plus observe a ete CORRIGE : echec aussi, tant que sa ligne
 *       reste — pour que la liste baisse vraiment. {@code ECARTS_UPDATE=true} retire ces lignes ;
 *       il n'en ajoute JAMAIS (un nouvel ecart reste un echec dans ce mode).</li>
 * </ul>
 * <p>Ajouter un ecart demande donc d'editer le fichier a la main : c'est voulu, et ca se voit en
 * revue.</p>
 */
final class Ratchet {

    static final boolean UPDATE = Boolean.getBoolean("ecarts.update")
            || Boolean.parseBoolean(System.getenv("ECARTS_UPDATE"));

    private Ratchet() {
    }

    static void check(String what, Path file, Collection<String> observed) {
        List<String> header = new ArrayList<>();
        TreeSet<String> expected = new TreeSet<>();
        try {
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    if (line.startsWith("#")) {
                        header.add(line);
                    } else if (!line.isBlank()) {
                        expected.add(line.strip());
                    }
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

        System.out.printf("%s : %d ecarts observes, %d dans %s (%d nouveaux, %d corriges)%n",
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
            fail(String.format("%s : la liste des ecarts (%s) a change.%n"
                            + "NOUVEAUX ECARTS (%d) — a corriger, la liste ne peut que baisser :%n  %s%n"
                            + "ECARTS CORRIGES (%d) — retirer leur ligne (ECARTS_UPDATE=true) :%n  %s%n",
                    what, file, added.size(), String.join("\n  ", added), fixed.size(), String.join("\n  ", fixed)));
        }
    }
}
