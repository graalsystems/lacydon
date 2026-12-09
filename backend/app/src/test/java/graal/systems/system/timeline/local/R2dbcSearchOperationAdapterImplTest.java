package graal.systems.system.timeline.local;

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

import static org.assertj.core.api.Assertions.assertThat;

/** La requête de recherche ne contient jamais le terme : il est réduit, puis lié (ADR 0043). */
class R2dbcSearchOperationAdapterImplTest {

    @Test
    @DisplayName("tsquery : des préfixes de mots, en minuscules, tous exigés ; rien de cherchable → vide")
    void tsqueryKeepsOnlyWords() {
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("Prévisions  ventes-2026")).isEqualTo("prévisions:* & ventes:* & 2026:*");
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("a' or '1'='1 & !b:*")).isEqualTo("a:* & or:* & 1:* & 1:* & b:*");
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("&|!:*()")).isEmpty();
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("a b c d e f g h i j")).isEqualTo("a:* & b:* & c:* & d:* & e:* & f:* & g:* & h:*");
    }

    @Test
    @DisplayName("motif ILIKE : %, _ et \\ échappés")
    void patternEscapesMetacharacters() {
        assertThat(R2dbcSearchOperationAdapterImpl.pattern(" 50%_a\\b ")).isEqualTo("%50\\%\\_a\\\\b%");
    }

    @Test
    @DisplayName("la requête ne lit aucune table sensible, et chaque branche est cloisonnée au locataire")
    void noSensitiveTable() {
        String sql = R2dbcSearchOperationAdapterImpl.SQL;
        assertThat(sql).doesNotContain("secret", "identity", "\"user\"", "s_iam");
        int branches = sql.split(" union all ").length;
        assertThat(sql.split("tenant_id = :tenant_id", -1).length - 1).isEqualTo(branches);
    }
}
