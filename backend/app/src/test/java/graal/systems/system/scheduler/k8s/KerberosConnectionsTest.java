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

/** Une connexion hdfs kerbérisée citée par un job (ADR 0105, lot H1) : la keytab au Secret du run, jamais au pod. */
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
    @DisplayName("une connexion kerbérisée citée : principal, krb5.conf du realm, keytab en base64 (jamais dans toString)")
    void resolvesTheKeytab() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        Optional<KerberosConnections.Resolved> r = connections(secrets, hdfs("dl", "graal-svc@EXAMPLE.COM"), hdfs("autre", null))
                .resolve(new Tenant(), job("dl", "autre"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));

        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("graal-svc@EXAMPLE.COM");
            assertThat(v.keytab()).isEqualTo("S0VZVEFC");
            assertThat(v.krb5Conf()).contains("default_realm = EXAMPLE.COM", "kdc = kdc.example.com", "udp_preference_limit = 1");
            assertThat(v.toString()).doesNotContain("S0VZVEFC");
            // Lot K1, seconde partie : le namenode cité et son principal (défaut nn/_HOST@REALM) vont aux gabarits.
            assertThat(v.model()).containsOnlyKeys("principal", "krb5Conf", "namenodes", "namenodePrincipal")
                    .containsEntry("namenodes", List.of("hdfs://nn.example.com:8020"))
                    .containsEntry("namenodePrincipal", "nn/_HOST@EXAMPLE.COM");
        });
    }

    @Test
    @DisplayName("K1 : namenodes des seules connexions hdfs kerbérisées (port RPC, défaut 8020), hôtes contrôlés, sans doublon")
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
    @DisplayName("K1 : un principal de namenode illisible n'est pas rendu dans les scripts (ni sed ni XML)")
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
    @DisplayName("K1 : un moteur sans client Hadoop kerbérisé utilisable est refusé en 400 nommé, avant tout effet")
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
        // `hadoop jar` lit le Main-Class du manifeste et met HADOOP_CONF_DIR sur son classpath : accepté sans classe.
        Job hadoop = jobOf.apply("apachemapreduce");
        ((graal.systems.system.JvmOptions) hadoop.getOptions()).setMainClassName(null);
        for (Job accepted : List.of(hadoop, jobOf.apply("spring-batch"), jobOf.apply("beam"), jobOf.apply("spark"),
                jobOf.apply("flink"), jobOf.apply("hive"), jobOf.apply("python"))) {
            assertThat(connections.resolve(new Tenant(), accepted, TemplateModels.jobRun()).block(Duration.ofSeconds(5)))
                    .as(accepted.getOptions().getClass().getSimpleName()).isPresent();
        }
        // Un ticket pour Kafka seulement (pas de HDFS kerbérisé) : Beam Python n'est pas refusé.
        DataConnection kafka = hdfs("k", "graal-svc@EXAMPLE.COM");
        kafka.setType(DataConnection.KAFKA);
        kafka.setHost("broker.example.com:9092");
        Job beamKafka = TemplateModels.job(TemplateModels.options("beam-python"));
        beamKafka.getOptions().setConnections(List.of("k"));
        assertThat(connections(secrets, kafka).resolve(new Tenant(), beamKafka, TemplateModels.jobRun()).block(Duration.ofSeconds(5))).isPresent();
    }

    @Test
    @DisplayName("aucune connexion kerbérisée citée : rien ; le secret n'est même pas lu")
    void nothingWithoutKerberos() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        assertThat(connections(secrets, hdfs("simple", null)).resolve(new Tenant(), job("simple"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5))).isEmpty();
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("deux identités Kerberos (principal, keytab ou KDC), un job continu, un run sur device : 400, la keytab n'est pas lue")
    void refusals() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"), hdfs("b", "deux@EXAMPLE.COM"))
                .resolve(new Tenant(), job("a", "b"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("une seule identité Kerberos");
        Job continuous = job("a");
        continuous.setContinuous(true);
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"))
                .resolve(new Tenant(), continuous, TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("job continu");
        DataConnection otherKeytab = hdfs("b", "un@EXAMPLE.COM");
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"), otherKeytab)
                .resolve(new Tenant(), job("a", "b"), TemplateModels.jobRun()).block())
                .as("même principal, autre keytab : refusé").isInstanceOf(InternalException.class)
                .hasMessageContaining("une seule identité Kerberos");
        JobRun onDevice = TemplateModels.jobRun();
        onDevice.setDeviceId("device-1");
        assertThatThrownBy(() -> connections(secrets, hdfs("a", "un@EXAMPLE.COM"))
                .resolve(new Tenant(), job("a"), onDevice).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("device");
        Mockito.verifyNoInteractions(secrets);
    }

    // --- lot KG1 : le KDC géré du locataire ------------------------------------------------------------------------------

    private static final String KDC = "kdc-abc.tenant-acme.svc.cluster.local:88";

    /** Une connexion kerberos_managed telle que la lit un run ({@code internalFindConnections} l'a identifiée). */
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
    @DisplayName("kerberos_managed : identité run/<projet> du KDC géré, krb5.conf AES seul, keytab de graal, sortie vers les pods du KDC sur 8888")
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
            // Lot K1, seconde partie : le KDC géré aussi donne aux gabarits le namenode et son principal (nn/_HOST@REALM).
            assertThat(v.model()).containsOnlyKeys("principal", "krb5Conf", "namenodes", "namenodePrincipal")
                    .containsEntry("namenodes", List.of("hdfs://nn.acme.svc.cluster.local:8020"))
                    .containsEntry("namenodePrincipal", "nn/_HOST@ACME.GRAAL");
            assertThat(v.toString()).doesNotContain("S0VZVEFC");
        });
        Mockito.verify(kdcs).runIdentity(any(), eq("project-id"));
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K1 : le krb5.conf d'une keytab du COFFRE est AES seul aussi, TCP seul, sans DNS ; [domain_realm] des hôtes déclarés")
    void vaultKeytabKrb5ConfIsAesOnlyWithDomainRealm() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecretData(any(), any(), eq("keytab-dl"), eq("nn.example.com:9870"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection hdfs = hdfs("dl", "graal-svc@EXAMPLE.COM");
        hdfs.setDatanodes(List.of("DN-1.example.com", "dn-2.example.com:9866"));
        DataConnection hms = hdfs("hms", "graal-svc@EXAMPLE.COM");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.example.com");
        hms.setSecretId("keytab-dl");
        DataConnection other = hdfs("autre-realm", "graal-svc@EXAMPLE.COM");
        other.setHost("nn.cdp.example.com");
        other.setSecretId("keytab-dl");
        other.setKerberosServicePrincipal("nn/_HOST@CDP.EXAMPLE.COM");
        Optional<KerberosConnections.Resolved> r = connections(secrets, hdfs, hms, other)
                .resolve(new Tenant(), job("dl", "hms", "autre-realm"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));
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
        // Aucun RC4, aucun DES, aucun UDP, aucun DNS : quel que soit l'appelant.
        assertThat(KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com")))
                .doesNotContain("rc4", "arcfour", "des-", "[domain_realm]", "[capaths]", "ticket_lifetime")
                .contains("permitted_enctypes = " + Krb5Conf.AES)
                // Banc K0 du 2026-11-26 : aucun recalage d'horloge sur le KDC, le kinit de la plateforme nomme le décalage.
                .contains("  kdc_timesync = 0\n");
    }

    @Test
    @DisplayName("K1 : la durée demandée du ticket (graal.kerberos.run.ticket-lifetime) part en ticket_lifetime ; 60 s au moins")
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
    @DisplayName("K1 : Krb5Conf refuse ce qui ajouterait une directive (retour à la ligne, accolade, espace) ; capaths rendu s'il est donné")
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
    @DisplayName("K1 : le sidecar natif exige Kubernetes ≥ 1.29 — un cluster plus ancien : 501 kerberos.native-sidecar ; illisible : on passe")
    void nativeSidecarNeedsKubernetes129() {
        assertThat(KerberosConnections.supportsNativeSidecar("1", "31")).isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "29")).isTrue();
        assertThat(KerberosConnections.supportsNativeSidecar("1", "30+")).as("EKS, GKE : « 30+ »").isTrue();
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
    @DisplayName("K1 : kerberos_managed — [domain_realm] des hôtes de la connexion vers le realm géré")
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
    @DisplayName("banc K0 : une connexion kafka kerberos_managed donne le ticket run/<projet> et la sortie vers le broker sur son port")
    void managedKafkaConnection() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        when(kdcs.runIdentity(any(), eq("project-id"))).thenReturn(Mono.just(
                new graal.systems.system.port.ManagedKdcManagerInputPort.RunIdentity("run/project-id@ACME.GRAAL", "ACME.GRAAL", KDC, "S0VZVEFC")));
        DataConnection broker = managed("k", true);
        broker.setType(DataConnection.KAFKA);
        broker.setHost("kafka.equipe-data.svc.cluster.local");
        Optional<KerberosConnections.Resolved> r = withKdc(connections(secrets, broker), kdcs)
                .resolve(new Tenant(), job("k"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));
        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.principal()).isEqualTo("run/project-id@ACME.GRAAL");
            assertThat(v.krb5Conf()).contains("permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96");
        });
        graal.systems.system.RunConnections.Destinations d = graal.systems.system.RunConnections.of(List.of(broker));
        assertThat(d.clusterPorts()).as("le broker, et le KDC géré par sa propre règle").containsExactly("equipe-data:9092");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("kerberos_managed : sans KDC géré 400 nommé ; mêlée à une keytab fournie : une seule identité, 400")
    void managedKdcRefusals() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        assertThatThrownBy(() -> withKdc(connections(secrets, managed("m", false)), kdcs)
                .resolve(new Tenant(), job("m"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("KERBEROS_KDC_NOT_FOUND");
        assertThatThrownBy(() -> withKdc(connections(secrets, managed("m", true), hdfs("a", "un@EXAMPLE.COM")), kdcs)
                .resolve(new Tenant(), job("m", "a"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("une seule identité Kerberos");
        Mockito.verifyNoInteractions(kdcs, secrets);
    }

    @Test
    @DisplayName("ADR 0114, K4 : le run d'un TEST reçoit la keytab ouverte sous le droit de l'appelant, jamais par l'identité du job")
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

        // Le run du test ne cite QUE la connexion testée ; une autre connexion kerbérisée citée : refus.
        DataConnection other = hdfs("autre", "graal-svc@EXAMPLE.COM");
        assertThatThrownBy(() -> connections(secrets, tested, other)
                .resolve(new Tenant(), job("autre"), TemplateModels.jobRun(), Optional.of(launch)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("connections/{connectionId}/test");
        // Sans keytab ouverte : 400 nommé, rien ne part.
        graal.systems.system.ConnectionTestRuns.Launch empty = new graal.systems.system.ConnectionTestRuns.Launch(tested, null, "G1", 120);
        assertThatThrownBy(() -> connections(secrets, tested)
                .resolve(new Tenant(), job("dl"), TemplateModels.jobRun(), Optional.of(empty)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("keytab");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("ADR 0114, K4 : l'image du geste par type (hadoop, spark, kafka) ; un autre type est refusé")
    void probeImages() {
        assertThat(KerberosConnections.probeImage(DataConnection.HDFS)).isEqualTo(RuntimeImageResolver.HADOOP);
        assertThat(KerberosConnections.probeImage(DataConnection.HIVE_METASTORE)).isEqualTo(RuntimeImageResolver.SPARK);
        assertThat(KerberosConnections.probeImage(DataConnection.KAFKA)).isEqualTo(RuntimeImageResolver.KAFKA);
        assertThatThrownBy(() -> KerberosConnections.probeImage(DataConnection.HTTP)).isInstanceOf(InternalException.class);
    }

    // --- ADR 0114, lot K2 (PR 3) : le chemin d'un run sous une identité du projet ------------------------------------------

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

    /** Une connexion qui désigne une identité, telle que la projette la lecture d'un run ({@code DataConnectionManager#project}). */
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
    @DisplayName("K2 explicite (keytab) : la clé de l'IDENTITÉ sous l'identité du job (kerberosSecret), krb5.conf du realm déclaré (AES du realm, durées, suffixe, capaths)")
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
    @DisplayName("K2 explicite (password) : GRAAL_KRB5_PASSWORD au Secret du run, modèle password=true ; le réglage de banc passe devant la durée du realm")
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
    @DisplayName("K2 : l'identité du job sans /secret/read sur la clé de l'identité — le run est refusé (revue de #941, n° 1)")
    void jobIdentityWithoutSecretReadIsRefused() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.LOWCODE_SECRET.wrapAsException("No secret secret-i1 is usable")));
        DataConnection c = designating("dl", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad());
        assertThatThrownBy(() -> connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("No secret secret-i1 is usable");
    }

    @Test
    @DisplayName("K2 : identité désignée NON projetée (introuvable, autre projet, source K3) → 400, jamais un run sans ticket")
    void unprojectedIdentityIsRefused() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = new DataConnection();
        c.setId("dl");
        c.setType(DataConnection.HDFS);
        c.setHost("nn.ad.acme.fr");
        c.setKerberosIdentityId("absente");
        assertThatThrownBy(() -> connections(secrets, c).resolve(new Tenant(), job("dl"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("kerberos_identity_id");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K2 : deux identités explicites → 400 ; explicite mêlée à une implicite → 400 « convert » ; la clé n'est pas lue")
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
                .as("deux connexions de LA MÊME identité : un run").isPresent();
    }

    @Test
    @DisplayName("K2 implicite : une connexion d'avant (kerberos_principal) garde son chemin — boundSecretData, ses KDC, AES par défaut")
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
    @DisplayName("K2 multi-realm : keytab de l'AD vers le HDFS du realm GÉRÉ (confiance KG3) — deux realms, [domain_realm] vers le géré, capaths, sortie vers le KDC géré")
    void adIdentityReadsTheManagedRealmThroughTheTrust() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), eq("keytab"), eq("AD.ACME.FR"))).thenReturn(Mono.just("S0VZVEFC"));
        DataConnection c = designating("lac", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad(), managedRealm());
        c.setHost("nn.equipe-data.svc.cluster.local");
        c.setKerberosServicePrincipal("nn/nn.equipe-data.svc.cluster.local@ACME.GRAAL");
        KerberosConnections.Resolved v = connections(secrets, c).resolve(new Tenant(), job("lac"), TemplateModels.jobRun())
                .block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.krb5Conf()).contains("default_realm = AD.ACME.FR",
                "[realms]\n  AD.ACME.FR = {\n    kdc = dc1.ad.acme.fr\n    kdc = dc2.ad.acme.fr:88\n  }\n  ACME.GRAAL = {\n    kdc = " + KDC + "\n  }\n",
                "nn.equipe-data.svc.cluster.local = ACME.GRAAL", "[capaths]\n  AD.ACME.FR = {\n    ACME.GRAAL = .\n  }");
        assertThat(v.egress()).as("la sortie vers les pods du KDC géré").containsEntry("namespace", "tenant-acme").containsEntry("ports", List.of(8888));
        assertThat(v.namenodePrincipal()).isEqualTo("nn/nn.equipe-data.svc.cluster.local@ACME.GRAAL");
        // Egress du run : les KDC de l'AD par la politique des realms déclarés, rien du KDC géré par là.
        graal.systems.system.RunConnections.Destinations d = graal.systems.system.RunConnections.of(List.of(c));
        assertThat(d.realmKdcs()).containsExactly("dc1.ad.acme.fr:88", "dc2.ad.acme.fr:88");
        assertThat(d.hostPorts()).noneMatch(h -> h.contains("dc1") || h.contains("kdc-abc"));
    }

    @Test
    @DisplayName("K2 multi-realm : un service d'un realm DÉCLARÉ (pas celui de l'identité) ajoute son realm, ses KDC (realmKdcs) et ses domain_realm")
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
    @DisplayName("K2 managed : une identité managed passe par runIdentity (inchangé), aucun KDC de realm déclaré à ouvrir")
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
    @DisplayName("K2 : le kvno observé dans la keytab d'une identité est écrit À PART s'il a changé ; un échec est ignoré, le run part")
    @SuppressWarnings("unchecked")
    void observedKvnoIsWrittenApart() {
        byte[] root = new byte[32];
        new java.security.SecureRandom().nextBytes(root);
        byte[] keytab = graal.systems.system.KdcKeys.keytab(java.util.HexFormat.of().formatHex(root), "AD.ACME.FR", "svc-graal", 7);
        String b64 = java.util.Base64.getEncoder().encodeToString(keytab);
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.kerberosSecret(any(), any(), any(), any(), any())).thenReturn(Mono.just(b64));
        graal.systems.system.adapter.KerberosIdentityRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.class);
        when(repo.recordObservation(any(), any(), Mockito.anyInt(), any(), any())).thenReturn(Mono.error(new IllegalStateException("base absente")));
        ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(repo);
        graal.systems.system.KerberosIdentity i = identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad");
        i.setKvno(6);
        KerberosConnections kc = connections(secrets, designating("dl", i, ad()));
        kc.setIdentities(provider);
        Tenant tenant = new Tenant();
        tenant.setId("t-1");
        assertThat(kc.resolve(tenant, job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5))).as("échec ignoré").isPresent();
        Mockito.verify(repo).recordObservation(eq("t-1"), eq("i1"), eq(7), eq(List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96")), any());
        // Inchangé : rien n'est écrit.
        Mockito.reset(repo);
        i.setKvno(7);
        i.setEnctypesObserved(List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96"));
        assertThat(kc.resolve(tenant, job("dl"), TemplateModels.jobRun()).block(Duration.ofSeconds(5))).isPresent();
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("K2 test d'une connexion : la clé ouverte pour l'appelant ; mot de passe → GRAAL_KRB5_PASSWORD, jamais kerberosSecret")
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

    // --- ADR 0114, lot K3 : la keytab (ou les jetons) d'un Secret du cluster du client ---------------------------------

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
    @DisplayName("K3 keytab : sur une infrastructure NON fiable, rien n'est lu (ni coffre ni Secret), aucune clé au Secret du run ; krb5.conf et KDC du realm")
    void clusterKeytabOnAnUntrustedInfrastructure() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = designating("dl", inCluster("i3", "keytab"), ad());
        KerberosConnections kc = placed(connections(secrets, c), 0);
        KerberosConnections.Resolved v = kc.resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "equipe-client", false)).block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.inCluster()).isTrue();
        assertThat(v.delegationTokens()).isFalse();
        assertThat(v.keytab()).as("aucune clé au Secret du run").isNull();
        assertThat(v.principal()).isEqualTo("svc-graal@AD.ACME.FR");
        assertThat(v.krb5Conf()).contains("default_realm = AD.ACME.FR", "kdc = dc1.ad.acme.fr");
        assertThat(v.model()).containsEntry("clusterSecret", java.util.Map.of("name", "svc-graal-keytab", "key", "svc-graal.keytab"))
                .doesNotContainKey("delegationTokens").doesNotContainKey("password");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3 lieu : le run part sur l'infrastructure de l'identité seule ; namespace partagé avec une autre, des runs, sans namespace : 400")
    void clusterSecretPlacement() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        DataConnection c = designating("dl", inCluster("i3", "keytab"), ad());
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-b"), Optional.empty(),
                infrastructure("infra-b", "graal-run", true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("infra-c only");
        assertThatThrownBy(() -> placed(connections(secrets, c), 1).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "equipe-client", false)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("1 other infrastructure(s) of the tenant");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "graal-run", true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("run namespace of the platform");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", null, true)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("no namespace of its own");
        graal.systems.system.Infrastructure shared = infrastructure("infra-c", "equipe-client", true);
        shared.setType("public");
        assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(), shared).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("shared between tenants");
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3 non fiable : une keytab qui PART de graal (coffre, password) est refusée AVANT toute lecture (INFRASTRUCTURE_NOT_TRUSTED)")
    void aKeytabThatLeavesGraalIsRefusedOnAnUntrustedInfrastructure() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        for (DataConnection c : List.of(designating("dl", identity("i1", "keytab", "svc-graal@AD.ACME.FR", "realm-ad"), ad()),
                designating("dl", identity("i2", "password", "svc-graal@AD.ACME.FR", "realm-ad"), ad()), hdfs("dl", "graal-svc@EXAMPLE.COM"))) {
            assertThatThrownBy(() -> placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                    infrastructure("infra-c", "equipe-client", false)).block())
                    .isInstanceOf(InternalException.class).hasMessageContaining("INFRASTRUCTURE_NOT_TRUSTED")
                    .hasMessageContaining("the Kerberos keytab of a data connection");
        }
        Mockito.verifyNoInteractions(secrets);
    }

    @Test
    @DisplayName("K3b jetons : hdfs seulement, ni krb5.conf ni sortie vers un KDC ; une autre connexion → 400")
    void delegationTokens() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        graal.systems.system.KerberosIdentity tokens = inCluster("i4", "delegation-token");
        DataConnection c = designating("dl", tokens, ad());
        c.setKerberosKdcs(List.of());
        c.setKerberosServicePrincipal("nn/nn.ad.acme.fr@AD.ACME.FR");
        KerberosConnections.Resolved v = placed(connections(secrets, c), 0).resolve(new Tenant(), job("dl"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "equipe-client", false)).block(Duration.ofSeconds(5)).orElseThrow();
        assertThat(v.delegationTokens()).isTrue();
        assertThat(v.krb5Conf()).as("[libdefaults] seul : le realm par défaut que l'UGI exige, AUCUN KDC")
                .contains("default_realm = AD.ACME.FR").doesNotContain("[realms]").doesNotContainPattern("(?m)^\\s*kdc\\s*=");
        assertThat(v.keytab()).isNull();
        assertThat(v.egress()).isNull();
        assertThat(v.namenodes()).containsExactly("hdfs://nn.ad.acme.fr:8020");
        assertThat(v.model()).containsEntry("delegationTokens", true).containsKey("krb5Conf");

        DataConnection hms = designating("hms", tokens, ad());
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setKerberosKdcs(List.of());
        assertThatThrownBy(() -> placed(connections(secrets, c, hms), 0).resolve(new Tenant(), job("dl", "hms"), runOn("infra-c"), Optional.empty(),
                infrastructure("infra-c", "equipe-client", false)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("hdfs connections only");
        Mockito.verifyNoInteractions(secrets);
    }
}
