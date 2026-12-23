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
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** A kerberized hdfs connection referenced by a job (ADR 0105, lot H1): the keytab in the run's Secret, never in the pod. */
class KerberosConnectionsTest {

    @SuppressWarnings("unchecked")
    private static KerberosConnections connections(LowCodeSecrets secrets, DataConnection... all) {
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project-id"))).thenReturn(Flux.just(all));
        ObjectProvider<DataConnectionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        return new KerberosConnections(provider, secrets);
    }

    private static DataConnection hdfs(String id, String principal) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("nn.example.com");
        c.setSecretId("keytab-" + id);
        c.setKerberosPrincipal(principal);
        c.setKerberosKdcs(principal == null ? null : List.of("kdc.example.com"));
        return c;
    }

    private static Job job(String... connections) {
        Job job = TemplateModels.job(TemplateModels.options("python"));
        job.getOptions().setConnections(List.of(connections));
        return job;
    }

    @Test
    @DisplayName("a cited kerberized connection: principal, realm krb5.conf, base64 keytab (never in toString)")
    void resolvesTheKeytab() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        Optional<KerberosConnections.Resolved> r = connections(secrets, hdfs("dl", "graal-svc@EXAMPLE.COM"), hdfs("other", null))
                .resolve(new Tenant(), job("dl", "other"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));

        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("graal-svc@EXAMPLE.COM");
            assertThat(v.keytab()).isEqualTo("S0VZVEFC");
            assertThat(v.krb5Conf()).contains("default_realm = EXAMPLE.COM", "kdc = kdc.example.com", "udp_preference_limit = 1");
            assertThat(v.toString()).doesNotContain("S0VZVEFC");
            // Lot K1, second part: the referenced namenode and its principal (default nn/_HOST@REALM) go to the templates.
            assertThat(v.model()).containsOnlyKeys("principal", "krb5Conf", "namenodes", "namenodePrincipal")
                    .containsEntry("namenodes", List.of("hdfs://nn.example.com:8020"))
                    .containsEntry("namenodePrincipal", "nn/_HOST@EXAMPLE.COM");
        });
    }

    @Test
    @DisplayName("K1: namenodes of the kerberized hdfs connections only (RPC port, default 8020), hosts checked, no duplicates")
    void namenodesOfTheCitedKerberizedHdfs() {
        DataConnection a = hdfs("a", "svc@EXAMPLE.COM");
        a.setRpcPort(9000);
        DataConnection b = hdfs("b", "svc@EXAMPLE.COM");
        b.setHost("NN2.Example.com:9870");
        DataConnection dup = hdfs("dup", "svc@EXAMPLE.COM");
        dup.setHost("nn2.example.com");
        DataConnection simple = hdfs("simple", null);
        simple.setHost("simple.example.com");
        DataConnection hostile = hdfs("hostile", "svc@EXAMPLE.COM");
        hostile.setHost("nn.example.com;rm -rf /");
        DataConnection hms = hdfs("hms", "svc@EXAMPLE.COM");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.example.com");
        assertThat(KerberosConnections.namenodes(List.of(a, b, dup, simple, hostile, hms)))
                .containsExactly("hdfs://nn.example.com:9000", "hdfs://nn2.example.com:8020");
        assertThat(KerberosConnections.namenodes(List.of(hms))).isEmpty();
    }

    @Test
    @DisplayName("K1: an unreadable namenode principal is not rendered into the scripts (neither sed nor XML)")
    void anUnreadableNamenodePrincipalIsNotRendered() {
        DataConnection c = hdfs("dl", "svc@EXAMPLE.COM");
        c.setKerberosServicePrincipal("nn/x@EXAMPLE.COM#</value>");
        KerberosConnections.Resolved r = new KerberosConnections.Resolved("svc@EXAMPLE.COM", "conf", "kt").withHdfs(List.of(c));
        assertThat(r.namenodePrincipal()).isNull();
        assertThat(r.model()).doesNotContainKey("namenodePrincipal");
        c.setKerberosServicePrincipal("nn/nn.example.com@EXAMPLE.COM");
        assertThat(new KerberosConnections.Resolved("svc@EXAMPLE.COM", "conf", "kt").withHdfs(List.of(c)).namenodePrincipal())
                .isEqualTo("nn/nn.example.com@EXAMPLE.COM");
    }

    @Test
    @DisplayName("K1: an engine without a usable kerberized Hadoop client is refused with an explicit 400, before any effect")
    void enginesWithoutAUsableKerberizedHadoopClientAreRefused() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), any(), any())).thenReturn(Mono.just("S0VZVEFC"));
        KerberosConnections connections = connections(secrets, hdfs("dl", "graal-svc@EXAMPLE.COM"));
        java.util.function.Function<String, Job> jobOf = type -> {
            Job j = TemplateModels.job(TemplateModels.options(type));
            j.getOptions().setConnections(List.of("dl"));
            return j;
        };
        assertThatThrownBy(() -> connections.resolve(new Tenant(), jobOf.apply("beam-python"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("Beam Python");
        Job jar = jobOf.apply("spring-batch");
        ((graal.systems.system.JvmOptions) jar.getOptions()).setMainClassName(null);
        assertThatThrownBy(() -> connections.resolve(new Tenant(), jar, TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("main_class_name");
        // `hadoop jar` reads the manifest's Main-Class and puts HADOOP_CONF_DIR on its classpath: accepted without a class.
        Job hadoop = jobOf.apply("apachemapreduce");
        ((graal.systems.system.JvmOptions) hadoop.getOptions()).setMainClassName(null);
        for (Job accepted : List.of(hadoop, jobOf.apply("spring-batch"), jobOf.apply("beam"), jobOf.apply("spark"),
                jobOf.apply("flink"), jobOf.apply("hive"), jobOf.apply("python"))) {
            assertThat(connections.resolve(new Tenant(), accepted, TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                    .as(accepted.getOptions().getClass().getSimpleName()).isPresent();
        }
        // A ticket for Kafka only (no kerberized HDFS): Beam Python is not refused.
        DataConnection kafka = hdfs("k", "graal-svc@EXAMPLE.COM");
        kafka.setType(DataConnection.KAFKA);
        kafka.setHost("broker.example.com:9092");
        Job beamKafka = TemplateModels.job(TemplateModels.options("beam-python"));
        beamKafka.getOptions().setConnections(List.of("k"));
        assertThat(connections(secrets, kafka).resolve(new Tenant(), beamKafka, TemplateModels.jobRun()).block(Duration.ofSeconds(5))).isPresent();
    }

    @Test
    @DisplayName("no kerberized connection cited: nothing; the secret is not even read")
    void nothingWithoutKerberos() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        assertThat(connections(secrets, hdfs("simple", null)).resolve(new Tenant(), job("simple"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5))).isEmpty();
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("two Kerberos identities (principal, keytab or KDC), a continuous job, a run on a device: 400, the keytab is not read")
    void refusals() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"), hdfs("b", "two@EXAMPLE.COM"))
                .resolve(new Tenant(), job("a", "b"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("a single Kerberos identity");
        Job continuous = job("a");
        continuous.setContinuous(true);
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"))
                .resolve(new Tenant(), continuous, TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("continuous job");
        DataConnection otherKeytab = hdfs("b", "un@EXAMPLE.COM");
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"), otherKeytab)
                .resolve(new Tenant(), job("a", "b"), TemplateModels.jobRun()).block())
                .as("same principal, other keytab: refused").isInstanceOf(InternalException.class)
                .hasMessageContaining("a single Kerberos identity");
        JobRun onDevice = TemplateModels.jobRun();
        onDevice.setDeviceId("device-1");
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"))
                .resolve(new Tenant(), job("a"), onDevice).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("device");
        Mockito.verifyNoInteractions(secrets);
    }

    // --- lot KG1: the tenant's managed KDC -------------------------------------------------------------------------------

    private static final String KDC = "kdc-abc.tenant-acme.svc.cluster.local:88";

    /** A kerberos_managed connection as a run reads it ({@code internalFindConnections} has identified it). */
    private static DataConnection managed(String id, boolean identified) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("nn.acme.svc.cluster.local");
        c.setKerberosManaged(true);
        if (identified) {
            c.setKerberosPrincipal("run/project-id@ACME.GRAAL");
            c.setKerberosKdcs(List.of(KDC));
        }
        return c;
    }

    @SuppressWarnings("unchecked")
    private static KerberosConnections withKdc(KerberosConnections connections, graal.systems.system.port.ManagedKdcManagerInputPort kdcs) {
        ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(kdcs);
        connections.setManagedKdcs(provider);
        return connections;
    }

    @Test
    @DisplayName("kerberos_managed: run/<project> identity of the managed KDC, AES-only krb5.conf, graal keytab, egress to the KDC pods on 8888")
    void managedKdcIdentity() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        when(kdcs.runIdentity(any(), eq("project-id"))).thenReturn(Mono.just(
                new graal.systems.system.port.ManagedKdcManagerInputPort.RunIdentity("run/project-id@ACME.GRAAL", "ACME.GRAAL", KDC, "S0VZVEFC")));
        Optional<KerberosConnections.Resolved> r = withKdc(connections(secrets, managed("m", true), managed("m2", true)), kdcs)
                .resolve(new Tenant(), job("m", "m2"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("run/project-id@ACME.GRAAL");
            assertThat(v.keytab()).isEqualTo("S0VZVEFC");
            assertThat(v.krb5Conf()).contains("default_realm = ACME.GRAAL", "kdc = " + KDC, "udp_preference_limit = 1",
                    "permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96",
                    "default_tkt_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96",
                    "default_tgs_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96");
            assertThat(v.egress()).containsEntry("namespace", "tenant-acme").containsEntry("ports", List.of(8888))
                    .containsEntry("podLabels", java.util.Map.of("app", "kdc-abc"));
            // Lot K1, second part: the managed KDC also gives the templates the namenode and its principal (nn/_HOST@REALM).
            assertThat(v.model()).containsOnlyKeys("principal", "krb5Conf", "namenodes", "namenodePrincipal")
                    .containsEntry("namenodes", List.of("hdfs://nn.acme.svc.cluster.local:8020"))
                    .containsEntry("namenodePrincipal", "nn/_HOST@ACME.GRAAL");
            assertThat(v.toString()).doesNotContain("S0VZVEFC");
        });
        Mockito.verify(kdcs).runIdentity(any(), eq("project-id"));
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K1: the krb5.conf of a VAULT keytab is AES only too, TCP only, without DNS; [domain_realm] of the declared hosts")
    void vaultKeytabKrb5ConfIsAesOnlyWithDomainRealm() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection hdfs = hdfs("dl", "graal-svc@EXAMPLE.COM");
        hdfs.setDatanodes(List.of("DN-1.example.com", "dn-2.example.com:9866"));
        DataConnection hms = hdfs("hms", "graal-svc@EXAMPLE.COM");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.example.com");
        hms.setSecretId("keytab-dl");
        DataConnection other = hdfs("other-realm", "graal-svc@EXAMPLE.COM");
        other.setHost("nn.cdp.example.com");
        other.setSecretId("keytab-dl");
        other.setKerberosServicePrincipal("nn/_HOST@CDP.EXAMPLE.COM");
        Optional<KerberosConnections.Resolved> r = connections(secrets, hdfs, hms, other)
                .resolve(new Tenant(), job("dl", "hms", "other-realm"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> assertThat(v.krb5Conf()).isEqualTo("""
                [libdefaults]
                  default_realm = EXAMPLE.COM
                  udp_preference_limit = 1
                  dns_lookup_kdc = false
                  dns_lookup_realm = false
                  rdns = false
                  forwardable = false
                  kdc_timesync = 0
                  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96
                  default_tkt_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96
                  default_tgs_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96
                [realms]
                  EXAMPLE.COM = {
                    kdc = kdc.example.com
                  }
                [domain_realm]
                  nn.example.com = EXAMPLE.COM
                  dn-1.example.com = EXAMPLE.COM
                  dn-2.example.com = EXAMPLE.COM
                  hms.example.com = EXAMPLE.COM
                """));
        // No RC4, no DES, no UDP, no DNS: whoever the caller is.
        assertThat(KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com")))
                .doesNotContain("rc4", "arcfour", "des-", "[domain_realm]", "[capaths]", "ticket_lifetime")
                .contains("permitted_enctypes = " + Krb5Conf.AES)
                // K0 test bench of 2026-11-26: no clock adjustment on the KDC, the platform's kinit names the skew.
                .contains("  kdc_timesync = 0\n");
    }

    @Test
    @DisplayName("K1: the requested ticket lifetime (graal.kerberos.run.ticket-lifetime) goes into ticket_lifetime; 60 s at least")
    void ticketLifetime() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        KerberosConnections connections = connections(secrets, hdfs("dl", "graal-svc@EXAMPLE.COM"));
        connections.setTicketLifetime("PT3M");
        assertThat(connections.resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                .hasValueSatisfying(v -> assertThat(v.krb5Conf()).contains("  ticket_lifetime = 180s\n"));
        connections.setTicketLifetime(" ");
        assertThat(connections.resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                .hasValueSatisfying(v -> assertThat(v.krb5Conf()).doesNotContain("ticket_lifetime"));
        assertThatThrownBy(() -> connections.setTicketLifetime("PT30S")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("K1: Krb5Conf refuses what would add a directive (line break, brace, space); capaths rendered if given")
    void krb5ConfModelRefusesInjection() {
        for (String bad : List.of("EXAMPLE.COM\n  admin_server = x", "EX{AMPLE", "EXAMPLE COM", "")) {
            assertThatThrownBy(() -> Krb5Conf.of(bad, List.of("kdc.example.com"))).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> Krb5Conf.of("EXAMPLE.COM", List.of("kdc.example.com\n}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Krb5Conf.of("EXAMPLE.COM", List.of("kdc.example.com")).withDomainRealm(java.util.Map.of("h x", "EXAMPLE.COM")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Krb5Conf.of("EXAMPLE.COM", List.of("[fd00::1]:88", "kdc2.example.com:88")).render())
                .contains("    kdc = [fd00::1]:88\n    kdc = kdc2.example.com:88\n");
        Krb5Conf withPaths = new Krb5Conf("AD.EXAMPLE.COM", java.util.Map.of("AD.EXAMPLE.COM", List.of("dc.example.com")), null,
                java.util.Map.of("AD.EXAMPLE.COM", java.util.Map.of("ACME.GRAAL", ".")), null);
        assertThat(withPaths.render()).endsWith("[capaths]\n  AD.EXAMPLE.COM = {\n    ACME.GRAAL = .\n  }\n");
    }

    @Test
    @DisplayName("K1: the native sidecar requires Kubernetes ≥ 1.29 — an older cluster: 501 kerberos.native-sidecar; unreadable: we go on")
    void nativeSidecarNeedsKubernetes129() {
        assertThat(KerberosConnections.supportsNativeSidecar("1", "31")).isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "29")).isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "30+")).as("EKS, GKE: '30+'").isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "28")).isFalse();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "27+")).isFalse();
        assertThat(KerberosConnections.supportsNativeSidecar("2", "0")).isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("", null)).isTrue();
        io.fabric8.kubernetes.client.KubernetesClient old = Mockito.mock(io.fabric8.kubernetes.client.KubernetesClient.class);
        io.fabric8.kubernetes.client.VersionInfo v128 = Mockito.mock(io.fabric8.kubernetes.client.VersionInfo.class);
        when(v128.getMajor()).thenReturn("1");
        when(v128.getMinor()).thenReturn("28");
        when(old.getKubernetesVersion()).thenReturn(v128);
        assertThatThrownBy(() -> KerberosConnections.requireNativeSidecar(old))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("kerberos.native-sidecar");
        io.fabric8.kubernetes.client.KubernetesClient mute = Mockito.mock(io.fabric8.kubernetes.client.KubernetesClient.class);
        when(mute.getKubernetesVersion()).thenThrow(new io.fabric8.kubernetes.client.KubernetesClientException("403"));
        KerberosConnections.requireNativeSidecar(mute);
    }

    @Test
    @DisplayName("K1: kerberos_managed — [domain_realm] of the connection hosts to the managed realm")
    void managedDomainRealm() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        when(kdcs.runIdentity(any(), eq("project-id"))).thenReturn(Mono.just(
                new graal.systems.system.port.ManagedKdcManagerInputPort.RunIdentity("run/project-id@ACME.GRAAL", "ACME.GRAAL", KDC, "S0VZVEFC")));
        assertThat(withKdc(connections(secrets, managed("m", true)), kdcs)
                .resolve(new Tenant(), job("m"), TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                .hasValueSatisfying(v -> assertThat(v.krb5Conf()).endsWith("[domain_realm]\n  nn.acme.svc.cluster.local = ACME.GRAAL\n"));
    }

    @Test
    @DisplayName("K0 test bench: a kerberos_managed kafka connection gives the run/<project> ticket and the egress to the broker on its port")
    void managedKafkaConnection() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        when(kdcs.runIdentity(any(), eq("project-id"))).thenReturn(Mono.just(
                new graal.systems.system.port.ManagedKdcManagerInputPort.RunIdentity("run/project-id@ACME.GRAAL", "ACME.GRAAL", KDC, "S0VZVEFC")));
        DataConnection broker = managed("k", true);
        broker.setType(DataConnection.KAFKA);
        broker.setHost("kafka.team-data.svc.cluster.local");
        Optional<KerberosConnections.Resolved> r = withKdc(connections(secrets, broker), kdcs)
                .resolve(new Tenant(), job("k"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("run/project-id@ACME.GRAAL");
            assertThat(v.krb5Conf()).contains("permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96");
        });
        graal.systems.system.RunConnections.Destinations d = graal.systems.system.RunConnections.of(List.of(broker));
        assertThat(d.clusterPorts()).as("the broker, and the managed KDC through its own rule").containsExactly("team-data:9092");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("kerberos_managed: without a managed KDC explicit 400; mixed with a supplied keytab: a single identity, 400")
    void managedKdcRefusals() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        assertThatThrownBy(() -> withKdc(connections(secrets, managed("m", false)), kdcs)
                .resolve(new Tenant(), job("m"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("KERBEROS_KDC_NOT_FOUND");
        assertThatThrownBy(() -> withKdc(connections(secrets, managed("m", true), hdfs("a", "un@EXAMPLE.COM")), kdcs)
                .resolve(new Tenant(), job("m", "a"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("a single Kerberos identity");
        Mockito.verifyNoInteractions(kdcs, secrets);
    }

    @Test
    @DisplayName("ADR 0114, K4: the run of a TEST receives the keytab opened under the caller's permission, never through the job identity")
    void aConnectionTestCarriesTheKeytabOpenedForTheCaller() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection tested = hdfs("dl", "graal-svc@EXAMPLE.COM");
        graal.systems.system.ConnectionTestRuns.Launch launch = new graal.systems.system.ConnectionTestRuns.Launch(tested, "S0VZVEFC", "G1", 120);
        Optional<KerberosConnections.Resolved> r = connections(secrets, tested)
                .resolve(new Tenant(), job("dl"), TemplateModels.jobRun(), Optional.of(launch)).block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("graal-svc@EXAMPLE.COM");
            assertThat(v.keytab()).isEqualTo("S0VZVEFC");
            assertThat(v.krb5Conf()).contains("default_realm = EXAMPLE.COM");
        });
        Mockito.verifyNoInteractions(secrets);

        // The test's run references ONLY the tested connection; another kerberized connection referenced: refused.
        DataConnection other = hdfs("other", "graal-svc@EXAMPLE.COM");
        assertThatThrownBy(() -> connections(secrets, tested, other)
                .resolve(new Tenant(), job("other"), TemplateModels.jobRun(), Optional.of(launch)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("connections/{connectionId}/test");
        // Without an open keytab: explicit 400, nothing is sent.
        graal.systems.system.ConnectionTestRuns.Launch empty = new graal.systems.system.ConnectionTestRuns.Launch(tested, null, "G1", 120);
        assertThatThrownBy(() -> connections(secrets, tested)
                .resolve(new Tenant(), job("dl"), TemplateModels.jobRun(), Optional.of(empty)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("keytab");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("ADR 0114, K4: the image of the action per type (hadoop, spark, kafka); another type is refused")
    void probeImages() {
        assertThat(KerberosConnections.probeImage(DataConnection.HDFS)).isEqualTo(RuntimeImageResolver.HADOOP);
        assertThat(KerberosConnections.probeImage(DataConnection.HIVE_METASTORE)).isEqualTo(RuntimeImageResolver.SPARK);
        assertThat(KerberosConnections.probeImage(DataConnection.KAFKA)).isEqualTo(RuntimeImageResolver.KAFKA);
        assertThatThrownBy(() -> KerberosConnections.probeImage(DataConnection.HTTP)).isInstanceOf(InternalException.class);
    }

    // --- ADR 0114, lot K2 (PR 3): the path of a run under a project identity -----------------------------------------------

    private static graal.systems.system.KerberosRealm realm(String id, String name, String... kdcs) {
        graal.systems.system.KerberosRealm r = new graal.systems.system.KerberosRealm();
        r.setId(id);
        r.setName(name);
        r.setKdcs(List.of(kdcs));
        return r;
    }

    private static graal.systems.system.KerberosRealm managedRealm() {
        graal.systems.system.KerberosRealm r = realm("kdc-id", "ACME.GRAAL", KDC);
        r.setManaged(true);
        r.setEnctypes(List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96"));
        return r;
    }

    private static graal.systems.system.KerberosIdentity identity(String id, String source, String principal, String realmId) {
        graal.systems.system.KerberosIdentity i = new graal.systems.system.KerberosIdentity();
        i.setId(id);
        i.setProjectId("project-id");
        i.setSource(source);
        i.setPrincipal(principal);
        i.setRealmId(realmId);
        i.setSecretId("secret-" + id);
        return i;
    }

    /** A connection that designates an identity, as projected when a run reads it ({@code DataConnectionManager#project}). */
    private static DataConnection designating(String id, graal.systems.system.KerberosIdentity identity, graal.systems.system.KerberosRealm realm,
                                              graal.systems.system.KerberosRealm... serviceRealms) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("nn.ad.acme.fr");
        c.setKerberosIdentityId(identity.getId());
        c.setKerberosPrincipal(identity.getPrincipal());
        c.setKerberosKdcs(realm.getKdcs());
        c.setKerberosProjection(new graal.systems.system.KerberosProjection(identity, realm, List.of(serviceRealms)));
        return c;
    }

    private static graal.systems.system.KerberosRealm ad() {
        graal.systems.system.KerberosRealm r = realm("realm-ad", "AD.ACME.FR", "dc1.ad.acme.fr", "dc2.ad.acme.fr:88");
        r.setEnctypes(List.of("aes256-cts-hmac-sha1-96"));
        r.setTicketLifetime(36_000);
        r.setRenewLifetime(604_800);
        r.setDomainRealm(List.of(".ad.acme.fr", "hms.acme.fr"));
        r.setCapaths(java.util.Map.of("ACME.GRAAL", "."));
        return r;
    }

    @Test
    @DisplayName("explicit K2 (keytab): the IDENTITY's key under the job identity (kerberosSecret), krb5.conf of the declared realm (realm's AES, lifetimes, suffix, capaths)")
    void explicitKeytabIdentity() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), eq("secret-i1"), eq("keytab"), eq("AD.ACME.FR"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection c = designating("dl", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        Optional<KerberosConnections.Resolved> r = connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("svc-graal@AD.ACME.FR");
            assertThat(v.keytab()).isEqualTo("S0VZVEFC");
            assertThat(v.password()).isFalse();
            assertThat(v.secretKey()).isEqualTo("GRAAL_KRB5_KEYTAB");
            assertThat(v.krb5Conf()).contains("default_realm = AD.ACME.FR", "kdc = dc1.ad.acme.fr", "kdc = dc2.ad.acme.fr:88",
                    "permitted_enctypes = aes256-cts-hmac-sha1-96\n", "ticket_lifetime = 36000s", "renew_lifetime = 604800s",
                    "[domain_realm]\n  nn.ad.acme.fr = AD.ACME.FR\n  .ad.acme.fr = AD.ACME.FR\n  hms.acme.fr = AD.ACME.FR\n",
                    "[capaths]\n  AD.ACME.FR = {\n    ACME.GRAAL = .\n  }\n");
            assertThat(v.model()).doesNotContainKey("password");
        });
        Mockito.verify(secrets, Mockito.never()).boundSecretData(any(), any(), any(), any());
    }

    @Test
    @DisplayName("explicit K2 (password): GRAAL_KRB5_PASSWORD in the run Secret, template password=true; the test bench setting takes precedence over the realm lifetime")
    void explicitPasswordIdentity() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), eq("secret-i2"), eq("password"), eq("AD.ACME.FR"))).thenReturn(Mono.just("czNjcjN0"));
        DataConnection c = designating("dl", identity("i2", "password", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        KerberosConnections kc = connections(secrets, c);
        kc.setTicketLifetime("PT5M");
        KerberosConnections.Resolved v = kc.resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.password()).isTrue();
        assertThat(v.secretKey()).isEqualTo("GRAAL_KRB5_PASSWORD");
        assertThat(v.model()).containsEntry("password", true);
        assertThat(v.krb5Conf()).contains("ticket_lifetime = 300s").doesNotContain("36000");
        assertThat(v.toString()).doesNotContain("czNjcjN0");
    }

    @Test
    @DisplayName("K2: the job identity without /secret/read on the identity's key — the run is refused (review of #941, no. 1)")
    void jobIdentityWithoutSecretReadIsRefused() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.LOWCODE_SECRET.wrapAsException("No secret secret-i1 is usable")));
        DataConnection c = designating("dl", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        assertThatThrownBy(() -> connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("No secret secret-i1 is usable");
    }

    @Test
    @DisplayName("K2: designated identity NOT projected (not found, other project, source K3) → 400, never a run without a ticket")
    void unprojectedIdentityIsRefused() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = new DataConnection();
        c.setId("dl");
        c.setType(DataConnection.HDFS);
        c.setHost("nn.ad.acme.fr");
        c.setKerberosIdentityId("absent");
        assertThatThrownBy(() -> connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("kerberos_identity_id");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K2: two explicit identities → 400; explicit mixed with an implicit one → 400 'convert'; the key is not read")
    void oneIdentityPerRun() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection a = designating("a", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        DataConnection b = designating("b", identity("i2", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        assertThatThrownBy(() -> connections(secrets, a, b).resolve(new Tenant(), job("a", "b"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("2 Kerberos identities");
        DataConnection legacy = hdfs("legacy", "svc-graal@AD.ACME.FR");
        assertThatThrownBy(() -> connections(secrets, a, legacy).resolve(new Tenant(), job("a", "legacy"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("convert").hasMessageContaining("legacy");
        Mockito.verifyNoInteractions(secrets);
        DataConnection same = designating("same", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        when(secrets.kerberosSecret(any(), any(), any(), any(), any())).thenReturn(Mono.just("S0VZVEFC"));
        assertThat(connections(secrets, a, same).resolve(new Tenant(), job("a", "same"), TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                .as("two connections of THE SAME identity: one run").isPresent();
    }

    @Test
    @DisplayName("implicit K2: an older connection (kerberos_principal) keeps its path — boundSecretData, its KDCs, AES by default")
    void implicitIdentityIsUnchanged() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection c = hdfs("dl", "graal-svc@EXAMPLE.COM");
        c.setKerberosProjection(new graal.systems.system.KerberosProjection(null, null, List.of()));
        KerberosConnections.Resolved v = connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.krb5Conf()).contains("permitted_enctypes = " + Krb5Conf.AES, "kdc = kdc.example.com").doesNotContain("[capaths]", "renew_lifetime");
        Mockito.verify(secrets, Mockito.never()).kerberosSecret(any(), any(), any(), any(), any());
        assertThat(graal.systems.system.RunConnections.of(List.of(c)).hostPorts()).contains("kdc.example.com:88");
    }

    @Test
    @DisplayName("K2 multi-realm: AD keytab to the HDFS of the MANAGED realm (KG3 trust) — two realms, [domain_realm] to the managed one, capaths, egress to the managed KDC")
    void adIdentityReadsTheManagedRealmThroughTheTrust() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), eq("keytab"), eq("AD.ACME.FR"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection c = designating("lac", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad(), managedRealm());
        c.setHost("nn.team-data.svc.cluster.local");
        c.setKerberosServicePrincipal("nn/nn.team-data.svc.cluster.local@ACME.GRAAL");
        KerberosConnections.Resolved v = connections(secrets, c).resolve(new Tenant(), job("lac"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.krb5Conf()).contains("default_realm = AD.ACME.FR",
                "[realms]\n  AD.ACME.FR = {\n    kdc = dc1.ad.acme.fr\n    kdc = dc2.ad.acme.fr:88\n  }\n  ACME.GRAAL = {\n    kdc = " + KDC + "\n  }\n",
                "nn.team-data.svc.cluster.local = ACME.GRAAL", "[capaths]\n  AD.ACME.FR = {\n    ACME.GRAAL = .\n  }");
        assertThat(v.egress()).as("the egress to the managed KDC pods").containsEntry("namespace", "tenant-acme").containsEntry("ports", List.of(8888));
        assertThat(v.namenodePrincipal()).isEqualTo("nn/nn.team-data.svc.cluster.local@ACME.GRAAL");
        // Run egress: the AD KDCs through the declared realms policy, nothing from the managed KDC that way.
        graal.systems.system.RunConnections.Destinations d = graal.systems.system.RunConnections.of(List.of(c));
        assertThat(d.realmKdcs()).containsExactly("dc1.ad.acme.fr:88", "dc2.ad.acme.fr:88");
        assertThat(d.hostPorts()).noneMatch(h -> h.contains("dc1") || h.contains("kdc-abc"));
    }

    @Test
    @DisplayName("K2 multi-realm: a service of a DECLARED realm (not the identity's) adds its realm, its KDCs (realmKdcs) and its domain_realm")
    void serviceOfAnotherDeclaredRealm() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), any(), any())).thenReturn(Mono.just("S0VZVEFC"));
        graal.systems.system.KerberosRealm partner = realm("realm-p", "PARTNER.FR", "kdc.partner.fr");
        partner.setDomainRealm(List.of(".partner.fr"));
        DataConnection c = hdfs("dl", "graal-svc@EXAMPLE.COM");
        c.setHost("nn.partner.fr");
        c.setKerberosServicePrincipal("nn/nn.partner.fr@PARTNER.FR");
        c.setKerberosProjection(new graal.systems.system.KerberosProjection(null, null, List.of(partner)));
        KerberosConnections.Resolved v = connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.krb5Conf()).contains("PARTNER.FR = {\n    kdc = kdc.partner.fr\n  }", "nn.partner.fr = PARTNER.FR", ".partner.fr = PARTNER.FR");
        assertThat(v.egress()).isNull();
        graal.systems.system.RunConnections.Destinations d = graal.systems.system.RunConnections.of(List.of(c));
        assertThat(d.realmKdcs()).containsExactly("kdc.partner.fr:88");
        assertThat(d.hostPorts()).contains("kdc.example.com:88");
    }

    @Test
    @DisplayName("K2 managed: a managed identity goes through runIdentity (unchanged), no declared realm KDC to open")
    void explicitManagedIdentity() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        when(kdcs.runIdentity(any(), eq("project-id"))).thenReturn(Mono.just(
                new graal.systems.system.port.ManagedKdcManagerInputPort.RunIdentity("run/project-id@ACME.GRAAL", "ACME.GRAAL", KDC, "S0VZVEFC")));
        graal.systems.system.KerberosIdentity i = identity("im", "managed", "run/project-id@ACME.GRAAL", null);
        i.setSecretId(null);
        DataConnection c = designating("m", i, managedRealm());
        c.setKerberosManaged(true);
        KerberosConnections.Resolved v = withKdc(connections(secrets, c), kdcs).resolve(new Tenant(), job("m"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.principal()).isEqualTo("run/project-id@ACME.GRAAL");
        assertThat(v.egress()).containsEntry("ports", List.of(8888));
        assertThat(graal.systems.system.RunConnections.of(List.of(c)).realmKdcs()).isEmpty();
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K2: the kvno observed in an identity's keytab is written SEPARATELY if it changed; a failure is ignored, the run starts")
    @SuppressWarnings("unchecked")
    void observedKvnoIsWrittenApart() {
        byte[] root = new byte[32];
        new java.security.SecureRandom().nextBytes(root);
        byte[] keytab = graal.systems.system.KdcKeys.keytab(java.util.HexFormat.of().formatHex(root), "AD.ACME.FR", "svc-graal", 7);
        String b64 = java.util.Base64.getEncoder().encodeToString(keytab);
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), any(), any())).thenReturn(Mono.just(b64));
        graal.systems.system.adapter.KerberosIdentityRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.class);
        when(repo.recordObservation(any(), any(), Mockito.anyInt(), any(), any())).thenReturn(Mono.error(new IllegalStateException("database absent")));
        ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(repo);
        graal.systems.system.KerberosIdentity i = identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad");
        i.setKvno(6);
        KerberosConnections kc = connections(secrets, designating("dl", i, ad()));
        kc.setIdentities(provider);
        Tenant tenant = new Tenant();
        tenant.setId("t-1");
        assertThat(kc.resolve(tenant, job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5))).as("failure ignored").isPresent();
        Mockito.verify(repo).recordObservation(eq("t-1"), eq("i1"), eq(7), eq(List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96")), any());
        // Unchanged: nothing is written.
        Mockito.reset(repo);
        i.setKvno(7);
        i.setEnctypesObserved(List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96"));
        assertThat(kc.resolve(tenant, job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5))).isPresent();
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("K2 test of a connection: the key opened for the caller; password → GRAAL_KRB5_PASSWORD, never kerberosSecret")
    void aConnectionTestOfAPasswordIdentity() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = designating("dl", identity("i2", "password", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        graal.systems.system.ConnectionTestRuns.Launch launch = new graal.systems.system.ConnectionTestRuns.Launch(c, "czNjcjN0", "G0", 55);
        KerberosConnections.Resolved v = connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun(), Optional.of(launch))
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.password()).isTrue();
        assertThat(v.keytab()).isEqualTo("czNjcjN0");
        Mockito.verifyNoInteractions(secrets);
    }

    // --- ADR 0114, lot K3: the keytab (or the tokens) from a Secret of the customer's cluster -------------------------

    private static graal.systems.system.Infrastructure infrastructure(String id, String namespace, boolean trusted) {
        graal.systems.system.Infrastructure i = new graal.systems.system.Infrastructure();
        i.setId(id);
        i.setType("private");
        i.setTrusted(trusted);
        graal.systems.core.KubernetesTarget target = new graal.systems.core.KubernetesTarget();
        target.setNamespace(namespace);
        target.setUntrusted(!trusted);
        i.setTarget(target);
        return i;
    }

    private static graal.systems.system.KerberosIdentity inCluster(String id, String content) {
        graal.systems.system.KerberosIdentity i = identity(id, "cluster-secret", "svc-graal@AD.ACME.FR", "realm-ad");
        i.setSecretId(null);
        i.setInfrastructureId("infra-c");
        i.setSecretName("svc-graal-keytab");
        i.setSecretKey("svc-graal.keytab");
        i.setContent(content);
        return i;
    }

    @SuppressWarnings("unchecked")
    private static KerberosConnections placed(KerberosConnections kc, long othersInNamespace) {
        graal.systems.system.adapter.InfrastructureRepositoryAdapter repository = Mockito.mock(graal.systems.system.adapter.InfrastructureRepositoryAdapter.class);
        when(repository.namespaceSharing(any(), any())).thenReturn(Mono.just(new graal.systems.system.KerberosClusterSecrets.NamespaceSharing(othersInNamespace, 0)));
        ObjectProvider<graal.systems.system.adapter.InfrastructureRepositoryAdapter> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(repository);
        kc.setInfrastructures(provider);
        graal.systems.k8s.NamespaceUtils namespaces = new graal.systems.k8s.NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        kc.setNamespaces(namespaces);
        return kc;
    }

    private static JobRun runOn(String infrastructureId) {
        JobRun run = TemplateModels.jobRun();
        run.setInfrastructureId(infrastructureId);
        run.setDeviceId(null);
        return run;
    }

    @Test
    @DisplayName("K3 keytab: on an UNTRUSTED infrastructure, nothing is read (neither vault nor Secret), no key in the run Secret; realm krb5.conf and KDC")
    void clusterKeytabOnAnUntrustedInfrastructure() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = designating("dl", inCluster("i3", "keytab"), ad());
        KerberosConnections kc = placed(connections(secrets, c), 0);
        KerberosConnections.Resolved v = kc.resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "team-client", false)).block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.inCluster()).isTrue();
        assertThat(v.delegationTokens()).isFalse();
        assertThat(v.keytab()).as("no key in the run Secret").isNull();
        assertThat(v.principal()).isEqualTo("svc-graal@AD.ACME.FR");
        assertThat(v.krb5Conf()).contains("default_realm = AD.ACME.FR", "kdc = dc1.ad.acme.fr");
        assertThat(v.model()).containsEntry("clusterSecret", java.util.Map.of("name", "svc-graal-keytab", "key", "svc-graal.keytab"))
                .doesNotContainKey("delegationTokens").doesNotContainKey("password");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3 location: the run goes on the identity's infrastructure only; namespace shared with another one, run namespace, no namespace: 400")
    void clusterSecretPlacement() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = designating("dl", inCluster("i3", "keytab"), ad());
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-b"), Optional.empty(),
                infrastructure("infra-b", "graal-run", true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("infra-c only");
        assertThatThrownBy(() -> placed(connections(secrets, c), 1).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "team-client", false)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("1 other infrastructure(s) of the tenant");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "graal-run", true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("run namespace of the platform");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", null, true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("no namespace of its own");
        graal.systems.system.Infrastructure shared = infrastructure("infra-c", "team-client", true);
        shared.setType("public");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(), shared).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("shared between tenants");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3 untrusted: a keytab that LEAVES graal (vault, password) is refused BEFORE any read (INFRASTRUCTURE_NOT_TRUSTED)")
    void aKeytabThatLeavesGraalIsRefusedOnAnUntrustedInfrastructure() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        for (DataConnection c : List.of(designating("dl", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad()),
                designating("dl", identity("i2", "password", "svc-graal@AD.ACME.FR", "realm-ad"), ad()), hdfs("dl", "graal-svc@EXAMPLE.COM"))) {
            assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                    infrastructure("infra-c", "team-client", false)).block())
                    .isInstanceOf(InternalException.class).hasMessageContaining("INFRASTRUCTURE_NOT_TRUSTED")
                    .hasMessageContaining("the Kerberos keytab of a data connection");
        }
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3b tokens: hdfs only, no krb5.conf or egress to a KDC; another connection → 400")
    void delegationTokens() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.KerberosIdentity tokens = inCluster("i4", "delegation-token");
        DataConnection c = designating("dl", tokens, ad());
        c.setKerberosKdcs(List.of());
        c.setKerberosServicePrincipal("nn/nn.ad.acme.fr@AD.ACME.FR");
        KerberosConnections.Resolved v = placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "team-client", false)).block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.delegationTokens()).isTrue();
        assertThat(v.krb5Conf()).as("[libdefaults] only: the default realm that UGI requires, NO KDC")
                .contains("default_realm = AD.ACME.FR").doesNotContain("[realms]").doesNotContainPattern("(?m)^\\s*kdc\\s*=");
        assertThat(v.keytab()).isNull();
        assertThat(v.egress()).isNull();
        assertThat(v.namenodes()).containsExactly("hdfs://nn.ad.acme.fr:8020");
        assertThat(v.model()).containsEntry("delegationTokens", true).containsKey("krb5Conf");

        DataConnection hms = designating("hms", tokens, ad());
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setKerberosKdcs(List.of());
        assertThatThrownBy(() -> placed(connections(secrets, c, hms), 0).resolve(new Tenant(), job("dl", "hms"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "team-client", false)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("hdfs connections only");
        Mockito.verifyNoInteractions(secrets);
    }
}
