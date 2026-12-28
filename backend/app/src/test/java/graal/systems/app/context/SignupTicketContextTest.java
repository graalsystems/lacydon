package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.notification.Message;
import graal.systems.notification.domain.MessageManager;
import graal.systems.support.Ticket;
import graal.systems.support.adapter.TicketRepositoryAdapter;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.kubernetes.MinioTenantPlatformAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Accepting a sign-up ticket on the real context and database: it creates the organization as {@code POST /tenants}
 * does, then its first user. A failure after the creation leaves no organization behind, so that a second try makes
 * only one.
 */
@TestPropertySource(properties = "s3.admin.type=minio")
class SignupTicketContextTest extends FullContextTest {

    private static final MediaType TICKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.ticket+json");
    private static final MediaType ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.action+json");

    private static final String PHONE = "+33 1 99 00 41 27";

    private final String company = "signup-" + UUID.randomUUID().toString().substring(0, 8);

    @LocalServerPort
    int port;

    @Autowired
    TicketRepositoryAdapter tickets;

    @MockitoBean
    TenantIdentityAdapter identity;

    /** No object storage in the harness. */
    @MockitoBean
    MinioTenantPlatformAdapter storage;

    @MockitoBean
    RemoteUserRegistryAdapter accounts;

    @MockitoBean
    MessageManager messages;

    @BeforeEach
    void wire() {
        FullContext.seedTwoTenants();
        when(this.identity.createTenant(any())).thenAnswer(call -> Mono.just(call.<Tenant>getArgument(0)));
        when(this.identity.deleteTenant(any())).thenReturn(Mono.empty());
        when(this.storage.isSupported("minio")).thenReturn(true);
        when(this.storage.createTenantResources(any())).thenAnswer(call -> Mono.just(call.<Tenant>getArgument(0)));
        when(this.storage.enrichMetadata(any())).thenAnswer(call -> Mono.just(call.<Tenant>getArgument(0)));
        when(this.storage.deleteTenantResources(any())).thenReturn(Mono.empty());
        when(this.messages.sendMessage(any(), any(), any())).thenAnswer(call -> Mono.just(call.<Message>getArgument(1)));
    }

    @AfterEach
    void clean() {
        String mine = "(select id from s_tenant.tenant where name = '" + this.company + "')";
        for (String table : new String[]{"s_iam.role_assignment", "s_iam.\"user\"", "s_billing.payment_method", "s_billing.subscription"}) {
            FullContext.sql("delete from " + table + " where tenant_id in " + mine);
        }
        FullContext.sql("delete from s_tenant.tenant where name = '" + this.company + "'",
                "delete from s_support.ticket where title = '" + this.company + "'");
    }

    private void accountsAreCreated() {
        when(this.accounts.createUser(any(), any())).thenAnswer(call -> {
            User user = call.getArgument(1);
            user.setRemoteUserId("remote-" + this.company);
            return Mono.just(user);
        });
    }

    private EntityExchangeResult<String> post(String uri, MediaType type, String body) {
        return post(FullContext.ADMIN_TENANT, uri, type, body);
    }

