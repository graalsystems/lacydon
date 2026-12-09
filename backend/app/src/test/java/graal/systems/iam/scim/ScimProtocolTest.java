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
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0121 : le dialecte SCIM que Microsoft Entra parle réellement — filtres, {@code PatchOp} (op en majuscules, chemins
 * à sous-filtre, sans chemin, booléens en chaîne), corps de création. Ce qui n'est pas pris en charge est REFUSÉ en 400
 * nommé, jamais lu de travers.
 */
class ScimProtocolTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final ScimUser ADA = new ScimUser("u-1", "ada@a.test", "oid-1", true, "Ada Lovelace", "Ada", "Lovelace",
            "ada@a.test", Instant.EPOCH, Instant.EPOCH);

    static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    static String patch(String operations) {
        return "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:PatchOp\"],\"Operations\":[" + operations + "]}";
    }

    @Test
    @DisplayName("filtres d'Entra : userName, externalId, emails[type eq \"work\"].value, préfixe de schéma, échappements")
    void filters() {
        assertThat(ScimFilter.parse("userName eq \"ada@a.test\"")).isEqualTo(new ScimFilter("username", "ada@a.test"));
        assertThat(ScimFilter.parse("externalId eq \"5f1a-…\"")).isEqualTo(new ScimFilter("externalid", "5f1a-…"));
        assertThat(ScimFilter.parse("emails[type eq \"work\"].value eq \"a@b.c\"")).isEqualTo(new ScimFilter("emails.value", "a@b.c"));
        assertThat(ScimFilter.parse("urn:ietf:params:scim:schemas:core:2.0:User:userName EQ \"x\"")).isEqualTo(new ScimFilter("username", "x"));
        assertThat(ScimFilter.parse("displayName eq \"Data \\\"Insights\\\" \\u00e9\"")).isEqualTo(new ScimFilter("displayname", "Data \"Insights\" é"));
        assertThat(ScimFilter.parse("active eq True")).isEqualTo(new ScimFilter("active", "true"));
        assertThat(ScimFilter.parse(null)).isNull();
        assertThat(ScimFilter.parse("  ")).isNull();
    }

    @Test
    @DisplayName("filtre non pris en charge : 400 invalidFilter (co, and, valeur sans guillemets, crochet ouvert)")
    void unsupportedFilters() {
        for (String filter : new String[]{"userName co \"ada\"", "userName eq \"a\" and active eq true", "userName eq ada",
                "emails[type eq \"work\".value eq \"a\"", "userName", "userName eq \"\\uZZZZ\""}) {
            assertThatThrownBy(() -> ScimFilter.parse(filter)).as(filter)
                    .isInstanceOfSatisfying(ScimException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(400);
                        assertThat(e.getScimType()).isEqualTo("invalidFilter");
                    });
        }
    }

    @Test
    @DisplayName("création : le corps d'Entra (extension entreprise, titre ignorés) ; l'adresse principale, sinon work, sinon la première")
    void userBody() {
        ScimUser user = ScimJson.user(json("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:User"],"externalId":"oid-9","userName":"Grace@A.test",
                 "active":"True","displayName":"Grace Hopper","title":"Admiral",
                 "emails":[{"type":"other","value":"g@home.test"},{"primary":"true","type":"work","value":"grace@a.test"}],
                 "name":{"givenName":"Grace","familyName":"Hopper"},
                 "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User":{"department":"Navy"}}
                """));
        assertThat(user).isEqualTo(new ScimUser(null, "Grace@A.test", "oid-9", true, "Grace Hopper", "Grace", "Hopper", "grace@a.test", null, null));
        assertThat(ScimJson.email(json("[{\"type\":\"home\",\"value\":\"h@x\"},{\"type\":\"work\",\"value\":\"w@x\"}]"))).isEqualTo("w@x");
        assertThat(ScimJson.email(json("[{\"value\":\"first@x\"}]"))).isEqualTo("first@x");
        assertThatThrownBy(() -> ScimJson.user(json("{\"userName\":\"a\",\"active\":\"peut-être\"}")))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidValue"));
        assertThatThrownBy(() -> ScimJson.user(json("[]")))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidSyntax"));
    }

    @Test
    @DisplayName("PATCH d'utilisateur : Replace active \"False\", sans path avec clés en chemins, emails[type eq \"work\"].value, attribut inconnu ignoré")
    void userPatch() {
        ScimUser disabled = ScimPatch.user(ADA, json(patch("{\"op\":\"Replace\",\"path\":\"active\",\"value\":\"False\"}")));
        assertThat(disabled.active()).isFalse();
        assertThat(disabled.userName()).isEqualTo("ada@a.test");

        ScimUser changed = ScimPatch.user(ADA, json(patch(
                "{\"op\":\"replace\",\"value\":{\"active\":true,\"name.givenName\":\"Augusta\",\"displayName\":\"Augusta King\"}},"
                        + "{\"op\":\"Add\",\"path\":\"emails[type eq \\\"work\\\"].value\",\"value\":\"augusta@a.test\"},"
                        + "{\"op\":\"Replace\",\"path\":\"name.familyName\",\"value\":\"King\"},"
                        + "{\"op\":\"Replace\",\"path\":\"externalId\",\"value\":\"oid-2\"},"
                        + "{\"op\":\"Replace\",\"path\":\"urn:ietf:params:scim:schemas:core:2.0:User:userName\",\"value\":\"augusta@a.test\"},"
                        + "{\"op\":\"Add\",\"path\":\"phoneNumbers[type eq \\\"work\\\"].value\",\"value\":\"+33 1\"},"
                        + "{\"op\":\"Replace\",\"path\":\"urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department\",\"value\":\"R&D\"}")));
        assertThat(changed).isEqualTo(new ScimUser("u-1", "augusta@a.test", "oid-2", true, "Augusta King", "Augusta", "King",
                "augusta@a.test", Instant.EPOCH, Instant.EPOCH));

        ScimUser removed = ScimPatch.user(ADA, json(patch("{\"op\":\"Remove\",\"path\":\"name.givenName\"}")));
        assertThat(removed.givenName()).isEmpty();
        assertThatThrownBy(() -> ScimPatch.user(ADA, json(patch("{\"op\":\"move\",\"path\":\"active\"}"))))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidSyntax"));
        assertThatThrownBy(() -> ScimPatch.user(ADA, json("{\"Operations\":[]}")))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidSyntax"));
    }

    @Test
    @DisplayName("PATCH de groupe : Add/Remove members (liste), Remove members[value eq …], Remove sans valeur, Replace, displayName, sans path")
    void groupPatch() {
        assertThat(ScimPatch.group(json(patch("{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"},{\"value\":\"u2\"}]}"))))
                .isEqualTo(new ScimGroupChange(null, null, null, Set.of("u1", "u2"), Set.of()));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"Remove\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"}]}"))))
                .isEqualTo(new ScimGroupChange(null, null, null, Set.of(), Set.of("u1")));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"Remove\",\"path\":\"members[value eq \\\"u3\\\"]\"}"))))
                .isEqualTo(new ScimGroupChange(null, null, null, Set.of(), Set.of("u3")));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"remove\",\"path\":\"members\"}"))))
                .isEqualTo(new ScimGroupChange(null, null, Set.of(), Set.of(), Set.of()));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"Replace\",\"path\":\"members\",\"value\":[{\"value\":\"u4\"}]}"))))
                .isEqualTo(new ScimGroupChange(null, null, Set.of("u4"), Set.of(), Set.of()));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"Replace\",\"path\":\"displayName\",\"value\":\"Insights\"}"))))
                .isEqualTo(new ScimGroupChange("Insights", null, null, Set.of(), Set.of()));
        assertThat(ScimPatch.group(json(patch("{\"op\":\"replace\",\"value\":{\"id\":\"g\",\"displayName\":\"X\",\"externalId\":\"oid\"}}"))))
                .isEqualTo(new ScimGroupChange("X", "oid", null, Set.of(), Set.of()));
        // Ajouter puis retirer le même membre dans une requête : il n'est ni ajouté ni retiré deux fois.
        assertThat(ScimPatch.group(json(patch("{\"op\":\"add\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"}]},"
                + "{\"op\":\"remove\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"}]}"))))
                .isEqualTo(new ScimGroupChange(null, null, null, Set.of(), Set.of("u1")));
        assertThatThrownBy(() -> ScimPatch.group(json(patch("{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"display\":\"sans valeur\"}]}"))))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidValue"));
        assertThatThrownBy(() -> ScimPatch.group(json(patch("{\"op\":\"Add\",\"path\":\"members[value eq \\\"u1\\\"]\"}"))))
                .isInstanceOfSatisfying(ScimException.class, e -> assertThat(e.getScimType()).isEqualTo("invalidPath"));
    }
}
