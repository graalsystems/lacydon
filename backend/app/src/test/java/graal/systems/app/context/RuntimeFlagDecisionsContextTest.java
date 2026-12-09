package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.DisabledModulePorts;
import graal.systems.app.disabled.RuntimeFlagGate;
import graal.systems.app.disabled.RuntimeFlagIndex;
import graal.systems.app.disabled.RuntimeFlags;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Chantier natif (ADR 0107, lots 3 à 6) : {@link RuntimeFlagGate} retire au démarrage les définitions d'un drapeau coupé
 * ou d'une condition fausse. C'est équivalent à l'ancienne condition évaluée au build À UNE CONDITION : qu'aucune autre
 * condition n'ait regardé ces définitions. Une {@code @ConditionalOnBean} ou {@code @ConditionalOnMissingBean} est
 * évaluée à l'analyse, quand la définition est encore là ; la retirer ensuite ne réveille pas l'alternative qu'elle a
 * écartée, ni n'éteint ce qu'elle a allumé. Mesuré deux fois le 2026-11-05 : la {@code DataSource} JDBC de
 * {@code PostgresR2dbcConfiguration} (santé JDBC de Boot allumée, puis vide) et {@code R2dbcConfiguration} (l'auto-
 * configuration R2DBC de Boot écartée, plus de {@code DatabaseClient}). La première reste figée par choix ; la
 * seconde n'est plus sous drapeau (le socle est importé sans condition depuis le lot 6).
 *
 * <p>Ce test lit le rapport d'évaluation des conditions de Boot, qui nomme les beans trouvés par chaque condition sur
 * bean — y compris pour les alternatives écartées, absentes du contexte — et refuse qu'un seul soit décidé au
 * démarrage.</p>
 */
class RuntimeFlagDecisionsContextTest extends FullContextTest {

    private static final Pattern FOUND = Pattern.compile("found beans? ((?:'[^']+'(?:, )?)+)");
    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");

    @Test
    @DisplayName("drapeaux par défaut : la porte ne retire que des conditions fausses ou des bouchons, aucun drapeau")
    void withDefaultFlagsNothingFlaggedIsRemoved() {
        RuntimeFlagGate gate = this.context.getBean(RuntimeFlagGate.class);
        System.out.printf("RuntimeFlagDecisionsContextTest : index %s, retirées %s%n", gate.source(), gate.removed());
        assertThat(gate.removed().values()).allSatisfy(reason -> assertThat(reason).doesNotStartWith("drapeau "));
        assertThat(gate.stubs()).isEmpty();
    }

    @Test
    @DisplayName("aucune définition décidée au démarrage n'a pesé sur une @ConditionalOnBean / @ConditionalOnMissingBean")
    void noRuntimeDecidedDefinitionIsObservedByABeanCondition() {
        RuntimeFlagGate gate = this.context.getBean(RuntimeFlagGate.class);
        DisabledModulePorts probe = new DisabledModulePorts();
        probe.setEnvironment(this.context.getEnvironment());
        probe.setResourceLoader(new DefaultResourceLoader());
        probe.setExcludeFiltersSource(this.context.getBeanFactory());
        RuntimeFlagIndex index = RuntimeFlagIndex.annotations(this.context.getBeanFactory())
                .merge(RuntimeFlagIndex.flags(probe));
        Set<String> decided = new TreeSet<>(index.entries().keySet());
        decided.addAll(gate.removed().keySet());
        assertThat(decided).as("définitions décidées au démarrage").hasSizeGreaterThan(500);

        Map<String, List<String>> observed = new TreeMap<>();
        ConditionEvaluationReport report = ConditionEvaluationReport.get(this.context.getBeanFactory());
        report.getConditionAndOutcomesBySource().forEach((source, outcomes) -> outcomes.forEach(outcome -> {
            String message = outcome.getOutcome().getMessage();
            if (message == null || !message.contains("@ConditionalOn")) {
                return;
            }
            Matcher found = FOUND.matcher(message);
            while (found.find()) {
                Matcher quoted = QUOTED.matcher(found.group(1));
                while (quoted.find()) {
                    String bean = quoted.group(1);
                    // Une définition qui se regarde elle-même (@ConditionalOnMissingBean sur son propre type) : retirée,
                    // elle laisse l'état d'avant (absente), rien d'autre n'en dépendait.
                    if (decided.contains(bean) && !source.contains(bean)) {
                        observed.computeIfAbsent(bean, k -> new ArrayList<>()).add(source + " : " + message);
                    }
                }
            }
        }));
        // Un dependsOn vers une définition décidée au démarrage : l'AOT le grave au build (l'initialisation de base de
        // Boot calcule ainsi un dependsOn « liquibase » des beans R2DBC), et la retirer casse le démarrage.
        for (String name : this.context.getBeanFactory().getBeanDefinitionNames()) {
            String[] dependsOn = this.context.getBeanFactory().getBeanDefinition(name).getDependsOn();
            for (String dependency : dependsOn == null ? new String[0] : dependsOn) {
                if (decided.contains(dependency)) {
                    observed.computeIfAbsent(dependency, k -> new ArrayList<>()).add(name + " : dependsOn");
                }
            }
        }
        observed.forEach((bean, sources) -> System.out.printf("RuntimeFlagDecisionsContextTest : %s observé par %s%n", bean, sources));
        assertThat(observed.keySet()).as("définitions décidées au démarrage qu'une condition sur bean a regardées").isEmpty();
        assertThat(RuntimeFlags.flags()).isNotEmpty();
    }
}
