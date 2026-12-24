package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot L07: a destination WITHOUT a secret is only opened if a connection of the project declares it. */
class LowCodeDeclaredDestinationsTest {

    private static final String DAG = "{\"id\":\"d\",\"tasks\":[{\"id\":\"f\",\"type\":\"read\",\"params\":{\"type\":\"file\","
            + "\"connector\":{\"type\":\"hdfs\",\"options\":{\"namenode\":\"nn.example.com\"}},\"object\":{\"type\":\"csv\",\"path\":\"/data/x\"}}}]}";

    private static LowCodeSecrets secrets(DataConnection... declared) {
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        Mockito.when(port.internalFindConnections(Mockito.any(), Mockito.eq("p"))).thenReturn(Flux.just(declared));
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("connections", port));
        return new LowCodeSecrets(Mockito.mock(SecretManagerInputPort.class), Mockito.mock(RbacService.class), "",
                beans.getBeanProvider(DataConnectionManagerInputPort.class));
    }

    private static Job job() {
        Job job = new Job();
        job.setId("j");
        job.setProjectId("p");
        LowCodeOptions options = new LowCodeOptions();
        options.setMode("pandas");
        options.setDefinition(JsonMapper.builder().build().readTree(DAG));
        job.setOptions(options);
        return job;
    }

    private static DataConnection hdfs(String host) {
        DataConnection c = new DataConnection();
        c.setType(DataConnection.HDFS);
        c.setHost(host);
        return c;
    }

    @Test
    @DisplayName("namenode declared by an HDFS connection of the project: WebHDFS (9870), RPC (8020) and the datanode on the same host (9864, 9866) opened, no secret")
    void declaredHostsAreOpened() {
        LowCodeSecrets.Resolved r = secrets(hdfs("nn.example.com")).resolve(new Tenant(), job(), new JobRun()).block();
        assertThat(r).isNotNull();
        assertThat(r.env()).isEmpty();
        assertThat(r.hosts()).containsExactly("nn.example.com:9870", "nn.example.com:8020", "nn.example.com:9864", "nn.example.com:9866");
    }

    @Test
    @DisplayName("not declared: the run is refused, naming the destination (LOWCODE_SECRET), nothing is opened")
    void undeclaredHostsAreRefused() {
        assertThatThrownBy(() -> secrets(hdfs("other.example.com")).resolve(new Tenant(), job(), new JobRun()).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("nn.example.com:9870")
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("LOWCODE_SECRET"));
    }
}
