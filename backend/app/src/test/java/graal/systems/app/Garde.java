package graal.systems.app;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Tag;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Une <strong>garde</strong> d'architecture ou de contrat (chantier C7 de la revue du 2026-09-27) :
 * elle remplace une frontiere que la fusion des poms (C8) va retirer, ou tient une promesse du
 * contrat. Elle est BLOQUANTE : l'execution surefire {@code gardes} de {@code app/pom.xml} la lance
 * avec {@code testFailureIgnore=false} ecrit en dur, alors que le reste de la suite tolere encore
 * ses rouges (C9). L'execution par defaut l'exclut, pour qu'elle ne tourne qu'une fois.
 *
 * <p>{@link Inherited} : les classes qui heritent d'une garde (les tests du contexte complet) en
 * sont aussi.</p>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@Tag(Garde.TAG)
public @interface Garde {

    /** Le tag JUnit que {@code app/pom.xml} filtre ({@code groups} / {@code excludedGroups}). */
    String TAG = "garde";
}
