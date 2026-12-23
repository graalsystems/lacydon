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
 * The Atlas import (ADR 0105, lot H9), PURE. An Atlas glossary term ({@code GET /v2/glossary/{guid}/terms}:
 * {@code name}, {@code shortDescription}, {@code longDescription}, {@code synonyms[].displayText}) becomes a term of
 * the graal glossary; a classification definition ({@code classificationDefs} of {@code GET /v2/types/typedefs})
 * is matched against the closed list of the catalog's column classifications
 * ({@link Field#CLASSIFICATIONS}), or reported as not translated. Classifications set on Atlas entities are not
 * imported: the corresponding graal column is classified by hand (or via the Hive published in H2b).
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
            throw new IllegalArgumentException("body: {\"terms\": [...], \"classification_defs\": [...]} expected");
        }
        JsonNode terms = body.path("terms");
        JsonNode defs = body.path("classification_defs");
        if (!terms.isMissingNode() && !terms.isArray() || !defs.isMissingNode() && !defs.isArray()) {
            throw new IllegalArgumentException("terms and classification_defs: arrays");
        }
        if (terms.size() > MAX_TERMS || defs.size() > MAX_TERMS) {
            throw new IllegalArgumentException("at most " + MAX_TERMS + " terms and " + MAX_TERMS + " classifications per import");
        }
        List<GlossaryTerm> out = new ArrayList<>();
        List<Map<String, Object>> untranslated = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode t : terms) {
            String name = text(t, "name");
            if (name.isBlank()) {
                untranslated.add(skip(t.toString().length() > 80 ? t.toString().substring(0, 80) : t.toString(), "term without a name"));
                continue;
            }
            if (!seen.add(name.strip().toLowerCase(Locale.ROOT))) {
                untranslated.add(skip(name, "term duplicated in the import"));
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
                untranslated.add(skip(name, "classification with no equivalent in the catalog list ("
                        + String.join(", ", Field.CLASSIFICATIONS.stream().sorted().toList()) + "): make it a glossary term"));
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

    /** The graal column classification closest to the name of an Atlas classification, or {@code null}. */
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
