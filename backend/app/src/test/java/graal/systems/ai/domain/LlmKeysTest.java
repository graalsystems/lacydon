package graal.systems.ai.domain;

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

class LlmKeysTest {

    @Test
    @DisplayName("une clé générée se relit, et seule son empreinte la reconnaît")
    void generatedKeysRoundTrip() {
        LlmKeys.Generated g = LlmKeys.generate("energie-demo");
        LlmKeys.Parsed p = LlmKeys.parse(g.token()).orElseThrow();
        assertThat(p.tenantId()).isEqualTo("energie-demo");
        assertThat(p.keyId()).isEqualTo(g.keyId());
        assertThat(LlmKeys.matches(p.secret(), g.secretHash())).isTrue();
        assertThat(LlmKeys.matches(p.secret() + "x", g.secretHash())).isFalse();
        assertThat(g.secretHash()).doesNotContain(p.secret());
        assertThat(LlmKeys.generate("energie-demo").token()).isNotEqualTo(g.token());
    }

    @Test
    @DisplayName("une clé mal formée n'est pas lue")
    void malformedKeysAreRejected() {
        assertThat(LlmKeys.parse("gk1.a.b")).isEmpty();
        assertThat(LlmKeys.parse("gk1.a.b.c.d")).isEmpty();
        assertThat(LlmKeys.parse("gk1..b.c")).isEmpty();
        assertThat(LlmKeys.parse("gk1.a/b.c.d")).isEmpty();
        assertThat(LlmKeys.parse("grt1.a.b.c")).isEmpty();
        assertThat(LlmKeys.parse(null)).isEmpty();
    }
}
