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
 * Un drapeau <strong>décidé à l'exécution</strong> (chantier natif, ADR 0107, lot 1, 2026-11-04), posé sur une
 * classe interne d'un {@code *Module} À LA PLACE de {@code @ConditionalOnProperty}.
 *
 * <p><strong>Pourquoi.</strong> Une condition sur une propriété est évaluée quand le contexte se construit. Sur
 * la JVM, c'est au démarrage du pod : le chart décide. Mais l'AOT de Spring — préalable à une image GraalVM
 * native — construit le graphe des beans AU BUILD et le grave : une configuration coupée par
 * {@code @ConditionalOnProperty} n'existe plus dans le binaire, et le chart ne peut plus la rallumer (mesuré le
 * 2026-11-03 : {@code EdgeAmqpConfiguration} absente du code généré, ADR 0103). Avec {@code @RuntimeFlag}, la
 * configuration est TOUJOURS importée — le graphe est le même quel que soit le drapeau — et c'est
 * {@code graal.systems.app.disabled.RuntimeFlagGate} qui, au démarrage, neutralise ce qu'elle sert quand le
 * drapeau vaut autre chose que {@code true}.</p>
 *
 * <p><strong>Même sémantique que la condition remplacée</strong> ({@code havingValue = "true",
 * matchIfMissing = true}) : absent = actif ; toute valeur autre que {@code true} (casse ignorée) coupe. Plusieurs
 * propriétés = cascade : TOUTES doivent être actives (ex. {@code system.rest-api} exige aussi
 * {@code system.common-rest-api}). La première nomme le drapeau dans {@code flags/drapeaux.tsv}.</p>
 *
 * <p><strong>Ce que la porte neutralise aujourd'hui</strong> : les routeurs ({@code RouterFunction}, lot 1), les
 * filtres web ({@code WebFilter}), les tables de routage ({@code HandlerMapping}) et les ports exposés sous leur
 * interface (lot 2, 2026-11-05) — le repli du contrat ou {@code DisabledRoutes} répond alors 501
 * {@code feature_disabled}, comme quand la configuration était absente. Un drapeau dont la configuration fournit
 * autre chose (tâche de fond, gestionnaire d'erreurs, écouteur d'événements…) ne doit PAS passer à
 * {@code @RuntimeFlag} avant que la porte sache le neutraliser : {@code RuntimeFlagCoverageTest} le refuse.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface RuntimeFlag {

    /** La propriété du drapeau, puis celles dont il dépend en cascade. */
    String[] value();
}
