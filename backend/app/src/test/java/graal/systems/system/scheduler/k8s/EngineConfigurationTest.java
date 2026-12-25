package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What follows the platform when an engine restarts, and what stays as the engine was created (ADR 0133, point 7). */
class EngineConfigurationTest {

    private static final String FILE_ONLY = "access-control.config-files=/etc/trino/access-control.properties\n";
    private static final String BOTH = "access-control.config-files=/etc/trino/access-control.properties,/etc/trino/access-control-opa.properties\n";

    private static Map<String, String> with(Map<String, String> files, String file, String content) {
        Map<String, String> changed = new HashMap<>(files);
        changed.put(file, content);
        return changed;
    }

    private static final Map<String, String> CREATED = Map.of(
            "config-coordinator.properties", "coordinator=true\nweb-ui.enabled=false\n" + BOTH,
            "config-worker.properties", "coordinator=false\n",
            "jvm.config", "-server\n",
            "tpch.properties", "connector.name=tpch\n",
            "access-control.properties", "access-control.name=file\n",
            "access-control-opa.properties", "opa.policy.uri=http://platform/former/allow\n",
            "rules.json", "{\"former\": true}\n",
            "iceberg.properties", "connector.name=iceberg\niceberg.rest-catalog.uri=http://former/polaris\ns3.endpoint=http://former-storage\n");

    @Test
    @DisplayName("the access rules are today's, whole: a former rule leaves, a new one comes")
    void theRulesAreTodays() {
        Map<String, String> today = Map.of(
                "access-control.properties", "access-control.name=file\nsecurity.config-file=/etc/trino/rules.json\n",
                "access-control-opa.properties", "opa.policy.uri=http://platform/today/allow\nopa.log-requests=false\n",
                "rules.json", "{\"today\": true}\n",
                "config-coordinator.properties", "coordinator=true\n" + BOTH);
        assertThat(EngineConfiguration.restarted(CREATED, today)).containsAllEntriesOf(Map.of(
                "access-control.properties", today.get("access-control.properties"),
                "access-control-opa.properties", today.get("access-control-opa.properties"),
                "rules.json", today.get("rules.json")));
    }

    @Test
    @DisplayName("the coordinator is told which rules apply; its other settings stay those of its image")
    void theCoordinatorNamesTheRules() {
        Map<String, String> silent = with(CREATED, "config-coordinator.properties", "coordinator=true\nweb-ui.enabled=false\n");
        Map<String, String> asks = with(CREATED, "config-coordinator.properties", "coordinator=true\nsetting.of.a.newer.engine=1\n" + BOTH);
        Map<String, String> asksNoMore = with(CREATED, "config-coordinator.properties", "coordinator=true\nsetting.of.a.newer.engine=1\n");
        Map<String, String> other = with(CREATED, "config-coordinator.properties", "coordinator=true\n" + FILE_ONLY);

        assertThat(EngineConfiguration.restarted(silent, asks)).containsEntry("config-coordinator.properties",
                "coordinator=true\nweb-ui.enabled=false\n" + BOTH);
        assertThat(EngineConfiguration.restarted(CREATED, asksNoMore)).containsEntry("config-coordinator.properties",
                "coordinator=true\nweb-ui.enabled=false\n");
        assertThat(EngineConfiguration.restarted(CREATED, other)).containsEntry("config-coordinator.properties",
                "coordinator=true\nweb-ui.enabled=false\n" + FILE_ONLY);
    }

    @Test
    @DisplayName("an engine that no longer asks loses the file of the questions")
    void anEngineThatNoLongerAsks() {
        Map<String, String> today = new HashMap<>(CREATED);
        today.remove("access-control-opa.properties");
        assertThat(EngineConfiguration.restarted(CREATED, today)).doesNotContainKey("access-control-opa.properties");
    }

    @Test
    @DisplayName("the catalog of the lake takes today's addresses, key by key: it learns no setting its image may not know, it loses none")
    void theLakeTakesTodaysAddresses() {
        Map<String, String> today = with(CREATED, "iceberg.properties",
                "connector.name=iceberg\niceberg.rest-catalog.uri=http://today/polaris?a=b\nsetting.of.a.newer.engine=1\n");
        assertThat(EngineConfiguration.restarted(CREATED, today)).containsEntry("iceberg.properties",
                "connector.name=iceberg\niceberg.rest-catalog.uri=http://today/polaris?a=b\ns3.endpoint=http://former-storage\n");
    }

    @Test
    @DisplayName("everything else stays as the engine was created; a file only today's pods name is there for them")
    void theRestStaysAsCreated() {
        Map<String, String> today = with(with(with(CREATED, "jvm.config", "-server\n-XX:+Newer\n"), "tpch.properties", "connector.name=other\n"),
                "config-worker.properties", "coordinator=false\nsetting.of.a.newer.engine=1\n");
        assertThat(EngineConfiguration.restarted(CREATED, today)).isEqualTo(CREATED);
        assertThat(EngineConfiguration.restarted(CREATED, with(today, "log.properties", "io.trino=INFO\n")))
                .isEqualTo(with(CREATED, "log.properties", "io.trino=INFO\n"));
    }

    @Test
    @DisplayName("a configuration that is gone is written again, whole")
    void aMissingConfiguration() {
        assertThat(EngineConfiguration.restarted(Map.of(), CREATED)).isEqualTo(CREATED);
    }

    @Test
    @DisplayName("what changed: the files added, removed and rewritten, and nothing when nothing did")
    void whatChanged() {
        Map<String, String> after = with(with(CREATED, "rules.json", "{}\n"), "log.properties", "io.trino=INFO\n");
        after.remove("access-control-opa.properties");
        assertThat(EngineConfiguration.changed(CREATED, after))
                .containsExactly("access-control-opa.properties", "log.properties", "rules.json");
        assertThat(EngineConfiguration.changed(CREATED, new HashMap<>(CREATED))).isEmpty();
    }
}
