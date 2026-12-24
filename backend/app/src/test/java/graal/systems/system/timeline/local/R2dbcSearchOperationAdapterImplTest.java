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

/** The search query never contains the term: it is reduced, then bound (ADR 0043). */
class R2dbcSearchOperationAdapterImplTest {

    @Test
    @DisplayName("tsquery: word prefixes, lowercased, all required; nothing searchable → empty")
    void tsqueryKeepsOnlyWords() {
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("Prévisions  ventes-2026")).isEqualTo("prévisions:* & ventes:* & 2026:*");
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("a' or '1'='1 & !b:*")).isEqualTo("a:* & or:* & 1:* & 1:* & b:*");
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("&|!:*()")).isEmpty();
        assertThat(R2dbcSearchOperationAdapterImpl.tsquery("a b c d e f g h i j")).isEqualTo("a:* & b:* & c:* & d:* & e:* & f:* & g:* & h:*");
    }

    @Test
    @DisplayName("ILIKE pattern: %, _ and \\ escaped")
    void patternEscapesMetacharacters() {
        assertThat(R2dbcSearchOperationAdapterImpl.pattern(" 50%_a\\b ")).isEqualTo("%50\\%\\_a\\\\b%");
    }

    @Test
    @DisplayName("the query reads no sensitive table, and each branch is isolated to the tenant")
    void noSensitiveTable() {
        String sql = R2dbcSearchOperationAdapterImpl.SQL;
        assertThat(sql).doesNotContain("secret", "identity", "\"user\"", "s_iam");
        int branches = sql.split(" union all ").length;
        assertThat(sql.split("tenant_id = :tenant_id", -1).length - 1).isEqualTo(branches);
    }
}
