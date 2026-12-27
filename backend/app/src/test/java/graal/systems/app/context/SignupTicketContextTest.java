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
import ch.qos.logback.core.read.ListAppender;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.notification.Message;
import graal.systems.notification.domain.MessageManager;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.kubernetes.MinioTenantPlatformAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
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
        return this.client.mutate().responseTimeout(Duration.ofMinutes(2)).build()
                .post().uri(uri)
                .header("X-Tenant", FullContext.ADMIN_TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .contentType(type).accept(type)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private String openTicket() {
        EntityExchangeResult<String> created = post("/api/v1/tickets", TICKET, "{\"title\":\"" + this.company
                + "\",\"description\":\"Sign-up\",\"details\":{\"type\":\"subscription\",\"support_plan\":\"basic\","
                + "\"company\":{\"name\":\"" + this.company + "\"},"
                + "\"contact\":{\"first_name\":\"Claire\",\"last_name\":\"Martin\",\"email\":\"claire@graal.test\",\"password\":\"not-a-real-one\",\"phone\":\"" + PHONE + "\"},"
                + "\"payment_method\":{\"details\":{\"type\":\"trial\"}}}}");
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
            doReturn(Mono.error(new IllegalStateException("no relay"))).when(this.messages).sendMessage(any(), any(), any());
            assertThat(accept(ticket).getStatus().value()).isEqualTo(201);
        } finally {
            root.detachAppender(lines);
            graal.setLevel(graalBefore);
            support.setLevel(supportBefore);
        }

        assertThat(lines.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("Create admin user"))
                .anyMatch(line -> line.contains("Can not send the welcome message"))
                .noneMatch(line -> List.of("not-a-real-one", "enc:v", "Martin", "claire@graal.test", PHONE).stream().anyMatch(line::contains));
    }
}
