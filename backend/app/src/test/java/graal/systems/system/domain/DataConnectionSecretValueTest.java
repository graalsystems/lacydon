package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionInspectRequest;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.Project;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The data of the secret of a connection is the base64 of its content: a value that is not is a 400
 * {@code CONNECTION_SECRET} that says what to do, wherever the secret is opened — never a 500.
 */
class DataConnectionSecretValueTest {

    /** As typed in a form that did not encode it: {@code -} is not a base64 character. */
    private static final String TYPED = "S3cret-pass";

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private final DataConnectionRepositoryAdapter repository = mock(DataConnectionRepositoryAdapter.class);
    private final SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
    private final ConnectionProbeAdapter probe = mock(ConnectionProbeAdapter.class);
    private final ConnectionTestRunInputPort inRun = mock(ConnectionTestRunInputPort.class);
    private final DataConnection connection = new DataConnection();
    private DataConnectionManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-1");
        this.project.setId("p-1");
        this.connection.setId("c-1");
        this.connection.setProjectId("p-1");
        this.connection.setType(DataConnection.POSTGRESQL);
        this.connection.setHost("db.example");
        this.connection.setPort(5432);
        this.connection.setSecretId("s-1");
        when(this.repository.findConnectionById(this.tenant, "p-1", "c-1")).thenReturn(Mono.just(this.connection));
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        when(rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(Mono.just(true));
        when(this.probe.supports(any())).thenReturn(true);
        ConnectionTestResult ok = new ConnectionTestResult();
        ok.setOk(true);
        when(this.probe.test(any(), any())).thenReturn(ok);
        when(this.inRun.test(any(), any(), any(), any(), any())).thenReturn(Mono.just(ok));
        this.manager = new DataConnectionManager(this.repository, List.of(this.probe), this.secrets, null, rbac, null);
        this.manager.setConnectionTestRuns(this.inRun);
    }

    private void stored(String data) {
        Secret secret = new Secret();
        secret.setId("s-1");
        secret.setData(data);
        secret.setLabels(this.connection.kerberos()
                ? Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1", LowCodeCredentials.SECRET_HOST_LABEL, this.connection.secretDestination(),
                LowCodeCredentials.SECRET_KEYTAB_LABEL, "true")
                : Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1", LowCodeCredentials.SECRET_HOST_LABEL, this.connection.secretDestination()));
        when(this.secrets.findSecretById(any(), eq("s-1"))).thenReturn(Mono.just(secret));
    }

    private static void saysToEncode(Throwable refusal) {
        assertThat(refusal).isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_SECRET")
                .hasMessageContaining("secret s-1 is not base64")
                .hasMessageContaining("replace its value in the console, which encodes it")
                .hasMessageContaining("or write it in base64 through the API")
                .hasMessageNotContaining(TYPED);
        assertThat(refusal.getCause()).as("the decoder's message quotes the value").isNull();
    }

    @Test
    @DisplayName("test, inspection and opening by a workflow step: 400 CONNECTION_SECRET, and no probe")
    void everyOpeningRefuses() {
        stored(TYPED);
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "c-1", null).block(Duration.ofSeconds(5)))
                .satisfies(DataConnectionSecretValueTest::saysToEncode);
        assertThatThrownBy(() -> this.manager.inspectConnection(this.tenant, this.project, "c-1",
                Mono.just(new ConnectionInspectRequest())).block(Duration.ofSeconds(5)))
                .satisfies(DataConnectionSecretValueTest::saysToEncode);
        assertThatThrownBy(() -> this.manager.openConnection(this.tenant, "p-1", "c-1").block(Duration.ofSeconds(5)))
                .satisfies(DataConnectionSecretValueTest::saysToEncode);
        verify(this.probe, never()).test(any(), any());
    }

    @Test
    @DisplayName("the connection that the platform manages: the same refusal")
    void theManagedConnectionRefusesToo() {
        this.connection.setManaged(true);
        stored(TYPED);
        assertThatThrownBy(() -> this.manager.openConnection(this.tenant, "p-1", "c-1").block(Duration.ofSeconds(5)))
                .satisfies(DataConnectionSecretValueTest::saysToEncode);
    }

    @Test
    @DisplayName("an encoded password is opened as typed, spaces and non-ASCII included")
    void anEncodedValueIsOpened() {
        String typed = " pàss € 🔑 ";
        stored(Base64.getEncoder().encodeToString(typed.getBytes(StandardCharsets.UTF_8)));
        assertThat(this.manager.openConnection(this.tenant, "p-1", "c-1").block(Duration.ofSeconds(5)).secret()).isEqualTo(typed);
    }

    @Test
    @DisplayName("a keytab that is not base64: refused before the test run; an encoded one goes through as stored")
    void theKeytabIsCheckedAndKept() {
        this.connection.setType(DataConnection.HDFS);
        this.connection.setKerberosPrincipal("svc@EXAMPLE.COM");
        stored(TYPED);
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "c-1", null).block(Duration.ofSeconds(5)))
                .satisfies(DataConnectionSecretValueTest::saysToEncode);
        verify(this.inRun, never()).test(any(), any(), any(), any(), any());

        String wrapped = Base64.getMimeEncoder().encodeToString(new byte[100]);
        stored(wrapped);
        this.manager.testConnection(this.tenant, this.project, "c-1", null).block(Duration.ofSeconds(5));
        verify(this.inRun).test(any(), any(), any(), eq(wrapped), any());
    }
}
