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
 * Une condition sur une propriété <strong>décidée au démarrage</strong> (chantier natif, ADR 0107, lot 5), à la place
 * de {@code @ConditionalOnProperty} hors des {@code *Module} : le bean (ou la configuration, et tout ce qu'elle
 * déclare) reste dans le graphe que l'AOT de Spring grave au build, et {@code graal.systems.app.disabled.RuntimeFlagGate}
 * retire sa définition au démarrage si la condition est fausse — avant toute instanciation, avec le même résultat que
 * l'ancienne condition.
 *
 * <p>Même règle que {@code @ConditionalOnProperty(name, havingValue, matchIfMissing)} (comparaison sans casse). Avec
 * {@link #nonBlank()}, la condition est « propriété présente, non vide, et pas la sentinelle {@code <no value>}
 * d'Infisical » — ce qu'aucune condition sur propriété de Spring ne sait dire (une variable d'environnement PRÉSENTE
 * et vide gagne sur le défaut).</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RuntimeCondition {

    /** La propriété lue. */
    String name();

    /** La valeur attendue (sans casse). Ignorée avec {@link #nonBlank()}. */
    String havingValue() default "true";

    /** Vrai si la propriété est absente. */
    boolean matchIfMissing() default false;

    /** La condition est « présente et non vide », quelle que soit la valeur. */
    boolean nonBlank() default false;
}
