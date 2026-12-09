package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunMeasures;
import graal.systems.system.port.LineageManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Les artefacts qu'un run imprime dans son journal (lot L07, ADR 0072 ; low-code, dbt, ou toute image), relus par
 * {@link RunEventWatcher} à la fin du Job, comme {@link RunResults} :
 * <ul>
 *   <li>{@value #LINEAGE} : un {@code RunEvent} OpenLineage (lignage, colonnes comprises) — TOUTES
 *       les lignes, {@value #MAX_EVENTS} au plus ;</li>
 *   <li>{@value #QUALITY} : le rapport des contrôles qualité — la DERNIÈRE ligne ;</li>
 *   <li>{@value #PREVIEW} : l'aperçu d'une étape — la DERNIÈRE ligne ;</li>
 *   <li>{@code GRAAL_RUN_METRICS} : les mesures du run (ADR 0111, {@link RunMeasures}) — TOUTES les lignes
 *       s'additionnent, 200 points au plus, 64 Kio par ligne ;</li>
 *   <li>{@value #PROBE} : le résultat de la sonde d'un test de connexion ({@code ConnectionTestRuns}) — la
 *       DERNIÈRE ligne ; nettoyé par {@code EventManager}, rangé pour le seul run d'un test.</li>
 * </ul>
 * <p>Même raison que pour les résultats : le pod n'a aucun droit d'écriture vers graal-api, et le
 * journal est déjà lu par la plateforme sous son propre compte. Ce sont des faits DÉCLARÉS par le run :
 * l'identité du run vient de la plateforme. Chaque objet est borné à {@value #MAX_BYTES} octets ; une
 * ligne illisible est ignorée (journalisée), jamais une erreur pour la fin du run.</p>
 */
@Slf4j
final class RunArtifacts {

    static final String LINEAGE = "GRAAL_OPENLINEAGE ";
    static final String QUALITY = "GRAAL_QUALITY_REPORT ";
    static final String PREVIEW = "GRAAL_PREVIEW ";
    /** Le résultat de la sonde d'un test de connexion (ADR 0071, addendum du 2026-11-04). */
    static final String PROBE = "GRAAL_PROBE ";
    static final int MAX_BYTES = 1_048_576;
    /**
     * 500 depuis le 2026-11-04 (20 avant) : un run dbt émet un événement par modèle, snapshot et jeu testé
     * ({@code dbt_openlineage.py}, qui s'arrête à 400). Borné aussi en octets, tous événements confondus.
     */
    static final int MAX_EVENTS = 500;
    static final int MAX_TOTAL_BYTES = 16 * 1_048_576;
    /** Lignes de fin de journal relues : les lignes marquées sont imprimées à la sortie du script. */
    static final int TAIL_LINES = 2000;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunArtifacts() {
    }

    /** Les artefacts trouvés, sous les clés de {@link LineageManagerInputPort} ; vide si aucun. */
    static Map<String, Object> parse(String journal) {
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (journal == null || journal.isEmpty()) {
            return artifacts;
        }
        List<Object> events = new ArrayList<>();
        long eventBytes = 0;
        Map<String, Object> quality = null;
        Map<String, Object> preview = null;
        Map<String, Object> probe = null;
        RunMeasures.Collector measures = new RunMeasures.Collector();
        for (String line : journal.split("\r?\n")) {
            if (line.contains(RunMeasures.MARKER)) {
                measure(line, measures);
                continue;
            }
            if (line.contains(LINEAGE)) {
                // une ligne de lignage n'est jamais lue comme autre chose, même au-delà des bornes
                if (events.size() < MAX_EVENTS && eventBytes + line.length() <= MAX_TOTAL_BYTES) {
                    Map<String, Object> lineage = object(line, LINEAGE);
                    if (lineage != null) {
                        events.add(lineage);
                        eventBytes += line.length();
                    }
                }
                continue;
            }
            Map<String, Object> q = object(line, QUALITY);
            if (q != null) {
                quality = q;
                continue;
            }
            Map<String, Object> p = object(line, PREVIEW);
            if (p != null) {
                preview = p;
                continue;
            }
            Map<String, Object> pr = object(line, PROBE);
            if (pr != null) {
                probe = pr;
            }
        }
        if (!events.isEmpty()) {
            artifacts.put(LineageManagerInputPort.OPENLINEAGE, events);
        }
        if (quality != null) {
            artifacts.put(LineageManagerInputPort.QUALITY, quality);
        }
        if (preview != null) {
            artifacts.put(LineageManagerInputPort.PREVIEW, preview);
        }
        if (!measures.isEmpty()) {
            artifacts.put(RunMeasures.ARTIFACT, measures.result());
        }
        if (probe != null) {
            artifacts.put(graal.systems.system.ConnectionTestRuns.ARTIFACT, probe);
        }
        return artifacts;
    }

    /** Une ligne {@code GRAAL_RUN_METRICS} (ADR 0111) : 64 Kio au plus ; illisible ou trop longue, elle est comptée ignorée. */
    private static void measure(String line, RunMeasures.Collector measures) {
        String json = line.substring(line.indexOf(RunMeasures.MARKER) + RunMeasures.MARKER.length()).trim();
        if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > RunMeasures.MAX_LINE_BYTES || !json.startsWith("{")) {
            log.warn("Mesures de run ignorées : ligne de plus de {} octets, ou pas un objet JSON", RunMeasures.MAX_LINE_BYTES);
            measures.ignoreLine();
            return;
        }
        try {
            Object value = MAPPER.readValue(json, Object.class);
            if (value instanceof Map<?, ?> map) {
                measures.add(map.get("metrics"));
            } else {
                measures.ignoreLine();
            }
        } catch (JacksonException e) {
            log.warn("Mesures de run ignorées : JSON invalide ({})", e.getOriginalMessage());
            measures.ignoreLine();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(String line, String marker) {
        int at = line.indexOf(marker);
        if (at < 0) {
            return null;
        }
        String json = line.substring(at + marker.length()).trim();
        if (json.length() > MAX_BYTES || !json.startsWith("{")) {
            log.warn("Artefact de run ignoré ({}) : {} octets, ou pas un objet JSON", marker.trim(), json.length());
            return null;
        }
        try {
            Object value = MAPPER.readValue(json, Object.class);
            return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (JacksonException e) {
            log.warn("Artefact de run ignoré ({}) : JSON invalide ({})", marker.trim(), e.getOriginalMessage());
            return null;
        }
    }

    /**
     * La fin de journal CONSERVÉE (lot L3) sans les lignes {@value #LINEAGE} : elles sont rangées dans le lignage
     * du run, et celles d'un run dbt (une par modèle) chasseraient du 1 Mio conservé le journal lui-même.
     */
    static String stripLineage(String journal) {
        if (journal == null || !journal.contains(LINEAGE)) {
            return journal;
        }
        return journal.lines().filter(l -> !l.contains(LINEAGE)).collect(java.util.stream.Collectors.joining("\n"));
    }
}
