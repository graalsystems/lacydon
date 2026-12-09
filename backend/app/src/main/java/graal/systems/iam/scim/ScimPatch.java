package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimException;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimUser;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Un {@code PatchOp} SCIM (RFC 7644 §3.5.2) sous les formes que Microsoft Entra envoie réellement :
 * <ul>
 *   <li>{@code op} sans casse ({@code add}, {@code Replace}, {@code Remove}) ;</li>
 *   <li>avec {@code path} ({@code active}, {@code displayName}, {@code name.givenName},
 *       {@code emails[type eq "work"].value}, {@code externalId}, {@code userName}, {@code members},
 *       {@code members[value eq "<id>"]}), préfixe de schéma compris ;</li>
 *   <li>sans {@code path}, une valeur objet dont les clés sont des attributs ou des chemins
 *       ({@code {"name.givenName": "…", "active": false}}) ;</li>
 *   <li>booléens en chaîne ({@code "False"}).</li>
 * </ul>
 * Un attribut que graal ne garde pas (titre, téléphone, adresse, extension entreprise…) est IGNORÉ : refuser ferait
 * échouer tout le cycle d'Entra pour une information que graal n'a pas où ranger.
 */
final class ScimPatch {

    private static final Pattern MEMBER_FILTER = Pattern.compile("^members\\[\\s*value\\s+eq\\s+\"([^\"]*)\"\\s*]$", Pattern.CASE_INSENSITIVE);

    private ScimPatch() {
    }

    /** Une opération, {@code op} en minuscules, {@code path} normalisé ({@code null} sans chemin). */
    record Operation(String op, String path, String rawPath, JsonNode value) {
    }

    static List<Operation> operations(JsonNode body) {
        ScimJson.requireObject(body);
        JsonNode operations = ScimJson.field(body, "Operations");
        if (operations == null || !operations.isArray() || operations.isEmpty()) {
            throw ScimException.invalidSyntax("A PatchOp must carry a non-empty Operations array");
        }
        List<Operation> list = new ArrayList<>();
        for (JsonNode operation : operations) {
            String op = ScimJson.text(ScimJson.field(operation, "op"), "op");
            if (op == null) {
                throw ScimException.invalidSyntax("An operation has no op");
            }
            op = op.trim().toLowerCase(Locale.ROOT);
            if (!Set.of("add", "replace", "remove").contains(op)) {
                throw ScimException.invalidSyntax("Unsupported op " + op);
            }
            String rawPath = ScimJson.text(ScimJson.field(operation, "path"), "path");
            String path = rawPath == null || rawPath.isBlank() ? null : ScimFilter.normalize(rawPath.trim());
            list.add(new Operation(op, path, rawPath == null ? null : rawPath.trim(), ScimJson.field(operation, "value")));
        }
        return list;
    }

    // --- utilisateurs ------------------------------------------------------------------------------------------

    /** L'état d'un utilisateur après les opérations ; {@code current} n'est pas modifié. */
    static ScimUser user(ScimUser current, JsonNode body) {
        UserState state = new UserState(current);
        for (Operation operation : operations(body)) {
            if (operation.path() == null) {
                JsonNode value = operation.value();
                if (value == null || !value.isObject()) {
                    throw ScimException.invalidValue("An operation without path needs an object value");
                }
                for (Map.Entry<String, JsonNode> entry : value.properties()) {
                    state.set(operation.op(), ScimFilter.normalize(entry.getKey()), entry.getValue());
                }
            } else {
                state.set(operation.op(), operation.path(), operation.value());
            }
        }
        return state.toUser();
    }

    private static final class UserState {
        private final ScimUser current;
        private String userName;
        private String externalId;
        private Boolean active;
        private String displayName;
        private String givenName;
        private String familyName;
        private String email;

        UserState(ScimUser current) {
            this.current = current;
            this.userName = current.userName();
            this.externalId = current.externalId();
            this.active = current.active();
            this.displayName = current.displayName();
            this.givenName = current.givenName();
            this.familyName = current.familyName();
            this.email = current.email();
        }

