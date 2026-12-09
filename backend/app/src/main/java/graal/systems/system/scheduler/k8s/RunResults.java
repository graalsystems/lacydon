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

/**
 * Les résultats qu'un run publie dans son journal, et que la plateforme range dans le run.
 *
 * <h2>Le mécanisme</h2>
 * <p>Le {@code run.sh} d'un type qui produit des résultats (dbt : le résumé de
 * {@code target/run_results.json} de chaque commande ; dask : la valeur JSON rendue par la fonction)
 * écrit, en DERNIER, une ligne {@value #MARKER} suivie d'un objet JSON. À la fin du Job,
 * {@link RunEventWatcher} relit la fin du journal du conteneur principal ({@code pods/log}, verbe que
 * le Role {@code graal-scheduler} accorde déjà), et pose l'objet dans les métadonnées de l'événement
 * de fin ; {@code EventManager} le recopie dans celles du run ({@code results}), lisibles par
 * {@code GET /jobs/{id}/runs/{id}}.</p>
 *
 * <h2>Pourquoi le journal, et pas un appel du pod à l'API</h2>
 * <p>Le pod n'a que l'identité du job, qui n'a que {@code Job Reader} (lecture) : lui donner un droit
 * d'écriture sur ses runs pour y déposer un artefact serait une permission de plus dans un namespace
 * qui exécute du code d'utilisateur (règle 9), et une opération que le contrat n'a pas
 * ({@code POST /runs/self/artifacts} de la fiche §3.6 n'existe pas). Le journal est déjà lu par la
 * plateforme, sous son propre compte.</p>
 *
 * <h2>Ce que ce n'est pas</h2>
 * <p>Une preuve : le code du run écrit son journal, il peut donc écrire cette ligne. Les résultats
 * sont ceux que le run DÉCLARE — l'état du run (complete/failed), lui, vient du Job Kubernetes. Bornes :
 * {@value #MAX_BYTES} octets, un objet JSON, la DERNIÈRE ligne marquée l'emporte.</p>
 */
@Slf4j
final class RunResults {

    static final String MARKER = "GRAAL_RUN_RESULTS ";
    static final int MAX_BYTES = 65536;
    /** Les lignes de fin de journal relues : la ligne marquée est la dernière qu'écrit run.sh. */
    static final int TAIL_LINES = 400;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunResults() {
    }

    /** L'objet de la dernière ligne marquée du journal, s'il y en a une et qu'elle est valide. */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> parse(String journal) {
        if (journal == null || journal.isEmpty()) {
            return Optional.empty();
        }
        String[] lines = journal.split("\r?\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i];
            int at = line.indexOf(MARKER);
            if (at < 0) {
                continue;
            }
            String json = line.substring(at + MARKER.length()).trim();
            if (json.length() > MAX_BYTES || !json.startsWith("{")) {
                log.warn("Résultats de run ignorés : {} octets, ou pas un objet JSON", json.length());
                return Optional.empty();
            }
            try {
                Object value = MAPPER.readValue(json, Object.class);
                return value instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
            } catch (JacksonException e) {
                log.warn("Résultats de run ignorés : JSON invalide ({})", e.getOriginalMessage());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
