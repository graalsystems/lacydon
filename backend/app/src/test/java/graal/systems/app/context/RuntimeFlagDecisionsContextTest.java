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
 * Native workstream (ADR 0107, lots 3 to 6): {@link RuntimeFlagGate} removes at startup the definitions of a
 * disabled flag or of a false condition. This is equivalent to the old condition evaluated at build time ON
 * ONE CONDITION: that no other condition has looked at these definitions. A {@code @ConditionalOnBean} or
 * {@code @ConditionalOnMissingBean} is evaluated at analysis time, when the definition is still there;
 * removing it afterwards neither wakes up the alternative it ruled out, nor turns off what it switched on.
 * Measured twice on 2026-11-05: the JDBC {@code DataSource} of {@code PostgresR2dbcConfiguration} (Boot's JDBC
 * health switched on, then empty) and {@code R2dbcConfiguration} (Boot's R2DBC auto-configuration ruled out,
 * no more {@code DatabaseClient}). The first remains frozen by choice; the second is no longer behind a flag
 * (the foundation has been imported unconditionally since lot 6).
 *
 * <p>This test reads Boot's condition evaluation report, which names the beans found by each bean
 * condition — including for the ruled out alternatives, absent from the context — and refuses that a single
 * one be decided at startup.</p>
 */
class RuntimeFlagDecisionsContextTest extends FullContextTest {

    private static final Pattern FOUND = Pattern.compile("found beans? ((?:'[^']+'(?:, )?)+)");
    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");

    @Test
    @DisplayName("default flags: the gate only removes false conditions or stubs, no flag")
    void withDefaultFlagsNothingFlaggedIsRemoved() {
        RuntimeFlagGate gate = this.context.getBean(RuntimeFlagGate.class);
        System.out.printf("RuntimeFlagDecisionsContextTest: index %s, removed %s%n", gate.source(), gate.removed());
        assertThat(gate.removed().values()).allSatisfy(reason -> assertThat(reason).doesNotStartWith("flag "));
        assertThat(gate.stubs()).isEmpty();
    }

    @Test
    @DisplayName("no definition decided at startup weighed on a @ConditionalOnBean / @ConditionalOnMissingBean")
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
        assertThat(decided).as("definitions decided at startup").hasSizeGreaterThan(500);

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
                    // A definition that looks at itself (@ConditionalOnMissingBean on its own type): removed,
                    // it leaves the previous state (absent), nothing else depended on it.
                    if (decided.contains(bean) && !source.contains(bean)) {
                        observed.computeIfAbsent(bean, k -> new ArrayList<>()).add(source + ": " + message);
                    }
                }
            }
        }));
        // A dependsOn towards a definition decided at startup: AOT bakes it in at build time (Boot's database
        // initialization thus computes a "liquibase" dependsOn of the R2DBC beans), and removing it breaks startup.
        for (String name : this.context.getBeanFactory().getBeanDefinitionNames()) {
            String[] dependsOn = this.context.getBeanFactory().getBeanDefinition(name).getDependsOn();
            for (String dependency : dependsOn == null ? new String[0] : dependsOn) {
                if (decided.contains(dependency)) {
                    observed.computeIfAbsent(dependency, k -> new ArrayList<>()).add(name + ": dependsOn");
                }
            }
        }
        observed.forEach((bean, sources) -> System.out.printf("RuntimeFlagDecisionsContextTest: %s observed by %s%n", bean, sources));
        assertThat(observed.keySet()).as("definitions decided at startup that a bean condition looked at").isEmpty();
        assertThat(RuntimeFlags.flags()).isNotEmpty();
    }
}
