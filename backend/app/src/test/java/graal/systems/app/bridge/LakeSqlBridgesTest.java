/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.bridge;

import graal.systems.app.audit.AuditActionWebFilter;
import graal.systems.app.disabled.RuntimeFlagGate;
import graal.systems.core.Tenant;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.IcebergCatalogAccessAdapter;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import graal.systems.system.api.sqlendpoint.SqlEndpointConfig;
import graal.systems.system.api.sqlendpoint.SqlEndpointFilter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LakeAccessInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the SQL endpoint for BI tools needs from the other features (ADR 0139). Turned on without one of them it could
 * accept nobody, or answer no query: it does not start, and its host says so instead of refusing every password.
 */
class LakeSqlBridgesTest {

    private static final String HOST = "sql.example.org";

    private final IcebergCatalogAccessAdapter lake = mock(IcebergCatalogAccessAdapter.class);

    private final ApplicationContextRunner withoutRights = new ApplicationContextRunner()
            // The durations of the settings, as graal-api reads them.
            .withInitializer(context -> context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            // The gate decides at startup, as in a native image: a condition evaluated at build could not see the setting.
            .withUserConfiguration(RuntimeFlagGate.class, LakeSqlBridges.class, SqlEndpointConfig.class)
            .withPropertyValues("graal.lake.sql-endpoint.enabled=true", "graal.lake.sql-endpoint.host=" + HOST)
            .withBean(PersonalTokenInputPort.class, () -> mock(PersonalTokenInputPort.class))
            .withBean(AuditActionWebFilter.class, () -> mock(AuditActionWebFilter.class))
            .withBean(IcebergCatalogAccessAdapter.class, () -> this.lake)
            .withBean(EngineWriterCredentialsAdapter.class, () -> mock(EngineWriterCredentialsAdapter.class))
            .withBean(DataWarehouseManagerInputPort.class, () -> mock(DataWarehouseManagerInputPort.class))
            .withBean(DataWarehouseRepositoryAdapter.class, () -> mock(DataWarehouseRepositoryAdapter.class))
            .withBean(SqlEndpointQueryRepositoryAdapter.class, () -> mock(SqlEndpointQueryRepositoryAdapter.class))
            .withBean(RbacService.class, () -> mock(RbacService.class));

    private final ApplicationContextRunner graal = this.withoutRights
            .withBean(LakeAccessInputPort.class, () -> mock(LakeAccessInputPort.class));

    /** A statement without a password, sent to the host of the endpoint: 401 when somebody is there to ask for one. */
    private static int answer(ApplicationContextRunner platform, String... settings) {
        int[] status = new int[1];
        platform.withPropertyValues(settings).run(context -> {
            assertThat(context).hasNotFailed();
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                    .post("https://" + HOST + "/v1/statement").header(HttpHeaders.HOST, HOST).body("select 1"));
            context.getBean(SqlEndpointFilter.class).filter(exchange, none -> Mono.empty()).block(Duration.ofSeconds(10));
            status[0] = exchange.getResponse().getStatusCode().value();
        });
        return status[0];
    }

    @Test
    @DisplayName("without personal tokens there is no password, without the REST catalog no engine reads the lake: 501")
    void startsOnlyWithWhatItNeeds() {
        String tokens = "graal.personal-tokens.enabled=true";
        when(this.lake.enabled()).thenReturn(true);
        when(this.lake.rest()).thenReturn(true);
        assertThat(answer(this.graal, tokens)).isEqualTo(401);

        assertThat(answer(this.graal)).isEqualTo(501);
        assertThat(answer(this.graal, "graal.personal-tokens.enabled=false")).isEqualTo(501);
        assertThat(answer(this.withoutRights, tokens)).as("nobody to ask who reads which table").isEqualTo(501);

        when(this.lake.rest()).thenReturn(false);
        assertThat(answer(this.graal, tokens)).as("the lake is not on the REST catalog").isEqualTo(501);
        when(this.lake.rest()).thenReturn(true);
        when(this.lake.enabled()).thenReturn(false);
        assertThat(answer(this.graal, tokens)).as("the REST catalog is not reachable").isEqualTo(501);
    }

    @Test
    @DisplayName("the endpoint is told who the token stands for, and until when: a token withdrawn meanwhile closes the door then")
    void passesOnWhoAndUntilWhen() {
        Tenant tenant = new Tenant();
        tenant.setId("t-one");
        Authentication person = new TestingAuthenticationToken("ada", "none");
        Instant until = Instant.parse("2026-03-10T12:00:55Z");
        PersonalTokenInputPort tokens = mock(PersonalTokenInputPort.class);
        when(tokens.authenticate("gp1.t-one.id.secret", "lake:query"))
                .thenReturn(Mono.just(new PersonalTokenInputPort.TokenHolder(tenant, "u-ada", "id", person, until)));

        SqlEndpointAuthenticator endpoint = new LakeSqlBridges().sqlEndpointAuthenticator(only(tokens));

        assertThat(endpoint.authenticate("gp1.t-one.id.secret").block(Duration.ofSeconds(10)))
                .isEqualTo(new SqlEndpointAuthenticator.Caller(tenant, "u-ada", person, until));
    }

    private static ObjectProvider<PersonalTokenInputPort> only(PersonalTokenInputPort tokens) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("tokens", tokens);
        return beans.getBeanProvider(PersonalTokenInputPort.class);
    }
}
