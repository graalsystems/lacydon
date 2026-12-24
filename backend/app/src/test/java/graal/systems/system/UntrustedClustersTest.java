package graal.systems.system;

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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of 2026-10-24 (ADR 0025): an UNTRUSTED infrastructure refuses, with an explicit code, the run
 * that would carry a platform or tenant secret; a trusted one, nothing changes.
 */
class UntrustedClustersTest {

    private static Infrastructure infrastructure(boolean trusted) {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setTrusted(trusted);
        return infrastructure;
    }

    private static Job job(Options options, String identityId) {
        Job job = new Job();
        job.setOptions(options);
        job.setIdentityId(identityId);
        return job;
    }

    @Test
    @DisplayName("untrusted: identity, file library, low-code, database migration -> INFRASTRUCTURE_NOT_TRUSTED, which says so")
    void anUntrustedInfrastructureRefusesWhatCarriesSecrets() {
        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(false), job(new BashOptions(), "identity-1")))
                .hasValueSatisfying(e -> {
                    assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_NOT_TRUSTED");
                    assertThat(e.getError().getMessage()).contains("inf-1").contains("the job identity");
                });

        Job withFile = job(new BashOptions(), null);
        withFile.setLibraries(List.of(new FileLibrary()));
        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(false), withFile))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("object storage keys"));

        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(false), job(new LowCodeOptions(), null))).isPresent();
        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(false), job(new DatabaseMigrationOptions(), null)))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("database migration password"));
    }

    @Test
    @DisplayName("untrusted, job without a secret: accepted; trusted: nothing changes; device and untrusted infra are tenant clusters")
    void otherwiseNothingIsRefused() {
        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(false), job(new BashOptions(), null))).isEmpty();
        assertThat(UntrustedClusters.infrastructureRunViolation(infrastructure(true), job(new BashOptions(), "identity-1"))).isEmpty();
        assertThat(UntrustedClusters.isUntrusted(new Device())).isTrue();
        assertThat(UntrustedClusters.isUntrusted(infrastructure(false))).isTrue();
        assertThat(UntrustedClusters.isUntrusted(infrastructure(true))).isFalse();
    }

    /** ADR 0114, lot K3 (amends ADR 0088 §4): only a Kerberos key that LEAVES graal is retained. */
    @Test
    @DisplayName("K3: vault keytab, password, managed KDC, earlier connection LEAVE graal; a Secret of the client's cluster (cluster-secret) does not")
    void onlyAKeytabThatLeavesGraalIsWithheld() {
        for (String source : List.of(KerberosIdentity.KEYTAB, KerberosIdentity.PASSWORD, KerberosIdentity.MANAGED)) {
            assertThat(UntrustedClusters.keytabLeavesGraal(designating(source, null))).as(source).isTrue();
        }
        assertThat(UntrustedClusters.keytabLeavesGraal(designating(KerberosIdentity.CLUSTER_SECRET, KerberosIdentity.CONTENT_KEYTAB))).isFalse();
        assertThat(UntrustedClusters.keytabLeavesGraal(designating(KerberosIdentity.CLUSTER_SECRET, KerberosIdentity.CONTENT_DELEGATION_TOKEN))).isFalse();
        DataConnection before = new DataConnection();
        before.setType(DataConnection.HDFS);
        before.setKerberosPrincipal("svc@AD.ACME.FR");
        assertThat(UntrustedClusters.keytabLeavesGraal(before)).as("earlier connection (kerberos_principal)").isTrue();
        DataConnection unprojected = new DataConnection();
        unprojected.setType(DataConnection.HDFS);
        unprojected.setKerberosIdentityId("i-x");
        assertThat(UntrustedClusters.keytabLeavesGraal(unprojected)).as("not projected: kept").isTrue();
        DataConnection plain = new DataConnection();
        plain.setType(DataConnection.HDFS);
        assertThat(UntrustedClusters.keytabLeavesGraal(plain)).as("without Kerberos").isFalse();
    }

    private static DataConnection designating(String source, String content) {
        KerberosIdentity identity = new KerberosIdentity();
        identity.setId("i-1");
        identity.setSource(source);
        identity.setContent(content);
        DataConnection c = new DataConnection();
        c.setType(DataConnection.HDFS);
        c.setKerberosIdentityId("i-1");
        c.setKerberosPrincipal("svc@AD.ACME.FR");
        c.setKerberosProjection(new KerberosProjection(identity, null, List.of()));
        return c;
    }
}
