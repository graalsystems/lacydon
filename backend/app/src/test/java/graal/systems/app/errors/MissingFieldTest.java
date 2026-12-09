// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.errors;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MissingFieldTest {

    @Test
    void aBindNullNamesTheParameter() {
        Throwable e = new RuntimeException(new IllegalArgumentException("Value for parameter source must not be null. Use bindNull(…) instead."));
        assertThat(MissingField.of(e)).contains("source");
    }

    @Test
    void aNotNullViolationNamesTheColumn() {
        Throwable e = new RuntimeException("execute; SQL [insert …]; null value in column \"tenant_id\" of relation \"infrastructure\" violates not-null constraint");
        assertThat(MissingField.of(e)).contains("tenant_id");
    }

    @Test
    void anythingElseIsNotAMissingField() {
        assertThat(MissingField.of(new IllegalStateException("Unexpected value: user"))).isEmpty();
        assertThat(MissingField.of(new NullPointerException())).isEmpty();
    }
}
