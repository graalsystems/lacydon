package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code graal.billing.mode} (ADR 0089): two values, one default, and a refusal to start that names the variable. */
class BillingModeTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(ApiConfiguration.class);

    @Test
    @DisplayName("saas and self-hosted (case and spaces ignored); empty or absent: self-hosted")
    void knownValues() {
        assertThat(BillingMode.parse("saas")).isEqualTo(BillingMode.SAAS);
        assertThat(BillingMode.parse(" SaaS ")).isEqualTo(BillingMode.SAAS);
        assertThat(BillingMode.parse("self-hosted")).isEqualTo(BillingMode.SELF_HOSTED);
        assertThat(BillingMode.parse("")).isEqualTo(BillingMode.SELF_HOSTED);
        assertThat(BillingMode.parse(null)).isEqualTo(BillingMode.SELF_HOSTED);
        assertThat(BillingMode.SAAS.value()).isEqualTo("saas");
        assertThat(BillingMode.SELF_HOSTED.value()).isEqualTo("self-hosted");
    }

    @Test
    @DisplayName("an unknown value is refused, naming the variable and the accepted values — no silent fallback")
    void unknownValuesAreRefused() {
        for (String unknown : new String[]{"selfhosted", "self_hosted", "on-premise", "SAAS2", "true"}) {
            assertThatThrownBy(() -> BillingMode.parse(unknown)).as(unknown)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("GRAAL_BILLING_MODE")
                    .hasMessageContaining(unknown)
                    .hasMessageContaining("saas or self-hosted");
        }
    }

    @Test
    @DisplayName("the context: default self-hosted; saas read; an unknown value prevents startup")
    void theContextRefusesToStartOnAnUnknownMode() {
        this.runner.run(context -> assertThat(context.getBean(BillingMode.class)).isEqualTo(BillingMode.SELF_HOSTED));
        this.runner.withPropertyValues("graal.billing.mode=saas")
                .run(context -> assertThat(context.getBean(BillingMode.class)).isEqualTo(BillingMode.SAAS));
        this.runner.withPropertyValues("graal.billing.mode=")
                .run(context -> assertThat(context.getBean(BillingMode.class)).as("empty: the default").isEqualTo(BillingMode.SELF_HOSTED));
        this.runner.withPropertyValues("graal.billing.mode=sass").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("GRAAL_BILLING_MODE")
                    .hasMessageContaining("sass");
        });
    }
}
