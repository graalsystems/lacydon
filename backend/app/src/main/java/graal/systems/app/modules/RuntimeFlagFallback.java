package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Un bean de REMPLACEMENT qui n'existe que si ce drapeau {@link RuntimeFlag} est coupé (chantier natif, ADR 0107,
 * lot 3) : le bouchon 501 écrit à la main d'un port « à protocole » ({@code DisabledModuleAdapters}). Il remplace
 * {@code @ConditionalOnProperty(name = …, havingValue = "false")}, que l'AOT de Spring aurait figé au build ;
 * {@code RuntimeFlagGate} retire sa définition au démarrage quand le drapeau est actif.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RuntimeFlagFallback {

    /** Le nom du drapeau (sa première propriété, celle qui le nomme dans {@code @RuntimeFlag}). */
    String value();
}
