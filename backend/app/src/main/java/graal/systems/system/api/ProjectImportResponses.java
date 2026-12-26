package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectImportPlan;
import graal.systems.system.ProjectImportResult;
import graal.systems.system.ReferenceText;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A plan and a result as the contract writes them: snake case, a field absent when it is empty. */
final class ProjectImportResponses {

    private ProjectImportResponses() {
    }

    static Object of(Object answer) {
        return answer instanceof ProjectImportPlan plan ? plan(plan) : result((ProjectImportResult) answer);
    }

    private static Map<String, Object> plan(ProjectImportPlan plan) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("digest", plan.digest());
        out.put("applicable", plan.applicable());
        out.put("changes", plan.changes().stream().map(change -> {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("kind", change.kind().id());
            c.put("name", change.name());
            c.put("action", change.action().name().toLowerCase(Locale.ROOT));
            put(c, "before", change.before());
            put(c, "after", change.after());
            put(c, "fields", change.fields().stream().map(field -> {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("path", field.path());
                put(f, "before", field.before());
                put(f, "after", field.after());
                return f;
            }).toList());
            c.put("schedule_held_back", change.scheduleHeldBack());
            return c;
        }).toList());
        put(out, "missing", plan.missing().stream().map(missing -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reference", ReferenceText.token(missing.reference()));
            m.put("kind", missing.reference().kind());
            m.put("name", missing.reference().name());
            m.put("reason", missing.reason());
            m.put("cited_by", missing.citedBy());
            return m;
        }).toList());
        return out;
    }

    private static Map<String, Object> result(ProjectImportResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("complete", result.complete());
        out.put("items", result.items().stream().map(item -> {
            Map<String, Object> i = new LinkedHashMap<>();
            i.put("kind", item.kind().id());
            i.put("name", item.name());
            i.put("outcome", item.outcome().name().toLowerCase(Locale.ROOT));
            put(i, "id", item.id());
            put(i, "error", item.error());
            return i;
        }).toList());
        return out;
    }

    private static void put(Map<String, Object> map, String key, Object value) {
        if (value != null && !(value instanceof List<?> list && list.isEmpty())) {
            map.put(key, value);
        }
    }
}
