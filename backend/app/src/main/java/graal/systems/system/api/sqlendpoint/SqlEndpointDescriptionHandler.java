package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import graal.systems.core.FeatureDisabledException;
import graal.systems.system.DataWarehouseEngines;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * {@code GET /me/sql-endpoint}: what a person types into their BI tool. Only for who may use the organization's SQL
 * engine: the list of warehouses is filtered by that right, whatever state the engine is in.
 */
public class SqlEndpointDescriptionHandler {

    static final MediaType MEDIA = MediaType.parseMediaType("application/vnd.graal.systems.v1.sqlendpoint+json");
    static final String FEATURE = "sql-endpoint";

    private final SqlEndpointSettings settings;
    private final boolean serving;
    private final DataWarehouseManagerInputPort warehouses;
    private final TenantWebArgumentResolver tenants;

    SqlEndpointDescriptionHandler(SqlEndpointSettings settings, boolean serving, DataWarehouseManagerInputPort warehouses,
                                  TenantWebArgumentResolver tenants) {
        this.settings = settings;
        this.serving = serving;
        this.warehouses = warehouses;
        this.tenants = tenants;
    }

    /**
     * @param userName        anything does, the password alone says who connects; given so that a form can be filled
     * @param restartRequired present when the engine was started before it was told to ask graal before each read
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Description(String host, int port, String catalog, @JsonProperty("user_name") String userName,
                              @JsonProperty("restart_required") Boolean restartRequired) {
    }

    Mono<ServerResponse> describe(ServerRequest request) {
        if (!this.serving) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.warehouses.findDataWarehouses(tenant, PageRequest.of(0, 200))
                        .flatMap(page -> Mono.justOrEmpty(DataWarehouseEngines.tenantTrinoCandidates(page.getContent()).stream().findFirst()))
                        .flatMap(engine -> ServerResponse.ok().contentType(MEDIA).bodyValue(new Description(
                                this.settings.hostName(), 443, "iceberg", "graal",
                                engine.isEngineDecisions() ? null : Boolean.TRUE))))
                .switchIfEmpty(ServerResponse.notFound().build());
    }
}
