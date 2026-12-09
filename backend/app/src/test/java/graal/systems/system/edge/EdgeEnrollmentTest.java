package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.Device;
import graal.systems.system.DeviceModes;
import graal.systems.system.Enrollment;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/** L'enrôlement edge par code et CSR (ADR 0085 §7, protocole v1 §7). */
class EdgeEnrollmentTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");

    final KeyPair platform = EdgeTestKeys.p256();
    final EdgeKeys keys = EdgeKeys.of(this.platform.getPrivate());
    EdgeStore store;
    DeviceManagerInputPort devices;
    TenantManagerInputPort tenants;
    EdgeEnrollment enrollment;
    final Tenant tenant = new Tenant();

    @BeforeEach
    void setUp() {
        this.tenant.setId("tenant-a");
        this.store = Mockito.mock(EdgeStore.class);
        this.devices = Mockito.mock(DeviceManagerInputPort.class);
        this.tenants = Mockito.mock(TenantManagerInputPort.class);
        Mockito.when(this.tenants.findTenantById("tenant-a")).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.store.saveCode(anyString(), anyString(), anyString(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.store.consumeCode(anyString(), any())).thenReturn(Mono.just(true));
        this.enrollment = new EdgeEnrollment(EdgeSettings.defaults(), this.keys, this.store, this.devices, this.tenants, () -> NOW);
    }

    private byte[] body(String code, String csr) {
        return EdgeJson.write(Map.of("code", code, "csr", csr, "name", "site-nord", "agent_version", "0.1.0"));
    }

    private static void assertRefused(Throwable e) {
        assertThat(e).isInstanceOf(InternalException.class);
        InternalException internal = (InternalException) e;
        assertThat(internal.getError().getCode()).isEqualTo("ENROLLMENT_REFUSED");
        // Opaque pour l'appelant anonyme : la raison est au journal, pas dans la réponse.
        assertThat(internal.getError().getMessage()).isEqualTo("Enrollment refused");
    }

    @Test
    @DisplayName("POST /enrollments : un code XXXX-XXXX sans ambiguïté, sa commande d'installation, l'EMPREINTE seule en base, 24 h")
    void issueCode() {
        Enrollment e = new Enrollment();
        e.setId("enr-1");
        Enrollment issued = this.enrollment.issueCode(this.tenant, e).block();

        assertThat(issued.getCode()).matches("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}");
        assertThat(issued.getInstallCommand())
                .isEqualTo("curl -fsSL https://api.graal.example/api/v1/edge/install.sh | sudo sh -s -- --code " + issued.getCode());
        ArgumentCaptor<String> digest = ArgumentCaptor.forClass(String.class);
        Mockito.verify(this.store).saveCode(digest.capture(), eq("tenant-a"), eq("enr-1"), eq(NOW.plus(Duration.ofHours(24))), eq(NOW));
        assertThat(digest.getValue()).as("jamais le code en clair").doesNotContain(issued.getCode().replace("-", ""))
                .isEqualTo(this.keys.codeDigest(issued.getCode().replace("-", "")));
    }

    @Test
    @DisplayName("mode agent coupé : POST /enrollments sans code, /edge/enroll en 501")
    void disabled() {
        EdgeEnrollment off = new EdgeEnrollment(EdgeSettings.defaults(), EdgeKeys.disabled("test"), this.store, this.devices, this.tenants, () -> NOW);
        Enrollment e = new Enrollment();
        e.setId("enr-1");
        assertThat(off.issueCode(this.tenant, e).block().getCode()).isNull();
        assertThatThrownBy(() -> off.enroll(body("ABCD-EFGH", "x")).block()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("enrôlement valide : la clé de la CSR, le code consommé par enrollAgent, la réponse du §7")
    void validEnrollment() {
        KeyPair device = EdgeTestKeys.p256();
        String digest = this.keys.codeDigest("ABCDEFGH");
        Mockito.when(this.store.findCode(digest)).thenReturn(Mono.just(new EdgeStore.Code("tenant-a", "enr-1", NOW.plusSeconds(60))));
        Device created = EdgeTestKeys.agentDevice("dev-1", device);
        Mockito.when(this.devices.enrollAgent(eq(this.tenant), eq("enr-1"), any(PublicKey.class), eq("site-nord"), eq("0.1.0"), any()))
                .thenReturn(Mono.just(created));

        Map<String, Object> response = this.enrollment.enroll(body("abcd-efgh", EdgeTestKeys.csr(device, device.getPrivate()))).block();

        ArgumentCaptor<PublicKey> key = ArgumentCaptor.forClass(PublicKey.class);
        Mockito.verify(this.devices).enrollAgent(eq(this.tenant), eq("enr-1"), key.capture(), any(), any(), any());
        assertThat(EdgeCrypto.kid(key.getValue())).isEqualTo(EdgeCrypto.kid(device.getPublic()));
        assertThat(response).containsEntry("device_id", "dev-1").containsEntry("tenant", "tenant-a")
                .containsEntry("platform_kid", this.keys.kid()).containsEntry("platform_public_key", this.keys.publicKeyPem());
        assertThat(response.get("mqtt")).isEqualTo(Map.of("url", "wss://api.graal.example/mqtt",
                "topic_cmd", "graal/v1/tenant-a/dev-1/cmd", "topic_evt", "graal/v1/tenant-a/dev-1/evt", "username", "dev-1"));
    }

    @Test
    @DisplayName("code échu : refusé (opaque), aucun device")
    void expiredCode() {
        KeyPair device = EdgeTestKeys.p256();
        Mockito.when(this.store.findCode(this.keys.codeDigest("ABCDEFGH")))
                .thenReturn(Mono.just(new EdgeStore.Code("tenant-a", "enr-1", NOW.minusSeconds(1))));
        assertThatThrownBy(() -> this.enrollment.enroll(body("ABCD-EFGH", EdgeTestKeys.csr(device, device.getPrivate()))).block())
                .satisfies(EdgeEnrollmentTest::assertRefused);
        Mockito.verifyNoInteractions(this.devices);
    }

    @Test
    @DisplayName("code déjà utilisé (ou inconnu) : refusé, aucun device")
    void reusedCode() {
        KeyPair device = EdgeTestKeys.p256();
        Mockito.when(this.store.findCode(anyString())).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.enrollment.enroll(body("ABCD-EFGH", EdgeTestKeys.csr(device, device.getPrivate()))).block())
                .satisfies(EdgeEnrollmentTest::assertRefused);
        Mockito.verifyNoInteractions(this.devices);
    }

    @Test
    @DisplayName("consommé par une requête concurrente entre la lecture et la création : refusé (enrollAgent le dit)")
    void concurrentlyConsumed() {
        KeyPair device = EdgeTestKeys.p256();
        Mockito.when(this.store.findCode(anyString())).thenReturn(Mono.just(new EdgeStore.Code("tenant-a", "enr-1", NOW.plusSeconds(60))));
        Mockito.when(this.devices.enrollAgent(any(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("code consumed by a concurrent request")));
        assertThatThrownBy(() -> this.enrollment.enroll(body("ABCD-EFGH", EdgeTestKeys.csr(device, device.getPrivate()))).block())
                .satisfies(EdgeEnrollmentTest::assertRefused);
    }

    @Test
    @DisplayName("CSR pas en P-256 : refusée avant même de lire le code")
    void csrNotP256() {
        KeyPair p384 = EdgeTestKeys.ec("secp384r1");
        assertThatThrownBy(() -> this.enrollment.enroll(body("ABCD-EFGH", EdgeTestKeys.csr(p384, p384.getPrivate()))).block())
                .satisfies(EdgeEnrollmentTest::assertRefused);
        Mockito.verify(this.store, Mockito.never()).findCode(anyString());
    }

    @Test
    @DisplayName("CSR sans preuve de possession (signée par une autre clé) : refusée")
    void csrWithoutProofOfPossession() {
        KeyPair device = EdgeTestKeys.p256();
        KeyPair attacker = EdgeTestKeys.p256();
        assertThatThrownBy(() -> this.enrollment.enroll(body("ABCD-EFGH", EdgeTestKeys.csr(device, attacker.getPrivate()))).block())
                .satisfies(EdgeEnrollmentTest::assertRefused);
        Mockito.verifyNoInteractions(this.devices);
    }

    @Test
    @DisplayName("corps illisible, code mal formé, CSR illisible : refusés")
    void badBodies() {
        KeyPair device = EdgeTestKeys.p256();
        for (byte[] body : List.of("pas du json".getBytes(), new byte[0], body("1234", EdgeTestKeys.csr(device, device.getPrivate())),
                body("ABCD-EFGH", "-----BEGIN CERTIFICATE REQUEST-----\nAAAA\n-----END CERTIFICATE REQUEST-----"))) {
            assertThatThrownBy(() -> this.enrollment.enroll(body).block()).satisfies(EdgeEnrollmentTest::assertRefused);
        }
        Mockito.verifyNoInteractions(this.devices);
    }

    @Test
    @DisplayName("normalisation : casse, tiret, ambiguïtés exclues (I, O, 0, 1)")
    void normalization() {
        assertThat(EdgeEnrollment.normalize(" abcd-efgh ")).hasValue("ABCDEFGH");
        assertThat(EdgeEnrollment.normalize("ABCD-EFG1")).isEmpty();
        assertThat(EdgeEnrollment.normalize("ABCD-EFGO")).isEmpty();
        assertThat(EdgeEnrollment.normalize(null)).isEmpty();
        assertThat(DeviceModes.isAgent(DeviceModes.agentTarget())).isTrue();
    }
}
