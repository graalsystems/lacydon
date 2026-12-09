package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** L'import Atlas (ADR 0105, lot H9) : termes du glossaire, classifications rapprochées de la liste du catalogue. */
class AtlasTranslatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("termes : description longue sinon courte, synonymes, doublons et sans-nom écartés ; essai à blanc par défaut")
    void terms() {
        AtlasTranslator.Translation t = AtlasTranslator.translate(JSON.readTree("""
                {"terms":[{"name":"Client","shortDescription":"court","longDescription":"long","synonyms":[{"displayText":"Acheteur"},"Payeur"]},
                          {"name":"client"},{"shortDescription":"sans nom"},{"name":"Commande","shortDescription":"court"}]}"""));
        assertThat(t.dryRun()).isTrue();
        assertThat(t.terms()).extracting(term -> term.getName() + "|" + term.getDescription() + "|" + term.getSynonyms())
                .containsExactly("Client|long|[Acheteur, Payeur]", "Commande|court|null");
        assertThat(t.untranslated().toString()).contains("en double").contains("sans nom");
    }

    @Test
    @DisplayName("classifications : PII, sensible, confidentiel, interne, public rapprochées ; les autres non traduites")
    void classifications() {
        AtlasTranslator.Translation t = AtlasTranslator.translate(JSON.readTree("""
                {"classification_defs":[{"name":"PII"},{"name":"Confidentiel"},{"name":"Finance"}],"dry_run":false}"""));
        assertThat(t.dryRun()).isFalse();
        assertThat(t.classifications()).extracting(c -> c.get("name") + "→" + c.get("classification"))
                .containsExactly("PII→pii", "Confidentiel→confidential");
        assertThat(t.untranslated().toString()).contains("Finance");
    }

    @Test
    @DisplayName("forme refusée : pas un objet, terms qui n'est pas un tableau")
    void refused() {
        assertThatThrownBy(() -> AtlasTranslator.translate(JSON.readTree("[]"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AtlasTranslator.translate(JSON.readTree("{\"terms\":{}}"))).isInstanceOf(IllegalArgumentException.class);
    }
}
