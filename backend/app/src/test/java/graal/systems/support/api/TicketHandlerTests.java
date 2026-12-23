package graal.systems.support.api;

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

import graal.systems.core.*;
import graal.systems.support.ApiConfiguration;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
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

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static graal.systems.support.api.Constants.DATA_ERROR;
import static graal.systems.support.api.Constants.DATA_TICKET;
import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class TicketHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @BeforeEach
    public void before() {
        Mockito.reset(this.ticketManagerInputPort, this.signupGate);
        Mockito.when(this.signupGate.admit(Mockito.any(), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.signupGate.requireOperator()).thenReturn(Mono.empty());
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.ticketManagerInputPort);
    }

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @Test
    @DisplayName("Find an ticket by id, as JSON")
    public void findTicketById_json() {

        // Given
        Ticket ticket = getTicket();
        ticket.setId("id-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ticket.setCreated(now);
        ticket.setUpdated(now);

        when(this.ticketManagerInputPort.findTicketByTicketId(this.tenant, "id-1")).thenReturn(Mono.just(ticket));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tickets/id-1")
                .accept(DATA_TICKET)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(DATA_TICKET)
                .expectBody().json("""
                        {
                           "description":"I need a tenant",
                           "details":{
                              "company":{
                                 "address":"address-1",
                                 "city":"city-1",
                                 "country":"country-1",
                                 "name":"ACME"
                              },
                              "contact":{
                                 "email":"me@me.me",
                                 "first_name":"me",
                                 "last_name":"ME",
                                 "phone": "+33"
                              },
                              "payment_method": {
                               "details": {
                                  "type":"trial"
                               }
                              },
                              "support_plan":"basic",
                              "type":"subscription"
                           },
                           "id":"id-1",
                           "title":"Please, create me a tenant"
                        }
                         """);
        Mockito.verify(this.ticketManagerInputPort).findTicketByTicketId(this.tenant, "id-1");
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
    }

    @Test
    @DisplayName("Find an ticket by name but not found, as JSON")
    public void findTicketByIdNotFound_json() {

        // Given
        when(this.ticketManagerInputPort.findTicketByTicketId(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tickets/unknown")
                .accept(DATA_TICKET)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"TICKET_NOT_FOUND",
                            "message":"Ticket unknown doesn't exist"
                        }
                        """);
        Mockito.verify(this.ticketManagerInputPort).findTicketByTicketId(this.tenant, "unknown");
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
    }

    @Test
    @DisplayName("Find all tickets, as JSON")
    public void findTickets_json() {

        // Given
        Ticket ticket = getTicket();
        ticket.setId("id-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ticket.setCreated(now);
        ticket.setUpdated(now);
        when(this.ticketManagerInputPort.findTickets(this.tenant)).thenReturn(Flux.just(ticket));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tickets")
                .accept(DATA_TICKET)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(DATA_TICKET)
                .expectBody().json("""
                        [
                             {
                               "description":"I need a tenant",
                               "details":{
                                  "company":{
                                     "address":"address-1",
                                     "city":"city-1",
                                     "country":"country-1",
                                     "name":"ACME"
                                  },
                                  "contact":{
                                     "email":"me@me.me",
                                     "first_name":"me",
                                     "last_name":"ME",
                                     "phone": "+33"
                                  },
                                  "payment_method": {
                                   "details": {
                                      "type":"trial"
                                   }
                                  },
                                  "support_plan":"basic",
                                  "type":"subscription"
                               },
                               "id":"id-1",
                               "title":"Please, create me a tenant"
                            }
                        ]
                        """);
        Mockito.verify(this.ticketManagerInputPort).findTickets(this.tenant);
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
    }

    @Test
    @DisplayName("Create a new ticket without tenant")
    public void createTicket() {

        // Given
        Ticket ticket = new Ticket();
        ticket.setTitle("Please, create me a tenant");
        ticket.setDescription("I need a tenant");
        SubscriptionDetails details = new SubscriptionDetails();
        Company company = new Company();
        company.setName("ACME");
        company.setAddress("address-1");
        company.setCountry("country-1");
        company.setCity("city-1");
        details.setCompany(company);
        Contact contact = new Contact();
        contact.setEmail("me@me.me");
        contact.setFirstName("me");
        contact.setLastName("ME");
        contact.setPassword("***");
        contact.setPhone("+33");
        details.setContact(contact);
        details.setSupportPlan("basic");
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(new TrialDetails());
        details.setPaymentMethod(paymentMethod);
        ticket.setDetails(details);

        Ticket expectedTicket = new Ticket();
        expectedTicket.setTitle("Please, create me a tenant");
        expectedTicket.setDescription("I need a tenant");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        expectedTicket.setCreated(now);
        expectedTicket.setUpdated(now);
        expectedTicket.setDetails(details);
        expectedTicket.setId("id-1");

        Optional<Tenant> tenant = Optional.empty();

        when(this.ticketManagerInputPort.createTicket(Mockito.eq(tenant), Mockito.eq(ticket), Mockito.eq(false), Mockito.any())).thenReturn(Mono.just(expectedTicket));
        when(this.tenantWebArgumentResolver.getOptionalTenant(Mockito.any())).thenReturn(Mono.just(tenant));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/tickets")
                .accept(DATA_TICKET)
                .contentType(DATA_TICKET)
                .bodyValue("""
                        {
                           "description":"I need a tenant",
                           "details":{
                              "company":{
                                 "address":"address-1",
                                 "city":"city-1",
                                 "country":"country-1",
                                 "name":"ACME"
                              },
                              "contact":{
                                 "email":"me@me.me",
                                 "first_name":"me",
                                 "last_name":"ME",
                                 "password":"***",
                                 "phone": "+33"
                              },
                              "payment_method": {
                               "details": {
                                  "type":"trial"
                               }
                              },
                              "support_plan":"basic",
                              "type":"subscription"
                           },
                           "title":"Please, create me a tenant"
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(Constants.DATA_TICKET)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/tickets/id-1")
                .expectBody().json("""
                        {
                           "id":"id-1",
                           "description":"I need a tenant",
                           "details":{
                              "company":{
                                 "address":"address-1",
                                 "city":"city-1",
                                 "country":"country-1",
                                 "name":"ACME"
                              },
                              "contact":{
                                 "email":"me@me.me",
                                 "first_name":"me",
                                 "last_name":"ME",
                                 "phone": "+33"
                              },
                              "payment_method": {
                               "details": {
                                  "type":"trial"
                               }
                              },
                              "support_plan":"basic",
                              "type":"subscription"
                           },
                           "title":"Please, create me a tenant"
                        }
                        """);
        Mockito.verify(this.ticketManagerInputPort).createTicket(Mockito.eq(tenant), Mockito.eq(ticket), Mockito.eq(false), Mockito.any());
        Mockito.verify(this.tenantWebArgumentResolver).getOptionalTenant(Mockito.any());
    }

    private String getBase() {
        return Constants.V1;
    }

    private Ticket getTicket() {
        Ticket ticket = new Ticket();
        ticket.setTitle("Please, create me a tenant");
        ticket.setDescription("I need a tenant");
        SubscriptionDetails details = new SubscriptionDetails();
        Company company = new Company();
        company.setName("ACME");
        company.setAddress("address-1");
        company.setCountry("country-1");
        company.setCity("city-1");
        details.setCompany(company);
        Contact contact = new Contact();
        contact.setEmail("me@me.me");
        contact.setFirstName("me");
        contact.setLastName("ME");
        contact.setPassword("***");
        contact.setPhone("+33");
        details.setContact(contact);
        details.setSupportPlan("basic");
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(new TrialDetails());
        details.setPaymentMethod(paymentMethod);
        ticket.setDetails(details);
        return ticket;
    }

    /** A SEPA subscription ticket as it is STORED: masked IBAN, sealed value and proof in metadata. */
    private static Ticket sepaTicket(String id) {
        SepaDetails sepa = new SepaDetails();
        sepa.setHolderName("Energie SA");
        sepa.setIban("FR76*******************0189");
        sepa.setCountry("FR");
        Metadata metadata = new Metadata();
        metadata.set(graal.systems.support.SubscriptionTicketSecrets.SEALED_IBAN, "enc:v2:TEST-SEALED");
        metadata.set(graal.systems.support.SubscriptionTicketSecrets.SIGNED_IP, "203.0.113.7");
        metadata.set(graal.systems.support.SubscriptionTicketSecrets.SIGNED_USER_AGENT, "Mozilla/5.0 (test)");
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(sepa);
        paymentMethod.setMetadata(metadata);
        SubscriptionDetails details = new SubscriptionDetails();
        details.setSupportPlan("basic");
        details.setPaymentMethod(paymentMethod);
        Contact contact = new Contact();
        contact.setEmail("claire@energie.test");
        contact.setFirstName("Claire");
        contact.setPassword("enc:v2:MDP-SEALED");
        details.setContact(contact);
        Ticket ticket = new Ticket();
        ticket.setId(id);
        ticket.setTitle("Subscription");
        ticket.setDetails(details);
        return ticket;
    }

    private static void assertNoMandateInternals(String body) {
        org.assertj.core.api.Assertions.assertThat(body)
                .contains("FR76*******************0189")
                .doesNotContain("sepa_sealed_iban").doesNotContain("TEST-SEALED")
                .doesNotContain("sepa_signed_ip").doesNotContain("203.0.113.7")
                .doesNotContain("sepa_signed_user_agent").doesNotContain("Mozilla/5.0 (test)")
                .doesNotContain("\"password\":\"").doesNotContain("MDP-SEALED")
                .contains("claire@energie.test");
    }

    @Test
    @DisplayName("declared SEPA: GET /tickets/{id} and GET /tickets return neither the sealed value nor the proof, only the masked IBAN")
    public void sepaMandateInternalsAreNeverRead() {
        Ticket stored = sepaTicket("id-sepa");
        when(this.ticketManagerInputPort.findTicketByTicketId(this.tenant, "id-sepa")).thenReturn(Mono.just(stored));
        when(this.ticketManagerInputPort.findTickets(this.tenant)).thenReturn(Flux.just(sepaTicket("id-sepa")));

        String one = this.webTestClient.get().uri(getBase() + "/tickets/id-sepa").accept(DATA_TICKET).exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        String all = this.webTestClient.get().uri(getBase() + "/tickets").accept(DATA_TICKET).exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();

        assertNoMandateInternals(one);
        assertNoMandateInternals(all);
        // The domain object keeps the sealed value: it is used to sign the mandate when the tenant is created.
        org.assertj.core.api.Assertions.assertThat(stored.getDetails()).isInstanceOfSatisfying(SubscriptionDetails.class,
                d -> org.assertj.core.api.Assertions.assertThat(d.getPaymentMethod().getMetadata().any())
                        .containsKey(graal.systems.support.SubscriptionTicketSecrets.SEALED_IBAN));
        Mockito.verify(this.ticketManagerInputPort).findTicketByTicketId(this.tenant, "id-sepa");
        Mockito.verify(this.ticketManagerInputPort).findTickets(this.tenant);
    }

    @Test
    @DisplayName("declared SEPA: the 201 response of POST /tickets returns neither the sealed value nor the signatory's IP")
    public void sepaMandateInternalsAreNotInTheCreationResponse() {
        when(this.tenantWebArgumentResolver.getOptionalTenant(Mockito.any())).thenReturn(Mono.just(Optional.empty()));
        when(this.ticketManagerInputPort.createTicket(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(Mono.just(sepaTicket("id-new")));

        String body = this.webTestClient.post().uri(getBase() + "/tickets").accept(DATA_TICKET).contentType(DATA_TICKET)
                .header("X-Real-IP", "203.0.113.7")
                .bodyValue("""
                        {"title":"Subscription","details":{"type":"subscription","support_plan":"basic",
                         "payment_method":{"details":{"type":"sepa","holder_name":"Energie SA","iban":"FR7630006000011234567890189"}}}}
                        """)
                .exchange().expectStatus().isCreated().expectBody(String.class).returnResult().getResponseBody();

        assertNoMandateInternals(body);
        org.mockito.ArgumentCaptor<graal.systems.support.SignatureEvidence> evidence =
                org.mockito.ArgumentCaptor.forClass(graal.systems.support.SignatureEvidence.class);
        Mockito.verify(this.ticketManagerInputPort).createTicket(Mockito.any(), Mockito.any(), Mockito.any(), evidence.capture());
        org.assertj.core.api.Assertions.assertThat(evidence.getValue().ip()).as("X-Real-IP passed to the domain").isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("POST /signup-invitations (D9): 201, token returned, never cached; refusal of the port propagated")
    public void signupInvitationIsIssuedNoStore() {
        Instant exp = Instant.parse("2026-11-22T10:00:00Z");
        when(this.signupGate.invite("a@b.c", java.time.Duration.ofHours(48)))
                .thenReturn(Mono.just(new graal.systems.support.SignupInvitation("tok", "a@b.c", exp)));

        this.webTestClient.post().uri(getBase() + "/signup-invitations")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"a@b.c\",\"validityHours\":48}").exchange()
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("$.token").isEqualTo("tok").jsonPath("$.email").isEqualTo("a@b.c");

        when(this.signupGate.invite("x@y.z", null)).thenReturn(Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("signup-invitation")));
        this.webTestClient.post().uri(getBase() + "/signup-invitations")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"x@y.z\"}").exchange()
                .expectStatus().is4xxClientError();
    }

    @Test
    @DisplayName("CLEAR-TEXT password (ticket from before sealing): neither GET /tickets/{id} nor the list returns it")
    public void aPlaintextPasswordIsNeverRead() {
        Ticket legacy = getTicket();
        legacy.setId("id-old");
        ((SubscriptionDetails) legacy.getDetails()).getContact().setPassword("clear-text-password");
        when(this.ticketManagerInputPort.findTicketByTicketId(this.tenant, "id-old")).thenReturn(Mono.just(legacy));

        String one = this.webTestClient.get().uri(getBase() + "/tickets/id-old").accept(DATA_TICKET).exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();

        org.assertj.core.api.Assertions.assertThat(one).doesNotContain("\"password\":\"").doesNotContain("clear-text-password")
                .contains("me@me.me");
        Mockito.verify(this.ticketManagerInputPort).findTicketByTicketId(this.tenant, "id-old");
    }

    @Test
    @DisplayName("PATCH /tickets/{id}: the response returns neither password nor sealed value")
    public void thePatchResponseCarriesNoSecret() {
        when(this.ticketManagerInputPort.findTicketByTicketId(this.tenant, "id-sepa")).thenReturn(Mono.just(sepaTicket("id-sepa")));
        when(this.ticketManagerInputPort.updateTicket(Mockito.eq(this.tenant), Mockito.any(), Mockito.any()))
                .thenAnswer(a -> Mono.just((Ticket) a.getArgument(2)));

        String body = this.webTestClient.patch().uri(getBase() + "/tickets/id-sepa").accept(DATA_TICKET)
                .contentType(Constants.DATA_PATCH)
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/title\",\"value\":\"Subscription reviewed\"}]")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();

        assertNoMandateInternals(body);
        org.assertj.core.api.Assertions.assertThat(body).contains("Subscription reviewed");
        // What the domain receives keeps its sealed values: the PATCH does not erase them.
        org.mockito.ArgumentCaptor<Ticket> written = org.mockito.ArgumentCaptor.forClass(Ticket.class);
        Mockito.verify(this.ticketManagerInputPort).findTicketByTicketId(this.tenant, "id-sepa");
        Mockito.verify(this.ticketManagerInputPort).updateTicket(Mockito.eq(this.tenant), Mockito.any(), written.capture());
        org.assertj.core.api.Assertions.assertThat(((SubscriptionDetails) written.getValue().getDetails()).getContact().getPassword())
                .isEqualTo("enc:v2:MDP-SEALED");
    }
}