    private EntityExchangeResult<String> post(String organization, String uri, MediaType type, String body) {
        return this.client.mutate().responseTimeout(Duration.ofMinutes(2)).build()
                .post().uri(uri)
                .header("X-Tenant", organization)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .contentType(type).accept(type)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private String openTicket() {
        return openTicket("{\"details\":{\"type\":\"trial\"}}");
    }

    private String openTicket(String paymentMethod) {
        EntityExchangeResult<String> created = post("/api/v1/tickets", TICKET, "{\"title\":\"" + this.company
                + "\",\"description\":\"Sign-up\",\"details\":{\"type\":\"subscription\",\"support_plan\":\"basic\","
                + "\"company\":{\"name\":\"" + this.company + "\"},"
                + "\"contact\":{\"first_name\":\"Claire\",\"last_name\":\"Martin\",\"email\":\"claire@graal.test\",\"password\":\"not-a-real-one\",\"phone\":\"" + PHONE + "\"},"
                + "\"payment_method\":" + paymentMethod + "}}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        return FullContext.queryString("select id from s_support.ticket where title = '" + this.company + "'");
    }

    private EntityExchangeResult<String> accept(String ticketId) {
        return post("/api/v1/tickets/" + ticketId + "/actions", ACTION, "{\"type\":\"accept\"}");
    }

    private String count(String from) {
        return FullContext.queryString("select count(*) from " + from);
    }

    private String organizations() {
        return count("s_tenant.tenant where name = '" + this.company + "'");
    }

    private String status(String ticketId) {
        return FullContext.queryString("select status from s_support.ticket where id = '" + ticketId + "'");
    }

    @Test
    @DisplayName("accepted: the organization, its first user and role, the subscription, the payment method, the mail")
    void accepted() {
        accountsAreCreated();
        String ticket = openTicket();

        EntityExchangeResult<String> answer = accept(ticket);

        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(201);
        String id = FullContext.queryString("select id from s_tenant.tenant where name = '" + this.company + "'");
        assertThat(id).isNotBlank();
        String where = " where name = '" + this.company + "'";
        assertThat(FullContext.queryString("select realm from s_tenant.tenant" + where)).isNotBlank();
        assertThat(FullContext.queryString("select metadata::text from s_tenant.tenant" + where))
                .contains("claire@graal.test").doesNotContain("password\":\"");
        String owned = " where tenant_id = '" + id + "'";
        assertThat(count("s_iam.\"user\"" + owned)).isEqualTo("1");
        assertThat(count("s_iam.role_assignment" + owned + " and role_id = '0000-0000-0000-0001'")).isEqualTo("1");
        assertThat(count("s_billing.subscription" + owned)).isEqualTo("1");
        assertThat(count("s_billing.payment_method" + owned)).isEqualTo("1");
        assertThat(status(ticket)).isEqualToIgnoringCase("closed");
        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(this.messages, atLeastOnce()).sendMessage(any(), sent.capture(), any(Optional.class));
        assertThat(sent.getAllValues()).extracting(Message::getBody).contains("template:welcome");
    }

    @Test
    @DisplayName("a failure after the creation removes the organization and says why; a second try makes only one")
    void failureAfterTheCreation() {
        when(this.accounts.createUser(any(), any())).thenReturn(Mono.error(
                graal.systems.iam.StandardErrorCodes.USER_CREATION_FAILED.wrapAsException("admin")));
        String ticket = openTicket();

        EntityExchangeResult<String> first = accept(ticket);

        assertThat(first.getResponseBody()).as(first.getResponseBody()).contains("USER_CREATION_FAILED");
        assertThat(organizations()).isEqualTo("0");
        assertThat(status(ticket)).isEqualToIgnoringCase("open");

        accountsAreCreated();
        EntityExchangeResult<String> second = accept(ticket);

        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(201);
        assertThat(organizations()).isEqualTo("1");
        assertThat(status(ticket)).isEqualToIgnoringCase("closed");
    }

    @Test
    @DisplayName("neither the password, its sealed form nor the person is written to the log, even when no message leaves")
    void passwordInNoLog() {
        accountsAreCreated();
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        lines.start();
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        Logger graal = (Logger) LoggerFactory.getLogger("graal.systems");
        Logger support = (Logger) LoggerFactory.getLogger("graal.systems.support");
        Level graalBefore = graal.getLevel();
        Level supportBefore = support.getLevel();
        root.addAppender(lines);
        graal.setLevel(Level.DEBUG);
        support.setLevel(Level.DEBUG);
        try {
            String ticket = openTicket();
            doReturn(Mono.error(new org.springframework.mail.MailSendException("Failed messages: jakarta.mail.SendFailedException: "
                    + "Invalid Addresses; nested exception is: 550 5.1.1 <claire@graal.test>: Recipient address rejected")))
                    .when(this.messages).sendMessage(any(), any(), any());
            assertThat(accept(ticket).getStatus().value()).isEqualTo(201);
        } finally {
            root.detachAppender(lines);
            graal.setLevel(graalBefore);
            support.setLevel(supportBefore);
        }

        assertThat(lines.list).extracting(event -> event.getFormattedMessage() + "\n" + ThrowableProxyUtil.asString(event.getThrowableProxy()))
                .anyMatch(line -> line.contains("Create admin user"))
                .anyMatch(line -> line.contains("Can not send the welcome message") && line.contains("550 5.1.1 [address] Recipient address rejected"))
                .noneMatch(line -> List.of("not-a-real-one", "enc:v", "Martin", "claire@graal.test", PHONE).stream().anyMatch(line::contains));
    }

    private static final String LOOKS_SEALED = "enc:v2:00000000:AAAA:AAAA";

    private void patch(String ticketId, String operation) {
        EntityExchangeResult<String> answer = answerToPatch(ticketId, operation);
        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(200);
    }

    private void patchIsRefused(String ticketId, String operation, String code) {
        EntityExchangeResult<String> answer = answerToPatch(ticketId, operation);
        assertThat(answer.getStatus().value()).as(operation).isEqualTo(400);
        assertThat(answer.getResponseBody()).contains("\"" + code + "\"");
    }

    private EntityExchangeResult<String> answerToPatch(String ticketId, String operation) {
        return this.client.mutate().responseTimeout(Duration.ofMinutes(2)).build()
                .patch().uri("/api/v1/tickets/" + ticketId)
                .header("X-Tenant", FullContext.ADMIN_TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .contentType(MediaType.parseMediaType("application/json-patch+json;charset=UTF-8")).accept(TICKET)
                .bodyValue("[" + operation + "]")
                .exchange().expectBody(String.class).returnResult();
    }

    private String stored(String ticketId, String path) {
        return FullContext.queryString("select details::jsonb #>> '{" + path + "}' from s_support.ticket where id = '" + ticketId + "'");
    }

    private void rotationReadsEverything() {
        EntityExchangeResult<String> report = post("/api/v1/secrets-rotation", MediaType.APPLICATION_JSON, "{}");
        assertThat(report.getStatus().value()).as(report.getResponseBody()).isEqualTo(200);
        assertThat(report.getResponseBody()).contains("\"failed\":0");
    }

    @Test
    @DisplayName("a request cannot store the keys the platform writes in a payment method")
    void platformKeysOfANewRequest() {
        String ticket = openTicket("{\"details\":{\"type\":\"trial\"},\"metadata\":{\"sepa_sealed_iban\":\"" + LOOKS_SEALED
                + "\",\"sepa_signed_ip\":\"192.0.2.1\",\"sepa_signed_user_agent\":\"x\",\"note\":\"mine\"}}");

        assertThat(stored(ticket, "payment_method,metadata")).contains("mine").doesNotContain("sepa_");
        rotationReadsEverything();
    }

    @Test
    @DisplayName("a changed password is typed text, even when it looks sealed")
    void changedPasswordThatLooksSealed() {
        java.util.concurrent.atomic.AtomicReference<String> received = new java.util.concurrent.atomic.AtomicReference<>();
        when(this.accounts.createUser(any(), any())).thenAnswer(call -> {
            User user = call.getArgument(1);
            received.set(user.getPassword());
            user.setRemoteUserId("remote-" + this.company);
            return Mono.just(user);
        });
        String ticket = openTicket();

        patch(ticket, "{\"op\":\"replace\",\"path\":\"/details/contact/password\",\"value\":\"" + LOOKS_SEALED + "\"}");

        assertThat(stored(ticket, "contact,password")).startsWith("enc:v2:").isNotEqualTo(LOOKS_SEALED);
        rotationReadsEverything();
        assertThat(accept(ticket).getStatus().value()).isEqualTo(201);
        assertThat(received.get()).isEqualTo(LOOKS_SEALED);
    }

    @Test
    @DisplayName("a change of the request keeps the platform keys of the stored one, and adds none")
    void platformKeysOfAChange() {
        String trial = openTicket();
        patch(trial, "{\"op\":\"add\",\"path\":\"/details/payment_method/metadata\",\"value\":{\"sepa_sealed_iban\":\"" + LOOKS_SEALED + "\"}}");
        assertThat(stored(trial, "payment_method,metadata,sepa_sealed_iban")).isNull();
        // Stored by an earlier version: any change lets it go, or the rotation could never open it.
        FullContext.sql("update s_support.ticket set details = jsonb_set(details::jsonb, '{payment_method,metadata}', '{\"sepa_sealed_iban\":\""
                + LOOKS_SEALED + "\"}')::text where id = '" + trial + "'");
        assertThat(stored(trial, "payment_method,metadata,sepa_sealed_iban")).isEqualTo(LOOKS_SEALED);
        patch(trial, "{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"Sign-up, checked\"}");
        assertThat(stored(trial, "payment_method,metadata,sepa_sealed_iban")).isNull();
        FullContext.sql("delete from s_support.ticket where id = '" + trial + "'");

        String sepa = openTicket("{\"details\":{\"type\":\"sepa\",\"holder_name\":\"Claire Martin\",\"iban\":\"FR7630006000011234567890189\"}}");
        String seal = stored(sepa, "payment_method,metadata,sepa_sealed_iban");
        assertThat(seal).startsWith("enc:v2:");

        patch(sepa, "{\"op\":\"replace\",\"path\":\"/details/payment_method/metadata\",\"value\":{\"sepa_sealed_iban\":\""
                + LOOKS_SEALED + "\"}}");
        assertThat(stored(sepa, "payment_method,metadata,sepa_sealed_iban")).isEqualTo(seal);
        patch(sepa, "{\"op\":\"remove\",\"path\":\"/details/payment_method/metadata\"}");
        assertThat(stored(sepa, "payment_method,metadata,sepa_sealed_iban")).isEqualTo(seal);
        rotationReadsEverything();
    }

    @Test
    @DisplayName("a change of the request reads nothing the API hides, and declares no account; the rest changes")
    void whatAChangeReadsAndDeclares() {
        String ticket = openTicket("{\"details\":{\"type\":\"sepa\",\"holder_name\":\"Claire Martin\",\"iban\":\"FR7630006000011234567890189\"}}");
        String before = stored(ticket, "");
        for (String hidden : List.of("contact/password", "payment_method/metadata/sepa_sealed_iban", "payment_method/metadata/sepa_signed_user_agent")) {
            assertThat(stored(ticket, hidden.replace('/', ','))).as(hidden).isNotBlank();
            for (String operation : List.of("copy", "move")) {
                patchIsRefused(ticket, "{\"op\":\"" + operation + "\",\"from\":\"/details/" + hidden + "\",\"path\":\"/title\"}", "INVALID_PATCH");
            }
        }
        patchIsRefused(ticket, "{\"op\":\"replace\",\"path\":\"/details/payment_method/details/iban\",\"value\":\"DE89370400440532013000\"}",
                "PAYMENT_METHOD_NOT_ACCEPTED");
        assertThat(stored(ticket, "")).as("nothing was written").isEqualTo(before);

        patch(ticket, "{\"op\":\"replace\",\"path\":\"/details/contact/phone\",\"value\":\"+33 1 99 00 41 28\"}");
        assertThat(stored(ticket, "contact,phone")).isEqualTo("+33 1 99 00 41 28");
        assertThat(stored(ticket, "contact,password")).startsWith("enc:v2:");
        assertThat(stored(ticket, "payment_method,metadata,sepa_signed_user_agent")).isNotBlank();
        patch(ticket, "{\"op\":\"replace\",\"path\":\"/details/payment_method/details\",\"value\":{\"type\":\"in_person\"}}");
        assertThat(stored(ticket, "payment_method,details,type")).isEqualTo("in_person");
        patchIsRefused(ticket, "{\"op\":\"replace\",\"path\":\"/details/payment_method/details\",\"value\":{\"type\":\"sepa\","
                + "\"iban\":\"DE89370400440532013000\"}}", "PAYMENT_METHOD_NOT_ACCEPTED");
    }

    /** The creation of the first user, held until the test lets it go. */
    private static final class Held {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        final Sinks.One<Boolean> release = Sinks.one();

        void release() {
            this.release.tryEmitValue(true);
        }
    }

    private Held holdUserCreation() {
        Held held = new Held();
        when(this.accounts.createUser(any(), any())).thenAnswer(call -> {
            User user = call.getArgument(1);
            user.setRemoteUserId("remote-" + this.company);
            held.reached.countDown();
            return held.release.asMono().map(go -> user).doOnCancel(held.cancelled::countDown);
        });
        return held;
    }

    private void leftByAnEarlierAcceptance(String ticketId, String organization) {
        FullContext.sql("update s_support.ticket set accepting_since = now() at time zone 'utc' - interval '16 minutes', organization_id = '"
                + organization + "' where id = '" + ticketId + "'");
    }

    private long welcomeMails() {
        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(this.messages, atLeastOnce()).sendMessage(any(), sent.capture(), any(Optional.class));
        return sent.getAllValues().stream().filter(m -> "template:welcome".equals(m.getBody())).count();
    }

    private void refused(EntityExchangeResult<String> answer, String why) {
        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(409);
        assertThat(answer.getResponseBody()).contains("TICKET_NOT_ACCEPTABLE").contains(why);
    }

    @Test
    @DisplayName("accepted twice: the second is refused, one organization and one mail; the claim is not shown")
    void acceptedTwice() {
        accountsAreCreated();
        String ticket = openTicket();
        assertThat(accept(ticket).getStatus().value()).isEqualTo(201);

        refused(accept(ticket), "it is not open");

        assertThat(organizations()).isEqualTo("1");
        assertThat(welcomeMails()).isEqualTo(1);
        String shown = this.client.get().uri("/api/v1/tickets/" + ticket)
                .header("X-Tenant", FullContext.ADMIN_TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .accept(TICKET)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(shown).contains(this.company).doesNotContain("accepting", "organization_id", "organizationId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"type\":\"reject\"}", "{\"type\":\"accept \"}", "{\"type\":null}", "{\"comment\":\"accept\"}", "{}", ""})
    @DisplayName("any other action than accept, or none, is refused; the request stays as it was")
    void anotherAction(String body) {
        accountsAreCreated();
        String ticket = openTicket();

        EntityExchangeResult<String> answer = post("/api/v1/tickets/" + ticket + "/actions", ACTION, body);

        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(400);
        assertThat(answer.getResponseBody()).contains("TICKET_ACTION_INVALID");
        assertThat(organizations()).isEqualTo("0");
        assertThat(status(ticket)).isEqualToIgnoringCase("open");
        assertThat(accept(ticket).getStatus().value()).isEqualTo(201);
    }

    @Test
    @DisplayName("a ticket that is not a sign-up request cannot be accepted, and says so")
    void notARequest() {
        assertThat(post("/api/v1/tickets", TICKET, "{\"title\":\"" + this.company
                + "\",\"description\":\"A question\",\"details\":{\"type\":\"issue\",\"severity\":\"p1_minimal\"}}").getStatus().value()).isEqualTo(201);

        refused(accept(FullContext.queryString("select id from s_support.ticket where title = '" + this.company + "'")), "it is not a sign-up request");
    }

    @Test
    @DisplayName("two acceptances at the same moment make one organization")
    void twoAtOnce() throws Exception {
        Held held = holdUserCreation();
        String ticket = openTicket();
        CompletableFuture<EntityExchangeResult<String>> first = CompletableFuture.supplyAsync(() -> accept(ticket));
        assertThat(held.reached.await(1, TimeUnit.MINUTES)).isTrue();
        CompletableFuture<EntityExchangeResult<String>> second = CompletableFuture.supplyAsync(() -> accept(ticket));
        try {
            // Held too if it creates an organization of its own: then it does not answer.
            refused(second.get(30, TimeUnit.SECONDS), "an acceptance is under way");
        } finally {
            held.release();
        }

        assertThat(first.get(1, TimeUnit.MINUTES).getStatus().value()).isEqualTo(201);
        assertThat(organizations()).isEqualTo("1");
    }

    @Test
    @DisplayName("of two that read the ticket before either took it, one only takes it")
    void oneClaim() {
        Ticket ticket = new Ticket();
        ticket.setId(openTicket());
        ticket.setTenantId(FullContext.ADMIN_TENANT);
        Instant now = Instant.now();
        Instant abandonedBefore = now.minus(Duration.ofMinutes(15));

        assertThat(this.tickets.claimAcceptance(ticket, null, "first", now, abandonedBefore).block()).isTrue();
        assertThat(this.tickets.claimAcceptance(ticket, null, "second", now, abandonedBefore).block()).isFalse();
    }

    @Test
    @DisplayName("a caller that hangs up does not stop an acceptance that has begun")
    void callerHangsUp() throws Exception {
        Held held = holdUserCreation();
        String ticket = openTicket();
        Disposable call = WebClient.create("http://localhost:" + this.port).post()
                .uri("/api/v1/tickets/" + ticket + "/actions")
                .header("X-Tenant", FullContext.ADMIN_TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .contentType(ACTION).accept(ACTION)
                .bodyValue("{\"type\":\"accept\"}")
                .retrieve().toBodilessEntity().subscribe();
        assertThat(held.reached.await(1, TimeUnit.MINUTES)).isTrue();

        call.dispose();

        assertThat(held.cancelled.await(5, TimeUnit.SECONDS)).as("the creation of the user is not cancelled").isFalse();
        held.release();
        await().atMost(Duration.ofMinutes(1)).untilAsserted(() -> assertThat(status(ticket)).isEqualToIgnoringCase("closed"));
        assertThat(organizations()).isEqualTo("1");
    }

    @Test
    @DisplayName("after an interrupted acceptance, the organization it left is named and never removed")
    void interruptedWithItsOrganization() {
        accountsAreCreated();
        String ticket = openTicket();
        leftByAnEarlierAcceptance(ticket, FullContext.TENANT_A);

        refused(accept(ticket), FullContext.TENANT_A);

        assertThat(organizations()).isEqualTo("0");
        assertThat(count("s_tenant.tenant where id = '" + FullContext.TENANT_A + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("after an interrupted acceptance that left no organization, the ticket is accepted")
    void interruptedWithoutOrganization() {
        accountsAreCreated();
        String ticket = openTicket();
        leftByAnEarlierAcceptance(ticket, UUID.randomUUID().toString());

        assertThat(accept(ticket).getStatus().value()).isEqualTo(201);
        assertThat(organizations()).isEqualTo("1");
    }

    @Test
    @DisplayName("an organization that could not be removed after a failure is named at the next try")
    void removalFails() {
        when(this.accounts.createUser(any(), any())).thenReturn(Mono.error(
                graal.systems.iam.StandardErrorCodes.USER_CREATION_FAILED.wrapAsException("admin")));
        when(this.identity.deleteTenant(any())).thenReturn(Mono.error(new IllegalStateException("unreachable")));
        String ticket = openTicket();
        assertThat(accept(ticket).getResponseBody()).contains("USER_CREATION_FAILED");
        String left = FullContext.queryString("select id from s_tenant.tenant where name = '" + this.company + "'");

        refused(accept(ticket), left);

        assertThat(organizations()).isEqualTo("1");
    }

    @Test
    @DisplayName("a request filed under another organization than the platform's is accepted and closed")
    void filedUnderAnotherOrganization() {
        accountsAreCreated();
        String ticket = openTicket();
        FullContext.sql("update s_support.ticket set tenant_id = '" + FullContext.TENANT_A + "' where id = '" + ticket + "'");

        EntityExchangeResult<String> answer = post(FullContext.TENANT_A, "/api/v1/tickets/" + ticket + "/actions", ACTION,
                "{\"type\":\"accept\"}");

        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(201);
        assertThat(status(ticket)).isEqualToIgnoringCase("closed");
        assertThat(organizations()).isEqualTo("1");
    }
}
