package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.modulith.core.ApplicationModuleDetectionStrategy;
import org.springframework.modulith.core.ApplicationModuleInformation;
import org.springframework.modulith.core.JavaPackage;
import org.springframework.modulith.core.NamedInterfaces;

import java.util.Set;
import java.util.stream.Stream;

/**
 * Comment Spring Modulith decoupe {@code graal.systems} — sans une seule annotation dans le code
 * de production.
 *
 * <p>Les modules sont les sous-paquets directs de {@code graal.systems} (la strategie par defaut
 * de Modulith). Ce qui change, c'est ce que chacun EXPOSE :</p>
 * <ul>
 *   <li><strong>la plateforme</strong> ({@link #PLATFORM}) est <em>ouverte</em> : tous ses types
 *       sont publics. C'est le socle partage ({@code core}, {@code rest}, le RBAC…), fait pour etre
 *       utilise par tous les contextes — l'equivalent de {@code @ApplicationModule(type = OPEN)}
 *       que la revue recommandait, sans {@code package-info} dans neuf modules Maven ;</li>
 *   <li><strong>un contexte</strong> n'expose que son API hexagonale : son paquet de base (le
 *       modele), {@code adapter} (ports sortants), {@code port} (ports entrants) et {@code json}.
 *       Son domaine et ses adaptateurs ({@code domain}, {@code api} REST, {@code jdbc}…) sont
 *       internes.</li>
 * </ul>
 *
 * <p>Branchee par {@code spring.modulith.detection-strategy} (propriete systeme posee par
 * {@link ModularityTest}), et donc limitee aux tests.</p>
 */
public class GraalModuleDetectionStrategy implements ApplicationModuleDetectionStrategy {

    /** Le socle partage : ouvert, et ne depend d'aucun contexte. */
    static final Set<String> PLATFORM = Set.of(
            "core", "common", "rest", "security", "jdbc", "k8s", "netty", "network", "vault");

    /** Ce qu'un contexte expose : la forme de ses modules Maven {@code <contexte>/api}. */
    static final Set<String> CONTEXT_API = Set.of("adapter", "port", "json");

    @Override
    public Stream<JavaPackage> getModuleBasePackages(JavaPackage basePackage) {
        return ApplicationModuleDetectionStrategy.directSubPackage().getModuleBasePackages(basePackage);
    }

    @Override
    public NamedInterfaces detectNamedInterfaces(JavaPackage basePackage, ApplicationModuleInformation information) {
        if (PLATFORM.contains(basePackage.getLocalName())) {
            return NamedInterfaces.forOpen(basePackage);
        }
        return NamedInterfaces.builder(basePackage).matching(CONTEXT_API).build();
    }
}
