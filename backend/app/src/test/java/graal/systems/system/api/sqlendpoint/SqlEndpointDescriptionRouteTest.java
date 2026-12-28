package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.FeatureDisabledWebExceptionHandler;
import graal.systems.system.DataWarehouse;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webflux.error.DefaultErrorAttributes;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code GET /me/sql-endpoint} as it is really written, and the version the endpoint says it speaks (ADR 0139). */
class SqlEndpointDescriptionRouteTest {

    private static final SqlEndpointSettings SETTINGS = new SqlEndpointSettings(true, "sql.example.org", 10, 50,
            Duration.ofHours(1), Duration.ofMinutes(5), Duration.ofSeconds(30), 30);

    private static WebTestClient client(boolean serving, List<DataWarehouse> usable) {
        return client(serving, usable, Mono.empty());
    }

    private static WebTestClient client(boolean serving, List<DataWarehouse> usable, Mono<DataWarehouse> running) {
        DataWarehouseManagerInputPort warehouses = mock(DataWarehouseManagerInputPort.class);
        when(warehouses.findTenantEngines(any())).thenReturn(Flux.fromIterable(usable));
        when(warehouses.findTenantTrino(any())).thenReturn(running);
        TenantWebArgumentResolver tenants = mock(TenantWebArgumentResolver.class);
        when(tenants.getTenant(any())).thenReturn(Mono.just(graal.systems.system.lake.LakeEngineFixture.tenant("1")));
        SqlEndpointRelay relay = serving ? mock(SqlEndpointRelay.class) : null;
        var parts = new SqlEndpointConfig.SqlEndpointParts(new SqlEndpointFilter(SETTINGS, null, relay, "483"), null);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<DataWarehouseManagerInputPort> port = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(port.getIfAvailable()).thenReturn(warehouses);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<TenantWebArgumentResolver> resolver = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(resolver.getIfAvailable()).thenReturn(tenants);
        var context = new GenericApplicationContext();
        context.refresh();
        var codecs = ServerCodecConfigurer.create();
        var disabled = new FeatureDisabledWebExceptionHandler(new DefaultErrorAttributes(), new WebProperties(), context, codecs);
        return WebTestClient.bindToRouterFunction(new SqlEndpointConfig().sqlEndpointRouterFunction(SETTINGS, parts, port, resolver))
                .handlerStrategies(HandlerStrategies.builder().exceptionHandler(disabled).build())
                .build();
    }

    private static DataWarehouse trino(boolean asks) {
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dwh-1");
        warehouse.setType("managed");
        warehouse.setInfrastructureId("infra-1");
        var options = new graal.systems.system.TrinoOptions();
        options.setHost("dw-1");
        warehouse.setOptions(options);
        warehouse.setEngineDecisions(asks);
        return warehouse;
    }

    @Test
    @DisplayName("on: snake_case names, and restart_required only when the engine must be restarted")
    void on() {
        client(true, List.of(trino(true))).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isOk()
                .expectBody().json("{\"host\":\"sql.example.org\",\"port\":443,\"catalog\":\"iceberg\",\"user_name\":\"graal\"}",
                        org.springframework.test.json.JsonCompareMode.STRICT);
        client(true, List.of(trino(false))).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.restart_required").isEqualTo(true);
    }

    @Test
    @DisplayName("several engines: what is said is about the one that answers the tool, or the oldest when the cluster does not say which")
    void severalEngines() {
        DataWarehouse oldest = trino(false);
        DataWarehouse running = trino(true);
        client(true, List.of(oldest, running), Mono.just(running)).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.restart_required").doesNotExist();
        client(true, List.of(oldest, running), Mono.never()).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.restart_required").isEqualTo(true);
    }

    @Test
    @DisplayName("off: 501 feature_disabled; no data warehouse one may use: 404")
    void offAndNothing() {
        client(false, List.of(trino(true))).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isEqualTo(501)
                .expectBody().jsonPath("$.code").isEqualTo("feature_disabled");
        client(true, List.of()).get().uri("/api/v1/me/sql-endpoint").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("/v1/info says the version of the engine the platform starts, as a client reads it")
    void version() {
        var filter = new SqlEndpointFilter(SETTINGS, mock(SqlEndpointGate.class), null, "499-graal2");
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("https://sql.example.org/v1/info")
                .header("Host", "sql.example.org").build());
        filter.filter(exchange, none -> Mono.empty()).block(Duration.ofSeconds(10));
        assertThat(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(10))).contains("\"version\":\"499\"");
    }
}
