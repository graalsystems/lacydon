package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.TestAuthentication;
import org.springframework.context.annotation.Import;
import graal.systems.billing.ApiConfiguration;
import graal.systems.core.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@Import(TestAuthentication.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class PaymentMethodHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.paymentMethodManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.paymentMethodManagerInputPort);
    }

    @Test
    @DisplayName("Find an paymentMethod by id, as JSON")
    public void findPaymentMethodById_json() {

        // Given
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setId("paymentMethod1");
        paymentMethod.setDetails(new TrialDetails());

        when(this.paymentMethodManagerInputPort.findPaymentMethodById(this.tenant, "paymentMethod1")).thenReturn(Mono.just(paymentMethod));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/paymentmethods/paymentMethod1")
                .accept(Constants.DATA_PAYMENT_METHOD)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_PAYMENT_METHOD)
                .expectBody().json("""
                        {
                            "id":"paymentMethod1",
                            "details": {
                                "type":"trial"
                            }
                        }
                        """);
        Mockito.verify(this.paymentMethodManagerInputPort).findPaymentMethodById(this.tenant, "paymentMethod1");
    }

    @Test
    @DisplayName("Find an paymentMethod by id but not found, as JSON")
    public void findPaymentMethodByIdNotFound_json() {

        // Given
        when(this.paymentMethodManagerInputPort.findPaymentMethodById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/paymentmethods/unknown")
                .accept(Constants.DATA_PAYMENT_METHOD)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"PAYMENT_METHOD_NOT_FOUND",
                            "message":"No payment method found unknown"
                        }
                        """);
        Mockito.verify(this.paymentMethodManagerInputPort).findPaymentMethodById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Find all paymentMethods, as JSON")
    public void findPaymentMethods_json() {

        // Given
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setId("paymentMethod1");
        // The card lives in details (DetailsMixin, "type"); PCI: never a CVC, masked number.
        CreditCardDetails card = new CreditCardDetails();
        card.setNumber("4242 4242 4242 4242");
        paymentMethod.setDetails(card);
        when(this.paymentMethodManagerInputPort.findPaymentMethods(this.tenant)).thenReturn(Flux.just(paymentMethod));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/paymentmethods")
                .accept(Constants.DATA_PAYMENT_METHOD)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_PAYMENT_METHOD)
                .expectBody()
                .jsonPath("$[0].details.cvc").doesNotExist()
                .jsonPath("$[0].details.number").isEqualTo("**** **** **** 4242")
                .json("""
                        [
                            {
                                "id":"paymentMethod1",
                                "details": {
                                    "type":"credit_card"
                                }
                            }
                        ]
                        """);
        Mockito.verify(this.paymentMethodManagerInputPort).findPaymentMethods(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}
