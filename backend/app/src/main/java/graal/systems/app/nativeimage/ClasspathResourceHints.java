package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

import java.util.List;

/**
 * Les ressources du classpath que graal-api lit à l'exécution, déclarées pour l'image native (chantier natif, ADR 0107
 * « Natif »). {@code native-image} n'embarque QUE les ressources déclarées : sans ces motifs, le binaire démarrait et
 * s'arrêtait sur « merged.yaml absent du classpath » (2026-11-06). Sur la JVM, ces indices ne changent rien.
 *
 * <p>Enregistré par {@code META-INF/spring/aot.factories}, pas par {@code @ImportRuntimeHints} : aucune définition de
 * bean n'est ajoutée. Une ressource nouvelle, lue par {@code getResource*}, {@code ClassPathResource} ou {@code classpath:},
 * s'ajoute ici ; {@code ClasspathResourceHintsTest} vérifie que chaque motif désigne au moins une ressource réelle.</p>
 */
public class ClasspathResourceHints implements RuntimeHintsRegistrar {

    /** Motifs au format de {@code ResourceHints#registerPattern}, relatifs à la racine du classpath. */
    static final List<String> PATTERNS = List.of(
            // Le contrat (module protocol) : ContractOperations, ApiDocContract, AgentPolicyWebFilter…
            "merged.yaml",
            "*-v100.yaml",
            // Importé par spring.config.import : Boot ne déclare que application*.
            "graal-defaults.yml",
            // Les dix changelogs et leurs CSV de seed (GraalMigrations).
            "db/**",
            // Gabarits FreeMarker des runs et courriels, scripts inclus tels quels.
            "templates/**",
            // Galerie low-code livrée (EtlTemplateCatalog), guide des assistants, noyau des espaces.
            "lowcode/**",
            "ai/**",
            "kernel/**",
            // Polices des factures PDF, page /docs, listes de domaines du support.
            "fonts/**",
            "api-docs/**",
            "domain-*.json",
            // L'index des drapeaux écrit au build AOT (RuntimeFlagIndex).
            "META-INF/graal/**",
            // Swagger UI servi par /docs (webjar).
            "META-INF/resources/webjars/swagger-ui/**");

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        PATTERNS.forEach(pattern -> hints.resources().registerPattern(pattern));
    }
}
