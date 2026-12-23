package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Settings of the YARN bridge (ADR 0054), read from {@code application.yml} ({@code graal.yarn.*}).
 *
 * @param address                   the bridge's {@code host:port} as Hadoop clients reach it (rendered
 *                                  in yarn-site.xml and the token's service)
 * @param historyPort               port of the emulated MapReduce history server (mapred-site.xml)
 * @param tokenLifetimeSeconds      lifetime of a token handed out by {@code GET /bridges/{id}}
 * @param image                     the image of the runs of YARN applications (and of the bridge)
 * @param applicationTimeoutSeconds bound of an application run
 */
public record YarnBridgeSettings(String address, int historyPort, long tokenLifetimeSeconds, String image,
                                 long applicationTimeoutSeconds, String nodesUrl, String schedulerAddress,
                                 int maxContainers, long maxContainerMemoryMb, int maxContainerVcores,
                                 String defaultMode) {

    /**
     * The settings of distributed mode (ADR 0054, phase 2): {@code nodesUrl}, the HTTP endpoint of the emulated
     * NodeManagers as the run's pods reach it; {@code schedulerAddress}, the emulated scheduler (ApplicationMaster);
     * the bounds of a container and of their number per application; {@code defaultMode}, {@code distributed} (one
     * pod per container) or {@code local} (replay in one pod), overridden by the bridge's {@code mode} metadata.
     */
    public YarnBridgeSettings(String address, int historyPort, long tokenLifetimeSeconds, String image,
                              long applicationTimeoutSeconds) {
        this(address, historyPort, tokenLifetimeSeconds, image, applicationTimeoutSeconds,
                "http://graal-yarn-bridge:8031", "graal-yarn-bridge:8030", 8, 4096, 2, "distributed");
    }

    public String host() {
        int i = this.address.lastIndexOf(':');
        return i > 0 ? this.address.substring(0, i) : this.address;
    }

    public String historyAddress() {
        return host() + ":" + this.historyPort;
    }
}