        void set(String op, String path, JsonNode value) {
            boolean remove = "remove".equals(op);
            switch (path) {
                case "username" -> this.userName = remove ? this.userName : ScimJson.text(value, "userName");
                case "externalid" -> this.externalId = remove ? "" : ScimJson.text(value, "externalId");
                case "active" -> this.active = remove ? this.active : ScimJson.bool(value, "active");
                case "displayname" -> this.displayName = remove ? "" : ScimJson.text(value, "displayName");
                case "name.givenname" -> this.givenName = remove ? "" : ScimJson.text(value, "name.givenName");
                case "name.familyname" -> this.familyName = remove ? "" : ScimJson.text(value, "name.familyName");
                case "name" -> {
                    if (remove) {
                        this.givenName = "";
                        this.familyName = "";
                    } else {
                        JsonNode given = ScimJson.field(value, "givenName");
                        JsonNode family = ScimJson.field(value, "familyName");
                        if (given != null) {
                            this.givenName = ScimJson.text(given, "name.givenName");
                        }
                        if (family != null) {
                            this.familyName = ScimJson.text(family, "name.familyName");
                        }
                    }
                }
                // emails[type eq "work"].value, normalisé en emails.value ; ou le tableau entier.
                case "emails.value" -> {
                    if (!remove) {
                        this.email = value != null && value.isArray() ? ScimJson.email(value) : ScimJson.text(value, "emails.value");
                    }
                }
                case "emails" -> {
                    if (!remove) {
                        this.email = ScimJson.email(value);
                    }
                }
                default -> {
                    // Ignoré : graal ne garde pas cet attribut (voir la javadoc de la classe).
                }
            }
        }

        ScimUser toUser() {
            return new ScimUser(this.current.id(), this.userName, this.externalId, this.active, this.displayName,
                    this.givenName, this.familyName, this.email, this.current.created(), this.current.updated());
        }
    }

    // --- groupes -----------------------------------------------------------------------------------------------

    /** Le changement que portent les opérations sur un groupe. */
    static ScimGroupChange group(JsonNode body) {
        String displayName = null;
        String externalId = null;
        Set<String> replace = null;
        Set<String> add = new LinkedHashSet<>();
        Set<String> remove = new LinkedHashSet<>();
        for (Operation operation : operations(body)) {
            String op = operation.op();
            if (operation.path() == null) {
                JsonNode value = operation.value();
                if (value == null || !value.isObject()) {
                    throw ScimException.invalidValue("An operation without path needs an object value");
                }
                for (Map.Entry<String, JsonNode> entry : value.properties()) {
                    String path = ScimFilter.normalize(entry.getKey());
                    switch (path) {
                        case "displayname" -> displayName = ScimJson.text(entry.getValue(), "displayName");
                        case "externalid" -> externalId = ScimJson.text(entry.getValue(), "externalId");
                        case "members" -> {
                            Set<String> ids = ids(entry.getValue());
                            if ("replace".equals(op)) {
                                replace = ids;
                                add.clear();
                                remove.clear();
                            } else if ("add".equals(op)) {
                                add.addAll(ids);
                                remove.removeAll(ids);
                            } else {
                                remove.addAll(ids);
                                add.removeAll(ids);
                            }
                        }
                        default -> {
                            // Ignoré.
                        }
                    }
                }
                continue;
            }
            Matcher member = MEMBER_FILTER.matcher(operation.rawPath());
            if (member.matches()) {
                if (!"remove".equals(op)) {
                    throw ScimException.invalidPath("Only remove is supported on members[value eq \"…\"]");
                }
                remove.add(member.group(1));
                add.remove(member.group(1));
                continue;
            }
            switch (operation.path()) {
                case "displayname" -> {
                    if ("remove".equals(op)) {
                        throw ScimException.invalidValue("displayName is required");
                    }
                    displayName = ScimJson.text(operation.value(), "displayName");
                }
                case "externalid" -> externalId = "remove".equals(op) ? "" : ScimJson.text(operation.value(), "externalId");
                case "members" -> {
                    switch (op) {
                        case "add" -> {
                            Set<String> ids = ids(operation.value());
                            add.addAll(ids);
                            remove.removeAll(ids);
                        }
                        case "replace" -> {
                            replace = ids(operation.value());
                            add.clear();
                            remove.clear();
                        }
                        default -> {
                            JsonNode value = operation.value();
                            if (value == null || value.isNull()) {
                                // Retirer sans valeur : tous les membres partent.
                                replace = new LinkedHashSet<>();
                                add.clear();
                                remove.clear();
                            } else {
                                Set<String> ids = ids(value);
                                remove.addAll(ids);
                                add.removeAll(ids);
                            }
                        }
                    }
                }
                default -> {
                    // Ignoré.
                }
            }
        }
        return new ScimGroupChange(displayName, externalId, replace, add, remove);
    }

    private static Set<String> ids(JsonNode value) {
        Set<String> ids = new LinkedHashSet<>();
        if (value == null || value.isNull()) {
            return ids;
        }
        List<ScimGroup.Member> members = ScimJson.members(value.isArray() ? value : null);
        if (!value.isArray()) {
            // Un seul membre, en objet ({"value": "<id>"}).
            String one = ScimJson.text(ScimJson.field(value, "value"), "members.value");
            if (one == null || one.isBlank()) {
                throw ScimException.invalidValue("A member has no value");
            }
            ids.add(one.trim());
            return ids;
        }
        members.forEach(m -> ids.add(m.value()));
        return ids;
    }
}
