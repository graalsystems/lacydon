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
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.DataConnection;
import graal.systems.system.DataStoreRunAccount;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeConnections;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.LowCodeOptions;
import graal.systems.core.Metadata;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.BucketManagerInputPort;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The IMPLICIT bindings of a low-code DAG (ADR 0120 §4): each managed store connection that a
 * {@code neo4j|milvus|qdrant|opensearch} connector references becomes {@code LOWCODE_CONN_<ID>_*} — names, where each
 * value goes (clear, run Secret, file), write account for a destination, 400 {@code JOB_INVALID} refusal. And the
 * prefix's PARITY with the engine ({@code lowcode/src/etl/dag/codegen.py}, {@code connection_env_prefix}).
 */
class LowCodeDataStoreBindingsTest {

    static final String UUID = "00000000-0000-4000-8000-00000000abcd";
    static final String PREFIX = "LOWCODE_CONN_0000000000004000800000000000ABCD";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PEM = "-----BEGIN CERTIFICATE-----\nZmF1eA==\n-----END CERTIFICATE-----\n";

    private final Tenant tenant = new Tenant();
    private final DataConnectionManagerInputPort connections = Mockito.mock(DataConnectionManagerInputPort.class);
    private final DataStoreManagerInputPort stores = Mockito.mock(DataStoreManagerInputPort.class);
    private final List<DataConnection> projectConnections = new ArrayList<>();

    {
        this.tenant.setId("t");
        when(this.connections.internalFindConnections(any(), eq("project"))).thenAnswer(i -> Flux.fromIterable(this.projectConnections));
    }

    @SuppressWarnings("unchecked")
    private ConnectionBindings resolver() {
        ObjectProvider<DataConnectionManagerInputPort> c = Mockito.mock(ObjectProvider.class);
        when(c.getIfAvailable()).thenReturn(this.connections);
        ObjectProvider<DataWarehouseManagerInputPort> d = Mockito.mock(ObjectProvider.class);
        ObjectProvider<DataStoreManagerInputPort> s = Mockito.mock(ObjectProvider.class);
        when(s.getIfAvailable()).thenReturn(this.stores);
        RbacService rbac = Mockito.mock(RbacService.class);
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        ConnectionBindings bindings = new ConnectionBindings(c, d, new LowCodeSecrets(secrets, rbac, "", null),
                new LowCodeS3Credentials(Mockito.mock(BucketManagerInputPort.class), secrets, rbac, ""), rbac, "");
        bindings.setDataStores(s);
        return bindings;
    }

    private static JsonNode dag(String readType, String readConnection, String writeType, String writeConnection) {
        String json = "{\"tasks\":{"
                + "\"read\":{\"type\":\"read\",\"params\":{\"type\":\"" + readType + "\",\"connector\":{\"type\":\"" + readType
                + "\",\"options\":{\"connection\":\"" + readConnection + "\"}},\"object\":{\"collection\":\"docs\"}}}"
                + (writeType == null ? "" : ",\"write\":{\"type\":\"write\",\"dependency\":[\"read\"],\"params\":{\"type\":\"" + writeType
                + "\",\"connector\":{\"type\":\"" + writeType + "\",\"options\":{\"connection\":\"" + writeConnection + "\"}},\"object\":{\"index\":\"docs\"}}}")
                + "}}";
        return JSON.readTree(json);
    }

    private static Job job(JsonNode definition) {
        LowCodeOptions options = new LowCodeOptions();
        options.setDefinition(definition);
        Job job = new Job();
        job.setId("j");
        job.setProjectId("project");
        job.setIdentityId("identity");
        job.setOptions(options);
        return job;
    }

