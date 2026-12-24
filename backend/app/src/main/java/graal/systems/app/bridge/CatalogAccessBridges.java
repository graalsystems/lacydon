package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.meta.port.TableAccessInputPort;
import graal.systems.system.adapter.ReadableTablesAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who reads which table (ADR 0131): the engine ({@code system}) asks the catalog ({@code meta}), under the caller's
 * identity. Apart from {@link CatalogBridges}, which needs the warehouse manager: that manager needs this bridge.
 */
@Configuration(proxyBeanMethods = false)
public class CatalogAccessBridges {

    /** Without the catalog context: nobody reads a table by its own right. */
    @Bean
    public ReadableTablesAdapter systemReadableTablesBridge(ObjectProvider<TableAccessInputPort> catalog) {
        return tenant -> {
            TableAccessInputPort port = catalog.getIfAvailable();
            return port == null ? Mono.just(Set.of()) : port.readableEngineTables(tenant).collect(Collectors.toSet());
        };
    }
}
