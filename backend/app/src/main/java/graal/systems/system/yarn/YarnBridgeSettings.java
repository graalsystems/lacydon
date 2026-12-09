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
 * Réglages du pont YARN (ADR 0054), lus dans {@code application.yml} ({@code graal.yarn.*}).
 *
 * @param address                   {@code hôte:port} du pont tel que les clients Hadoop le joignent (rendu
 *                                  dans yarn-site.xml et service du jeton)
 * @param historyPort               port de l'historique MapReduce émulé (mapred-site.xml)
 * @param tokenLifetimeSeconds      durée de vie d'un jeton remis par {@code GET /bridges/{id}}
 * @param image                     l'image des runs d'applications YARN (et du pont)
 * @param applicationTimeoutSeconds borne d'un run d'application
 */
public record YarnBridgeSettings(String address, int historyPort, long tokenLifetimeSeconds, String image,
                                 long applicationTimeoutSeconds, String nodesUrl, String schedulerAddress,
                                 int maxContainers, long maxContainerMemoryMb, int maxContainerVcores,
                                 String defaultMode) {

    /**
     * Les réglages du mode réparti (ADR 0054, phase 2) : {@code nodesUrl}, le guichet HTTP des NodeManagers émulés
     * tel que les pods du run le joignent ; {@code schedulerAddress}, l'ordonnanceur émulé (ApplicationMaster) ;
     * les bornes d'un conteneur et de leur nombre par application ; {@code defaultMode}, {@code distributed} (un
     * pod par conteneur) ou {@code local} (rejeu dans un pod), surchargé par la métadonnée {@code mode} du pont.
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