    private DataConnection managed(String id, String type, String dataStoreId) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setDataStoreId(dataStoreId);
        this.projectConnections.add(c);
        return c;
    }

    private static Map<String, ConnectionBindings.Variable> byName(ConnectionBindings.Resolved resolved) {
        return resolved.variables().stream().collect(Collectors.toMap(ConnectionBindings.Variable::name, v -> v));
    }

    @Test
    @DisplayName("Java/Python parity: the prefix in the connection_env_prefix example (codegen.py) is the same, 45 characters, shaped like a binding prefix")
    void prefixParityWithTheEngine() throws Exception {
        assertThat(LowCodeConnections.prefix(UUID)).isEqualTo(PREFIX).hasSize(45).matches(ConnectionBindingRules.PREFIX_PATTERN);
        assertThat(LowCodeConnections.prefix(UUID.toUpperCase())).isEqualTo(PREFIX);
        assertThat(ConnectionBindingRules.name(PREFIX, "SSLROOTCERT")).isEqualTo(PREFIX + "_SSLROOTCERT");
        assertThatThrownBy(() -> LowCodeConnections.prefix("not-a-uuid")).isInstanceOf(InternalException.class).hasMessageContaining("JOB_INVALID");
        // The example written INTO the engine: if it changes on one side, this test sees it.
        Path codegen = Path.of("../../lowcode/src/etl/dag/codegen.py");
        Assumptions.assumeTrue(Files.isRegularFile(codegen), "lowcode/src/etl/dag/codegen.py missing from this workstation");
        Matcher m = Pattern.compile("`([0-9a-f-]{36})` → `(LOWCODE_CONN_[0-9A-F]{32})`").matcher(Files.readString(codegen, StandardCharsets.UTF_8));
        assertThat(m.find()).as("parity example in the docstring of connection_env_prefix").isTrue();
        assertThat(LowCodeConnections.prefix(m.group(1))).isEqualTo(m.group(2));
    }

    @Test
    @DisplayName("Qdrant read + OpenSearch write: BASE_URL/HOST/PORT/USER in clear (USER empty for a key), PASSWORD in the run Secret, certificate as a file; write account for the destination")
    void readAndWrite() {
        String qdrant = "11111111-2222-4333-8444-555555555555";
        managed(qdrant, "qdrant", "ds-q");
        managed(UUID, "opensearch", "ds-o");
        when(this.stores.internalRunAccount(any(), eq("ds-q"), eq("identity"), eq(false))).thenReturn(Mono.just(
                new DataStoreRunAccount("qdrant", "https://ds-q.ns.svc:6333", "ds-q.ns.svc", 6333, "", "dummyReadKey", PEM)));
        when(this.stores.internalRunAccount(any(), eq("ds-o"), eq("identity"), eq(true))).thenReturn(Mono.just(
                new DataStoreRunAccount("opensearch", "https://ds-o.ns.svc:9200", "ds-o.ns.svc", 9200, "graal_rw", "dummyWriteWord", PEM)));
        ConnectionBindings.Resolved r = resolver().resolveLowCode(this.tenant, job(dag("qdrant", qdrant, "opensearch", UUID)), new JobRun())
                .block(Duration.ofSeconds(5));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        String q = LowCodeConnections.prefix(qdrant);
        assertThat(v.get(q + "_BASE_URL").value()).isEqualTo("https://ds-q.ns.svc:6333");
        assertThat(v.get(q + "_BASE_URL").kind()).isEqualTo(ConnectionBindingRules.Kind.PLAIN);
        assertThat(v.get(q + "_USER").value()).isEmpty();
        assertThat(v.get(q + "_PASSWORD").kind()).isEqualTo(ConnectionBindingRules.Kind.SECRET);
        assertThat(v.get(q + "_SSLROOTCERT").kind()).isEqualTo(ConnectionBindingRules.Kind.FILE);
        assertThat(v.get(PREFIX + "_USER").value()).isEqualTo("graal_rw");
        assertThat(v.get(PREFIX + "_PORT").value()).isEqualTo("9200");
        assertThat(r.hosts()).containsExactlyInAnyOrder("ds-q.ns.svc:6333", "ds-o.ns.svc:9200");
        assertThat(r.secretData()).containsEntry("binding." + PREFIX + "_PASSWORD", "dummyWriteWord")
                .containsEntry("binding." + PREFIX + "_SSLROOTCERT", PEM);
        // Nothing secret in clear text in the template's model.
        assertThat(r.model().toString()).doesNotContain("dummyWriteWord").doesNotContain("dummyReadKey");
        Mockito.verify(this.stores).internalRunAccount(any(), eq("ds-o"), eq("identity"), eq(true));
    }

    @Test
    @DisplayName("400 JOB_INVALID refusal: unknown connection or one from another project, wrong type, connection without a data store, device; denied permission propagated")
    void refusals() {
        JsonNode unknown = dag("neo4j", UUID, null, null);
        assertThatThrownBy(() -> resolver().resolveLowCode(this.tenant, job(unknown), new JobRun()).block())
                .hasMessageContaining("JOB_INVALID").hasMessageContaining("not a data connection of project");
        managed(UUID, "qdrant", "ds-q");
        assertThatThrownBy(() -> resolver().resolveLowCode(this.tenant, job(unknown), new JobRun()).block())
                .hasMessageContaining("JOB_INVALID").hasMessageContaining("it is a qdrant connection");
        this.projectConnections.clear();
        managed(UUID, "neo4j", null);
        assertThatThrownBy(() -> resolver().resolveLowCode(this.tenant, job(unknown), new JobRun()).block())
                .hasMessageContaining("designates no managed data store");
        this.projectConnections.clear();
        managed(UUID, "neo4j", "ds-n");
        when(this.stores.internalRunAccount(any(), eq("ds-n"), anyString(), anyBoolean())).thenReturn(Mono.error(
                graal.systems.system.StandardErrorCodes.JOB_INVALID.wrapAsException("the identity identity of the job needs /datastore/edit")));
        assertThatThrownBy(() -> resolver().resolveLowCode(this.tenant, job(unknown), new JobRun()).block())
                .hasMessageContaining("/datastore/edit");
        JobRun onDevice = new JobRun();
        onDevice.setDeviceId("device-1");
        assertThatThrownBy(() -> resolver().resolveLowCode(this.tenant, job(unknown), onDevice).block()).hasMessageContaining("device");
    }

    @Test
    @DisplayName("the run's FROZEN DAG is authoritative; a DAG without a data store connector binds nothing; neither does a job that is not low-code")
    void frozenDefinition() {
        managed(UUID, "milvus", "ds-m");
        when(this.stores.internalRunAccount(any(), eq("ds-m"), anyString(), anyBoolean())).thenReturn(Mono.just(
                new DataStoreRunAccount("milvus", "https://ds-m.ns.svc:19560", "ds-m.ns.svc", 19560, "graal_ro", "x", PEM)));
        JobRun run = new JobRun();
        Metadata metadata = new Metadata();
        metadata.any().put(LowCodeCredentials.RUN_DEFINITION, dag("milvus", UUID, null, null).toString());
        run.setMetadata(metadata);
        Job current = job(JSON.readTree("{\"tasks\":{}}"));
        assertThat(byName(resolver().resolveLowCode(this.tenant, current, run).block())).containsKey(PREFIX + "_BASE_URL");
        assertThat(resolver().resolveLowCode(this.tenant, current, new JobRun()).block().isEmpty()).isTrue();
        Job bash = new Job();
        bash.setOptions(new graal.systems.system.BashOptions());
        assertThat(resolver().resolveLowCode(this.tenant, bash, new JobRun()).block()).isSameAs(ConnectionBindings.Resolved.NONE);
    }

    @Test
    @DisplayName("a connection that is read AND written gets the write account; two types for the same connection: refused")
    void references() {
        List<LowCodeConnections.Reference> refs = LowCodeConnections.references(dag("qdrant", UUID, "qdrant", UUID));
        assertThat(refs).singleElement().satisfies(r -> assertThat(r.write()).isTrue());
        assertThatThrownBy(() -> LowCodeConnections.references(dag("qdrant", UUID, "opensearch", UUID))).hasMessageContaining("JOB_INVALID");
    }
}
