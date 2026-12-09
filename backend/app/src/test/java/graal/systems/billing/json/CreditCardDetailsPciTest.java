// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.json;

import graal.systems.core.CreditCardDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Views;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** PCI : graal ne garde ni ne rend JAMAIS le CVC d'une carte, ni son numéro complet. */
class CreditCardDetailsPciTest {

    private static final JsonMapper MAPPER;

    static {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        MAPPER = builder.build();
    }

    private static final String RECU = """
            {"id":"pm1","details":{"type":"credit_card","number":"4242 4242 4242 4242","cvc":"123","expiration_month":"12"}}
            """;

    @Test
    @DisplayName("un cvc reçu est ignoré et le numéro masqué dès la lecture : ni en mémoire, ni en base, ni en réponse")
    void cvcIsDroppedAndNumberMaskedOnRead() {
        PaymentMethod paymentMethod = MAPPER.readValue(RECU, PaymentMethod.class);
        CreditCardDetails card = (CreditCardDetails) paymentMethod.getDetails();
        assertThat(card.getNumber()).isEqualTo("**** **** **** 4242");

        // Ce que l'adaptateur R2DBC écrit (sans vue) et ce que les handlers rendent (Public, Internal).
        for (String written : new String[]{
                MAPPER.writeValueAsString(paymentMethod),
                MAPPER.writerWithView(Views.Public.class).writeValueAsString(paymentMethod),
                MAPPER.writerWithView(Views.Internal.class).writeValueAsString(paymentMethod)}) {
            assertThat(written).doesNotContain("cvc").doesNotContain("123").doesNotContain("4242 4242 4242 4242")
                    .contains("**** **** **** 4242");
        }
    }

    @Test
    @DisplayName("le masque est idempotent et ne garde que les quatre derniers chiffres")
    void maskIsIdempotent() {
        assertThat(CreditCardDetails.mask("4242-4242-4242-4242")).isEqualTo("**** **** **** 4242");
        assertThat(CreditCardDetails.mask(CreditCardDetails.mask("5555555555554444"))).isEqualTo("**** **** **** 4444");
        assertThat(CreditCardDetails.mask("12")).isEqualTo("****");
        assertThat(CreditCardDetails.mask(null)).isNull();
    }
}
