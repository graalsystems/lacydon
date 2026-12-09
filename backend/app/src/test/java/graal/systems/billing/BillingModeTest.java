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

/** {@code graal.billing.mode} (ADR 0089) : deux valeurs, un défaut, et un refus de démarrer qui nomme la variable. */
class BillingModeTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(ApiConfiguration.class);

    @Test
    @DisplayName("saas et self-hosted (casse et espaces ignorés) ; vide ou absent : self-hosted")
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
    @DisplayName("une valeur inconnue est refusée en nommant la variable et les valeurs admises — pas de repli silencieux")
    void unknownValuesAreRefused() {
        for (String unknown : new String[]{"selfhosted", "self_hosted", "on-premise", "SAAS2", "true"}) {
            assertThatThrownBy(() -> BillingMode.parse(unknown)).as(unknown)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("GRAAL_BILLING_MODE")
                    .hasMessageContaining(unknown)
                    .hasMessageContaining("saas ou self-hosted");
        }
    }

    @Test
    @DisplayName("le contexte : défaut self-hosted ; saas lu ; une valeur inconnue empêche le démarrage")
    void theContextRefusesToStartOnAnUnknownMode() {
        this.runner.run(context -> assertThat(context.getBean(BillingMode.class)).isEqualTo(BillingMode.SELF_HOSTED));
        this.runner.withPropertyValues("graal.billing.mode=saas")
                .run(context -> assertThat(context.getBean(BillingMode.class)).isEqualTo(BillingMode.SAAS));
        this.runner.withPropertyValues("graal.billing.mode=")
                .run(context -> assertThat(context.getBean(BillingMode.class)).as("vide : le défaut").isEqualTo(BillingMode.SELF_HOSTED));
        this.runner.withPropertyValues("graal.billing.mode=sass").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("GRAAL_BILLING_MODE")
                    .hasMessageContaining("sass");
        });
    }
}
