package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Layer;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.TableMaintenanceAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.port.TableMaintenanceAccessInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Permissions of table maintenance (ADR 0135): {@code /catalog/read} to see it, {@code /catalog/edit} to merge
 * files, {@code /catalog/delete} for what destroys history or files. Checked BEFORE the request is validated.
 */
@Service
public class TableMaintenanceAccess implements TableMaintenanceAccessInputPort {

    private final ObjectProvider<TechnicalCatalogAdapter> technical;
    private final ObjectProvider<TableMaintenanceAdapter> maintenance;
    private final RbacService rbacService;

    public TableMaintenanceAccess(ObjectProvider<TechnicalCatalogAdapter> technical,
                                  ObjectProvider<TableMaintenanceAdapter> maintenance, RbacService rbacService) {
        this.technical = technical;
        this.maintenance = maintenance;
        this.rbacService = rbacService;
    }

    @Override
    public Mono<TableMaintenance> request(Tenant tenant, Layer layer, Database database, Table table, TableMaintenance.Request request) {
        return allowed(tenant, layer, database, table, permissions(request.operations()),
                Mono.defer(() -> engineTable(tenant, table).flatMap(name -> requester()
                        .flatMap(by -> adapter().enqueue(tenant, name, request, by)))));
    }

    @Override
    public Flux<TableMaintenance> latest(Tenant tenant, Layer layer, Database database, Table table, int limit) {
        return allowed(tenant, layer, database, table, Set.of(CommonActions.CATALOG_READ),
                Mono.defer(() -> engineTable(tenant, table)
                        .flatMap(name -> adapter().latest(tenant, name, limit).collectList())))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<TableMaintenance> cancel(Tenant tenant, Layer layer, Database database, Table table, String id) {
        // What it takes to cancel is what it took to ask: known only from the row, read under the read right.
        return allowed(tenant, layer, database, table, Set.of(CommonActions.CATALOG_READ),
                Mono.defer(() -> engineTable(tenant, table).flatMap(name -> adapter().find(tenant, name, id)
                        .switchIfEmpty(Mono.error(() -> new NothingWrittenException(
                                StandardErrorCodes.TABLE_MAINTENANCE_NOT_FOUND.getError())))
                        .flatMap(found -> allowed(tenant, layer, database, table,
                                permissions(found.operations().stream().map(TableMaintenance.Operation::value).toList()),
                                Mono.defer(() -> adapter().cancel(tenant, name, id)))))));
    }

    /** Edit to merge, delete for anything destructive; an empty or unknown list asks for edit, then fails validation. */
    static Set<String> permissions(List<String> operations) {
        Set<String> permissions = new LinkedHashSet<>();
        for (String name : operations == null ? List.<String>of() : operations) {
            TableMaintenance.Operation operation = TableMaintenance.Operation.of(name);
            if (operation != null) {
                permissions.add(operation.destructive() ? CommonActions.CATALOG_DELETE : CommonActions.CATALOG_EDIT);
            }
        }
        if (permissions.isEmpty()) {
            permissions.add(CommonActions.CATALOG_EDIT);
        }
        return permissions;
    }

    /** Each permission, held on the table, its database, its layer or the tenant (ADR 0131). */
    private <T> Mono<T> allowed(Tenant tenant, Layer layer, Database database, Table table, Set<String> permissions, Mono<T> work) {
        Mono<T> guarded = work;
        for (String permission : permissions) {
            Mono<T> next = guarded;
            guarded = this.rbacService.grantedResources(tenant, CommonActions.CATALOG, permission)
                    .flatMap(granted -> granted.covers(layer.getId(), database.getId(), table.getId()) ? next
                            // Known to be refused: this builds the usual 403, which names the layer only.
                            : this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Mono.empty()));
        }
        return guarded;
    }

    /** The engine name of the table, which must be one of the tenant's own lake. */
    private Mono<String> engineTable(Tenant tenant, Table table) {
        TableEngine engine = table.getEngine();
        if (engine == null) {
            return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
        }
        TechnicalCatalogAdapter catalog = this.technical.getIfAvailable(() -> TechnicalCatalogAdapter.NONE);
        if (!catalog.enabled()) {
            return Mono.error(new FeatureDisabledException("iceberg.maintenance"));
        }
        // like the sub-resources of a table: never a reference outside the tenant's namespace of the platform's lake
        if (!Objects.equals(engine.namespace(), catalog.namespace(tenant)) || !Objects.equals(engine.catalog(), catalog.engineCatalog())) {
            return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
        }
        return Mono.just(engine.name());
    }

    private TableMaintenanceAdapter adapter() {
        TableMaintenanceAdapter adapter = this.maintenance.getIfAvailable();
        if (adapter == null) {
            throw new FeatureDisabledException("iceberg.maintenance");
        }
        return adapter;
    }

    /** Who asked, as the history shows it: the account name, else the client of the token. */
    private static Mono<String> requester() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .map(TableMaintenanceAccess::nameOf)
                .defaultIfEmpty("");
    }

    private static String nameOf(Authentication authentication) {
        if (authentication instanceof InternalAuthentication internal && internal.getUser() != null
                && internal.getUser().getUsername() != null) {
            return internal.getUser().getUsername();
        }
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            String name = jwt.getClaimAsString("preferred_username");
            return name != null ? name : Objects.toString(jwt.getClaimAsString("azp"), "");
        }
        return Objects.toString(authentication.getName(), "");
    }
}
