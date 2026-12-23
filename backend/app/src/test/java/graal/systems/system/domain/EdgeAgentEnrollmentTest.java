package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Device;
import graal.systems.system.DeviceModes;
import graal.systems.system.Enrollment;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/** {@code DeviceManager#enrollAgent} (ADR 0085 §7): same rules as ADR 0027, device in agent mode. */
class EdgeAgentEnrollmentTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");

    DeviceRepositoryAdapter devices;
    EnrollmentRepositoryAdapter enrollments;
    QuotaManagerInputPort quotas;
    RbacService rbac;
    DeviceManager manager;
    final Tenant tenant = new Tenant();
    PublicKey key;

    @BeforeEach
    void setUp() throws Exception {
        this.tenant.setId("tenant-a");
        this.devices = Mockito.mock(DeviceRepositoryAdapter.class);
        this.enrollments = Mockito.mock(EnrollmentRepositoryAdapter.class);
        this.quotas = Mockito.mock(QuotaManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        Mockito.when(search.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.quotas.incrementOrDecrementValueForQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(1));
        Mockito.when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.devices.createDevice(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        Mockito.when(this.enrollments.consumeEnrollment(this.tenant, "enr-1")).thenReturn(Mono.just(true));
        Enrollment enrollment = new Enrollment();
        enrollment.setId("enr-1");
        enrollment.setDescription("Usine de Lyon");
        enrollment.setCreated(NOW.minusSeconds(3600));
        Mockito.when(this.enrollments.findEnrollmentById(this.tenant, "enr-1")).thenReturn(Mono.just(enrollment));
        this.manager = new DeviceManager(this.devices, this.enrollments, search, () -> NOW, this.quotas,
                Mockito.mock(TenantManagerInputPort.class), this.rbac, null, null);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        this.key = generator.generateKeyPair().getPublic();
    }

    @Test
    @DisplayName("the device starts in agent mode, untrusted, with the key from its CSR; code THEN enrollment consumed")
    void createsAnAgentDevice() {
        Mockito.when(this.quotas.canUpdateQuota(this.tenant, Quotas.DEVICES_MAX, 1)).thenReturn(Mono.just(Tuples.of(true, 0, 1, 10)));
        AtomicBoolean codeConsumed = new AtomicBoolean();

        Device device = this.manager.enrollAgent(this.tenant, "enr-1", this.key, "site-nord", "0.1.0",
                Mono.fromSupplier(() -> codeConsumed.getAndSet(true) || true)).block();

        assertThat(codeConsumed).isTrue();
        assertThat(DeviceModes.isAgent(device)).isTrue();
        assertThat(device.isTrusted()).isFalse();
        assertThat(device.getPublicKey()).isEqualTo(this.key);
        assertThat(device.getName()).as("the name entered by the admin (description) takes precedence over the hostname").isEqualTo("Usine de Lyon");
        assertThat(device.getProperties()).containsEntry("hostname", "site-nord");
        assertThat(device.getAgentVersion()).isEqualTo("0.1.0");
        assertThat(device.getOnline()).isFalse();
        Mockito.verify(this.enrollments).consumeEnrollment(this.tenant, "enr-1");
        ArgumentCaptor<Device> created = ArgumentCaptor.forClass(Device.class);
        Mockito.verify(this.devices).createDevice(eq(this.tenant), created.capture());
        assertThat(created.getValue().getPrivateKey()).as("the private key never leaves the box").isNull();
        Mockito.verify(this.rbac).assignForCurrentUser(eq(this.tenant), anyString(), anyString(), eq(device.getId()));
    }

    @Test
    @DisplayName("lot E4: metadata.name and metadata.location of POST /enrollments take precedence; with nothing from the admin, the hostname serves as fallback")
    void theAdministratorNamesAndPlacesTheDevice() {
        Mockito.when(this.quotas.canUpdateQuota(this.tenant, Quotas.DEVICES_MAX, 1)).thenReturn(Mono.just(Tuples.of(true, 0, 1, 10)));
        Enrollment declared = new Enrollment();
        declared.setId("enr-3");
        declared.setDescription("some free text");
        declared.setCreated(NOW.minusSeconds(60));
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("name", "Vénissieux substation");
        metadata.set("location", "Lyon, building B");
        metadata.set("country", "fr");
        declared.setMetadata(metadata);
        Mockito.when(this.enrollments.findEnrollmentById(this.tenant, "enr-3")).thenReturn(Mono.just(declared));
        Mockito.when(this.enrollments.consumeEnrollment(this.tenant, "enr-3")).thenReturn(Mono.just(true));

        Device device = this.manager.enrollAgent(this.tenant, "enr-3", this.key, "raspberrypi", "0.1.0", Mono.just(true)).block();
        assertThat(device.getName()).isEqualTo("Vénissieux substation");
        assertThat(device.getLocation()).isEqualTo("Lyon, building B");
        assertThat(device.getCountry()).isEqualTo("fr");
        assertThat(device.getProperties()).containsEntry("hostname", "raspberrypi");

        Enrollment bare = new Enrollment();
        bare.setId("enr-4");
        bare.setCreated(NOW.minusSeconds(60));
        Mockito.when(this.enrollments.findEnrollmentById(this.tenant, "enr-4")).thenReturn(Mono.just(bare));
        Mockito.when(this.enrollments.consumeEnrollment(this.tenant, "enr-4")).thenReturn(Mono.just(true));
        Device fallback = this.manager.enrollAgent(this.tenant, "enr-4", this.key, "raspberrypi", "0.1.0", Mono.just(true)).block();
        assertThat(fallback.getName()).as("fallback: the hostname").isEqualTo("raspberrypi");
        assertThat(fallback.getLocation()).isNull();
    }

    @Test
    @DisplayName("code already consumed (concurrency): refused, nothing is created, the enrollment remains")
    void aConsumedCodeCreatesNothing() {
        Mockito.when(this.quotas.canUpdateQuota(this.tenant, Quotas.DEVICES_MAX, 1)).thenReturn(Mono.just(Tuples.of(true, 0, 1, 10)));
        assertThatThrownBy(() -> this.manager.enrollAgent(this.tenant, "enr-1", this.key, null, null, Mono.just(false)).block())
                .hasMessageContaining("code consumed");
        Mockito.verify(this.enrollments, Mockito.never()).consumeEnrollment(any(), any());
        Mockito.verify(this.devices, Mockito.never()).createDevice(any(), any());
    }

    @Test
    @DisplayName("device quota reached: refused BEFORE consuming the code (it remains usable)")
    void quotaBeforeTheCode() {
        Mockito.when(this.quotas.canUpdateQuota(this.tenant, Quotas.DEVICES_MAX, 1)).thenReturn(Mono.just(Tuples.of(false, 10, 1, 10)));
        AtomicBoolean codeConsumed = new AtomicBoolean();
        assertThatThrownBy(() -> this.manager.enrollAgent(this.tenant, "enr-1", this.key, null, null,
                Mono.fromSupplier(() -> codeConsumed.getAndSet(true) || true)).block()).hasMessageContaining("devices");
        assertThat(codeConsumed).isFalse();
    }

    @Test
    @DisplayName("enrollment unknown or already used (through its PKCS#12): refused")
    void unknownEnrollment() {
        Mockito.when(this.enrollments.findEnrollmentById(this.tenant, "enr-2")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.enrollAgent(this.tenant, "enr-2", this.key, null, null, Mono.just(true)).block())
                .hasMessageContaining("ENROLLMENT_REFUSED").hasMessageContaining("unknown");
    }
}
