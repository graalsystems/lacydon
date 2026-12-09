// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.OpenedConnection;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Opens the project connection of a step (ADR 0102) ; resolved at call time (the port sits in a cycle of beans). */
@Component
public class Connections {

    private final ObjectProvider<DataConnectionManagerInputPort> port;

    public Connections(ObjectProvider<DataConnectionManagerInputPort> port) {
        this.port = port;
    }

    public Mono<OpenedConnection> open(StepCall call, String connectionId) {
        DataConnectionManagerInputPort manager = this.port.getIfAvailable();
        if (manager == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connections"));
        }
        return manager.openConnection(call.tenant(), call.projectId(), connectionId);
    }
}
