package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.IcebergCatalogAccessAdapter;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import graal.systems.system.adapter.SqlEndpointJournal;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import graal.systems.system.api.Constants;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LakeAccessInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.time.Duration;
import java.time.InstantSource;

/**
 * The SQL endpoint for BI tools (ADR 0139), mounted by {@code WorkloadsModule} with the lake's other doors. Not
 * {@code @Configuration}: only that import loads it.
 */
@Slf4j
public class SqlEndpointConfig {

    @Bean
    public SqlEndpointSettings sqlEndpointSettings(
            @Value("${graal.lake.sql-endpoint.enabled:false}") boolean enabled,
            @Value("${graal.lake.sql-endpoint.host:}") String host,
            @Value("${graal.lake.sql-endpoint.max-running-per-user:10}") int maxRunningPerUser,
            @Value("${graal.lake.sql-endpoint.max-running-per-organization:50}") int maxRunningPerOrganization,
            @Value("${graal.lake.sql-endpoint.max-duration:PT1H}") Duration maxDuration,
            @Value("${graal.lake.sql-endpoint.idle-timeout:PT5M}") Duration idleTimeout,
            @Value("${graal.lake.sql-endpoint.authentication-cache:PT30S}") Duration authenticationCache,
            @Value("${graal.lake.sql-endpoint.failed-attempts-per-minute:30}") int failedAttemptsPerMinute) {
        return new SqlEndpointSettings(enabled, host, maxRunningPerUser, maxRunningPerOrganization, maxDuration, idleTimeout,
                authenticationCache, failedAttemptsPerMinute);
    }

    /** The relay and its sweeper, built together; {@code filter} answers 501 on the host when something is missing. */
    @Bean
    public SqlEndpointParts sqlEndpointParts(SqlEndpointSettings settings,
                                             ObjectProvider<SqlEndpointAuthenticator> authenticator,
                                             ObjectProvider<SqlEndpointJournal> journal,
                                             ObjectProvider<DataWarehouseManagerInputPort> warehouses,
                                             ObjectProvider<DataWarehouseRepositoryAdapter> repository,
                                             ObjectProvider<EngineWriterCredentialsAdapter> credentials,
                                             ObjectProvider<IcebergCatalogAccessAdapter> catalog,
                                             ObjectProvider<RbacService> rbac,
                                             ObjectProvider<LakeAccessInputPort> access,
                                             ObjectProvider<SqlEndpointQueryRepositoryAdapter> queries,
                                             ObjectProvider<NamespaceUtils> namespaces,
                                             ObjectProvider<LeaderElection> leadership,
                                             @Value("${graal.datawarehouse.managed.trino.version:483}") String engineVersion) {
        InstantSource clock = InstantSource.system();
        if (!settings.enabled()) {
            return new SqlEndpointParts(new SqlEndpointFilter(settings, null, null, engineVersion),
                    new SqlEndpointSweeper(settings, null, null, LeaderElection.ALWAYS, clock));
        }
        SqlEndpointAuthenticator who = authenticator.getIfAvailable();
        SqlEndpointJournal actions = journal.getIfAvailable();
        DataWarehouseManagerInputPort manager = warehouses.getIfAvailable();
        DataWarehouseRepositoryAdapter rows = repository.getIfAvailable();
        // The accounts an engine reads the lake with come from the REST catalog: with another one, no engine could answer.
        IcebergCatalogAccessAdapter lake = catalog.getIfAvailable();
        EngineWriterCredentialsAdapter accounts = lake != null && lake.enabled() && lake.rest() ? credentials.getIfAvailable() : null;
        RbacService rights = rbac.getIfAvailable();
        LakeAccessInputPort reads = access.getIfAvailable();
        SqlEndpointQueryRepositoryAdapter running = queries.getIfAvailable();
        if (who == null || actions == null || manager == null || rows == null || accounts == null || rights == null || reads == null
                || running == null) {
            log.error("SQL endpoint: NOT STARTED although graal.lake.sql-endpoint.enabled is true. Missing: {}{}{}. Every "
                            + "request of {} answers 501.",
                    who == null || actions == null ? "the personal tokens that are its passwords (graal.personal-tokens.enabled); " : "",
                    manager == null || rows == null || running == null ? "the data warehouses and their storage; " : "",
                    accounts == null || reads == null ? "the lake served to dedicated engines (graal.iceberg.catalog=rest); " : "",
                    settings.host());
            return new SqlEndpointParts(new SqlEndpointFilter(settings, null, null, engineVersion),
                    new SqlEndpointSweeper(settings, null, null, LeaderElection.ALWAYS, clock));
        }
        SqlEndpointRelay relay = new SqlEndpointRelay(settings, manager, rows, accounts, rights, running, actions,
                new ClusterEngineAddresses(namespaces.getIfAvailable()), new EngineClient(), reads, clock);
        log.info("SQL endpoint: serving {}", settings.host());
        return new SqlEndpointParts(new SqlEndpointFilter(settings, new SqlEndpointGate(who, settings, clock), relay, engineVersion),
                new SqlEndpointSweeper(settings, running, relay, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), clock));
    }

    @Bean
    public SqlEndpointFilter sqlEndpointFilter(SqlEndpointParts parts) {
        return parts.filter();
    }

    @Bean
    public SqlEndpointSweeper sqlEndpointSweeper(SqlEndpointParts parts) {
        return parts.sweeper();
    }

    @Bean
    public RouterFunction<ServerResponse> sqlEndpointRouterFunction(SqlEndpointSettings settings, SqlEndpointParts parts,
                                                                    ObjectProvider<DataWarehouseManagerInputPort> warehouses,
                                                                    ObjectProvider<TenantWebArgumentResolver> tenants) {
        SqlEndpointDescriptionHandler handler = new SqlEndpointDescriptionHandler(settings, parts.filter().serving(),
                warehouses.getIfAvailable(), tenants.getIfAvailable());
        return RouterFunctions.route().GET(Constants.V1 + "/me/sql-endpoint", handler::describe).build();
    }

    public record SqlEndpointParts(SqlEndpointFilter filter, SqlEndpointSweeper sweeper) {
    }
}
