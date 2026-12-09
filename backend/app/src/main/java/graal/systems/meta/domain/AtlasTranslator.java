package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Field;
import graal.systems.meta.GlossaryTerm;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * L'import Atlas (ADR 0105, lot H9), PUR. Un terme de glossaire d'Atlas ({@code GET /v2/glossary/{guid}/terms} :
 * {@code name}, {@code shortDescription}, {@code longDescription}, {@code synonyms[].displayText}) devient un terme du
 * glossaire de graal ; une définition de classification ({@code classificationDefs} de {@code GET /v2/types/typedefs})
 * est rapprochée de la liste fermée des classifications de colonne du catalogue ({@link Field#CLASSIFICATIONS}), ou
 * rapportée non traduite. Les classifications posées sur des entités d'Atlas ne sont pas importées : la colonne graal
 * correspondante se classe à la main (ou par le Hive publié en H2b).
 */
public final class AtlasTranslator {

    public static final int MAX_TERMS = 2000;

    private AtlasTranslator() {
    }

    public record Translation(List<GlossaryTerm> terms, List<Map<String, Object>> classifications,
                              List<Map<String, Object>> untranslated, boolean dryRun) {
    }

    public static Translation translate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("body : {\"terms\": [...], \"classification_defs\": [...]} attendu");
        }
        JsonNode terms = body.path("terms");
        JsonNode defs = body.path("classification_defs");
        if (!terms.isMissingNode() && !terms.isArray() || !defs.isMissingNode() && !defs.isArray()) {
            throw new IllegalArgumentException("terms et classification_defs : des tableaux");
        }
        if (terms.size() > MAX_TERMS || defs.size() > MAX_TERMS) {
            throw new IllegalArgumentException("au plus " + MAX_TERMS + " termes et " + MAX_TERMS + " classifications par import");
        }
        List<GlossaryTerm> out = new ArrayList<>();
        List<Map<String, Object>> untranslated = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode t : terms) {
            String name = text(t, "name");
            if (name.isBlank()) {
                untranslated.add(skip(t.toString().length() > 80 ? t.toString().substring(0, 80) : t.toString(), "terme sans nom"));
                continue;
            }
            if (!seen.add(name.strip().toLowerCase(Locale.ROOT))) {
                untranslated.add(skip(name, "terme en double dans l'import"));
                continue;
            }
            GlossaryTerm term = new GlossaryTerm();
            term.setName(name.strip());
            String description = text(t, "longDescription");
            if (description.isBlank()) {
                description = text(t, "shortDescription");
            }
            term.setDescription(description.isBlank() ? null : description.strip());
            List<String> synonyms = new ArrayList<>();
            for (JsonNode s : t.path("synonyms")) {
                String display = s.isString() ? s.asString() : text(s, "displayText");
                if (!display.isBlank()) {
                    synonyms.add(display.strip());
                }
            }
            term.setSynonyms(synonyms.isEmpty() ? null : synonyms);
            out.add(term);
        }
        List<Map<String, Object>> classifications = new ArrayList<>();
        for (JsonNode d : defs) {
            String name = text(d, "name");
            String mapped = classification(name);
            if (mapped == null) {
                untranslated.add(skip(name, "classification sans équivalent dans la liste du catalogue ("
                        + String.join(", ", Field.CLASSIFICATIONS.stream().sorted().toList()) + ") : en faire un terme du glossaire"));
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", name);
            c.put("description", text(d, "description"));
            c.put("classification", mapped);
            classifications.add(c);
        }
        boolean dryRun = !body.path("dry_run").isBoolean() || body.path("dry_run").asBoolean();
        return new Translation(out, classifications, untranslated, dryRun);
    }

    /** La classification de colonne de graal la plus proche du nom d'une classification d'Atlas, ou {@code null}. */
    static String classification(String atlasName) {
        String n = atlasName == null ? "" : atlasName.toLowerCase(Locale.ROOT);
        if (n.contains("pii") || n.contains("personal") || n.contains("gdpr") || n.contains("rgpd")) {
            return "pii";
        }
        if (n.contains("sensitive") || n.contains("sensible") || n.contains("secret")) {
            return "sensitive";
        }
        if (n.contains("confidential") || n.contains("confidentiel")) {
            return "confidential";
        }
        if (n.contains("internal") || n.contains("interne")) {
            return "internal";
        }
        if (n.contains("public")) {
            return "public";
        }
        return null;
    }

    private static Map<String, Object> skip(String name, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("reason", reason);
        return m;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isString() ? v.asString() : "";
    }
}
