package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Le rapport d'exécution qu'un run imprime dans son journal (lot L4, ADR 0083 §4) : la ligne {@value #MARKER},
 * relue par {@link RunEventWatcher} à la fin du Job comme {@link RunResults} et {@link RunArtifacts} — même
 * raison (le pod n'a ni Secret ni droit d'écriture vers graal-api ; le journal est lu par la plateforme sous
 * son propre compte). N'importe quel runtime peut l'émettre, une image personnalisée comprise ; le format est
 * celui de {@link graal.systems.system.RunReport}. Contenu DÉCLARÉ par le run. La DERNIÈRE ligne marquée
 * l'emporte ; bornée à {@value #MAX_BYTES} octets.
 */
@Slf4j
final class RunReports {

    static final String MARKER = "GRAAL_RUN_REPORT ";
    static final int MAX_BYTES = 1_048_576;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunReports() {
    }

    /** L'objet de la dernière ligne marquée, s'il y en a une et qu'elle est valide. */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> parse(String journal) {
        if (journal == null || journal.isEmpty() || !journal.contains(MARKER)) {
            return Optional.empty();
        }
        String[] lines = journal.split("\r?\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            int at = lines[i].indexOf(MARKER);
            if (at < 0) {
                continue;
            }
            String json = lines[i].substring(at + MARKER.length()).trim();
            if (json.length() > MAX_BYTES || !json.startsWith("{")) {
                log.warn("Rapport de run ignoré : {} octets, ou pas un objet JSON", json.length());
                return Optional.empty();
            }
            try {
                Object value = MAPPER.readValue(json, Object.class);
                return value instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
            } catch (JacksonException e) {
                log.warn("Rapport de run ignoré : JSON invalide ({})", e.getOriginalMessage());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** Le journal sans la (grosse) ligne du rapport : il est conservé à part, il n'a pas à manger le plafond du journal. */
    static String strip(String journal) {
        if (journal == null || !journal.contains(MARKER)) {
            return journal;
        }
        return journal.lines().filter(l -> !l.contains(MARKER)).collect(Collectors.joining("\n"));
    }
}
