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

/** The Atlas import (ADR 0105, lot H9): glossary terms, classifications reconciled with the catalog's list. */
class AtlasTranslatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("terms: long description otherwise short, synonyms, duplicates and nameless ones discarded; dry run by default")
    void terms() {
        AtlasTranslator.Translation t = AtlasTranslator.translate(JSON.readTree("""
                {"terms":[{"name":"Client","shortDescription":"court","longDescription":"long","synonyms":[{"displayText":"Acheteur"},"Payeur"]},
                          {"name":"client"},{"shortDescription":"without a name"},{"name":"Commande","shortDescription":"court"}]}"""));
        assertThat(t.dryRun()).isTrue();
        assertThat(t.terms()).extracting(term -> term.getName() + "|" + term.getDescription() + "|" + term.getSynonyms())
                .containsExactly("Client|long|[Acheteur, Payeur]", "Commande|court|null");
        assertThat(t.untranslated().toString()).contains("duplicated").contains("without a name");
    }

    @Test
    @DisplayName("classifications: PII, sensitive, confidential, internal, public mapped; the others not translated")
    void classifications() {
        AtlasTranslator.Translation t = AtlasTranslator.translate(JSON.readTree("""
                {"classification_defs":[{"name":"PII"},{"name":"Confidentiel"},{"name":"Finance"}],"dry_run":false}"""));
        assertThat(t.dryRun()).isFalse();
        assertThat(t.classifications()).extracting(c -> c.get("name") + "→" + c.get("classification"))
                .containsExactly("PII→pii", "Confidentiel→confidential");
        assertThat(t.untranslated().toString()).contains("Finance");
    }

    @Test
    @DisplayName("refused shape: not an object, terms that is not an array")
    void refused() {
        assertThatThrownBy(() -> AtlasTranslator.translate(JSON.readTree("[]"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AtlasTranslator.translate(JSON.readTree("{\"terms\":{}}"))).isInstanceOf(IllegalArgumentException.class);
    }
}
