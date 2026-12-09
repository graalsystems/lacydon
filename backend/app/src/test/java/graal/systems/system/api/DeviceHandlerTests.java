package graal.systems.system.api;

import graal.systems.core.SignatureAuthenticationToken;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.errors.MalformedBodyWebExceptionHandler;
import graal.systems.app.testing.TestAuthentication;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.ApiConfiguration;
import graal.systems.system.Device;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.rest.SharedRestConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.mockito.Mockito.when;

@AutoConfigureWebTestClient
@Import({TestAuthentication.class, MalformedBodyWebExceptionHandler.class})
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class DeviceHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private ObjectMapper objectMapper;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.deviceManagerInputPort);
        this.tenant = new Tenant();
        this.tenant.setId("my-id");
        this.tenant.setName("my-name");
        this.tenant.setDescription("my-description");
        Metadata metadata = new Metadata();
        metadata.set("secret", "nooo");
        this.tenant.setMetadata(metadata);
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.deviceManagerInputPort);
    }

    private String getBase() {
        return Constants.V1;
    }

    @Test
    @DisplayName("Find all devices, as JSON, with only public informations")
    public void findDevices_json() {

        // Given
        Pageable pageRequest = PageRequest.of(Integer.parseInt(SharedRestConstants.DEFAULT_PAGE_PARAMETER_VALUE), Integer.parseInt(SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE));

        Device device = new Device();
        device.setId("my-id");
        device.setName("my-name");
        Metadata deviceMetadata = new Metadata();
        deviceMetadata.set("hint", "example");
        device.setMetadata(deviceMetadata);
        when(this.deviceManagerInputPort.findDevices(Mockito.eq(this.tenant), Mockito.eq(pageRequest), Mockito.isNull())).thenReturn(Mono.just(new PageImpl<>(List.of(device))));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .mutateWith(TestAuthentication.as(new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, null, jwtBuilder().issuer("http://host/realms/other").build(), null, false, "")))
                .get()
                .uri(getBase() + "/devices")
                .accept(Constants.DATA_DEVICE)
                .exchange();

        // Then
        actions
                .expectStatus()
                .isOk()
                .expectHeader().contentType(Constants.DATA_DEVICE)
                .expectBody()
                .consumeWith(System.out::println)
                .jsonPath("$.content.[0].id").isEqualTo("my-id")
                .jsonPath("$.content.[0].name").isEqualTo("my-name")
                .jsonPath("$.content.[0].metadata").doesNotExist()
                .jsonPath("$.content.[0].mode").isEqualTo("kubeconfig")
                .jsonPath("$.content.[0].target").doesNotExist();
        Mockito.verify(this.deviceManagerInputPort).findDevices(this.tenant, pageRequest, null);
    }

    private Pageable defaultPage() {
        return PageRequest.of(Integer.parseInt(SharedRestConstants.DEFAULT_PAGE_PARAMETER_VALUE), Integer.parseInt(SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE));
    }

    private WebTestClient.ResponseSpec listDevices(String query) {
        InternalAuthentication user = new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, null, jwtBuilder().issuer("http://host/realms/other").build(), null, false, "");
        return this.webTestClient.mutateWith(TestAuthentication.as(user)).get().uri(getBase() + "/devices" + query).accept(Constants.DATA_DEVICE).exchange();
    }

    @Test
    @DisplayName("lot E4 : ?online=true passe au gestionnaire ; un device agent rend mode=agent, sans sa cible")
    public void findDevices_onlineTrue() {
        Device device = new Device();
        device.setId("agent-1");
        device.setTarget(graal.systems.system.DeviceModes.agentTarget());
        device.setOnline(true);
        when(this.deviceManagerInputPort.findDevices(Mockito.eq(this.tenant), Mockito.eq(defaultPage()), Mockito.eq(Boolean.TRUE))).thenReturn(Mono.just(new PageImpl<>(List.of(device))));
        listDevices("?online=true").expectStatus().isOk().expectBody()
                .jsonPath("$.content.[0].id").isEqualTo("agent-1")
                .jsonPath("$.content.[0].mode").isEqualTo("agent")
                .jsonPath("$.content.[0].online").isEqualTo(true)
                .jsonPath("$.content.[0].target").doesNotExist();
        Mockito.verify(this.deviceManagerInputPort).findDevices(this.tenant, defaultPage(), Boolean.TRUE);
    }

    @Test
    @DisplayName("lot E4 : ?online=false passe au gestionnaire")
    public void findDevices_onlineFalse() {
        when(this.deviceManagerInputPort.findDevices(Mockito.eq(this.tenant), Mockito.eq(defaultPage()), Mockito.eq(Boolean.FALSE))).thenReturn(Mono.just(new PageImpl<>(List.<Device>of())));
        listDevices("?online=false").expectStatus().isOk().expectBody().jsonPath("$.content").isEmpty();
        Mockito.verify(this.deviceManagerInputPort).findDevices(this.tenant, defaultPage(), Boolean.FALSE);
    }

    @Test
    @DisplayName("lot E4 : ?online=peut-etre → 400 INVALID_DEFINITION, le gestionnaire n'est pas appelé")
    public void findDevices_onlineInvalid() {
        listDevices("?online=peut-etre").expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("Update name a device by id, as JSON")
    public void updateDeviceByIdForName_json() {

        // Given
        Device device = new Device();
        device.setId("device1");
        device.setName("XXXXXXX");
        Metadata deviceMetadata = new Metadata();
        deviceMetadata.set("hint", "example");
        device.setMetadata(deviceMetadata);

        Device newDevice = new Device();
        newDevice.setId("device1");
        newDevice.setName("new name 1");
        Metadata newDeviceMetadata = new Metadata();
        newDeviceMetadata.set("hint", "example");
        newDevice.setMetadata(newDeviceMetadata);

        when(this.deviceManagerInputPort.findDeviceById(this.tenant, "device1")).thenReturn(Mono.just(device));
        when(this.deviceManagerInputPort.updateDevice(this.tenant, device, newDevice)).thenReturn(Mono.just(newDevice));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/devices/device1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DEVICE)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":"new name 1",
                                "path":"/name"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_DEVICE)
                .expectBody()
                // Un appelant NON admin : metadata n'est pas dans la vue Public (DeviceMixin).
                .jsonPath("$.metadata").doesNotExist()
                .json("""
                        {
                            "created":null,
                            "description":null,
                            "id":"device1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.deviceManagerInputPort).findDeviceById(this.tenant, "device1");
        Mockito.verify(this.deviceManagerInputPort).updateDevice(this.tenant, device, newDevice);
    }

    @Test
    @DisplayName("Update allowed instance types a device by id, as JSON")
    public void updateDeviceByIdForAllowedInstanceYypes_json() {

        // Given
        Device device = new Device();
        device.setId("device1");

        Device newDevice = new Device();
        newDevice.setId("device1");
        newDevice.setAllowedInstanceTypes(List.of("Standard_Development_D0_v1", "Standard_Development_D1_v1"));
        KubernetesTarget target = new KubernetesTarget();
        target.setMode("kubeconfig");
        target.setContext("XXX");
        target.setSubtype("baremetal");
        target.setKubeconfig("base64:XXX");
        // Le corps du PATCH porte `"namespace": "default"` : ignoré jusqu'au 2026-10-23, il est désormais lu
        // (KubernetesTarget#namespace, le namespace d'exécution de la cible).
        target.setNamespace("default");
        newDevice.setTarget(target);

        when(this.deviceManagerInputPort.findDeviceById(this.tenant, "device1")).thenReturn(Mono.just(device));
        when(this.deviceManagerInputPort.updateDevice(this.tenant, device, newDevice)).thenReturn(Mono.just(newDevice));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/devices/device1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DEVICE)
                .bodyValue("""
                        [  
                            {
                             "op":"add",
                             "value":{
                               "namespace": "default",
                               "mode": "kubeconfig",
                               "type": "kubernetes",
                               "subtype": "baremetal",
                               "kubeconfig": "base64:XXX",
                               "context": "XXX"
                             },
                             "path":"/target"
                            },
                            {
                                "op":"add",
                                "value":[
                                    "Standard_Development_D0_v1",
                                    "Standard_Development_D1_v1"
                                ],
                                "path":"/allowed_instance_types"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_DEVICE)
                .expectBody()
                // Un appelant NON admin : target (et son kubeconfig) est en vue Internal (DeviceMixin).
                .jsonPath("$.target").doesNotExist()
                .json("""
                        {
                            "allowed_instance_types":[
                                    "Standard_Development_D0_v1",
                                    "Standard_Development_D1_v1"
                            ],
                            "id":"device1"
                        }
                        """);
        Mockito.verify(this.deviceManagerInputPort).findDeviceById(this.tenant, "device1");
        Mockito.verify(this.deviceManagerInputPort).updateDevice(this.tenant, device, newDevice);
    }

    @Test
    @DisplayName("PATCH d'un device au JSON cassé → 400 MALFORMED_BODY, pas 500, et le corps n'est pas recopié")
    public void updateDeviceWithMalformedJson_is400() {
        Device device = new Device();
        device.setId("device1");
        when(this.deviceManagerInputPort.findDeviceById(this.tenant, "device1")).thenReturn(Mono.just(device));

        this.webTestClient
                .patch()
                .uri(getBase() + "/devices/device1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DEVICE)
                .bodyValue("[ {\"op\":\"add\", \"value\":\"{\n  \"secret-a-ne-pas-recopier\": 1 }, \"path\":\"/target\"} ]")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.code").isEqualTo(MalformedBodyWebExceptionHandler.CODE)
                .consumeWith(r -> org.assertj.core.api.Assertions.assertThat(new String(r.getResponseBody()))
                        .doesNotContain("secret-a-ne-pas-recopier"));
        Mockito.verify(this.deviceManagerInputPort).findDeviceById(this.tenant, "device1");
    }

    @Test
    @DisplayName("dette 40 (14), de bout en bout : un PATCH SIGNÉ dont le corps n'est pas celui de l'empreinte → refusé, rien d'écrit ; le bon corps passe")
    public void signedPatchWithAnotherBody_isRefused() {
        Device device = new Device();
        device.setId("device1");
        device.setName("avant");
        Device renamed = new Device();
        renamed.setId("device1");
        renamed.setName("signé");
        when(this.deviceManagerInputPort.findDeviceById(this.tenant, "device1")).thenReturn(Mono.just(device));
        when(this.deviceManagerInputPort.updateDevice(Mockito.eq(this.tenant), Mockito.eq(device), Mockito.any())).thenReturn(Mono.just(renamed));
        String signed = "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"signé\"}]";
        String substituted = "[{\"op\":\"add\",\"path\":\"/target\",\"value\":{\"kubeconfig\":\"autre-cluster\"}}]";
        String digest = SignatureAuthenticationToken.sha256Hex(signed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.function.Supplier<SignatureAuthenticationToken> token = () ->
                new SignatureAuthenticationToken("c2ln", "PATCH", "/api/v1/devices/device1", "t", "1", "nonce-0000000000000001", digest);

        this.webTestClient.mutateWith(TestAuthentication.as(token.get()))
                .patch().uri(getBase() + "/devices/device1")
                .contentType(Constants.DATA_PATCH).accept(Constants.DATA_DEVICE)
                .bodyValue(substituted)
                .exchange()
                .expectStatus().is4xxClientError()
                .expectBody().jsonPath("$.code").isEqualTo("INVALID_SIGNATURE");
        Mockito.verify(this.deviceManagerInputPort, Mockito.never()).updateDevice(Mockito.any(), Mockito.any(), Mockito.any());

        Mockito.reset(this.tenantWebArgumentResolver);
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
        this.webTestClient.mutateWith(TestAuthentication.as(token.get()))
                .patch().uri(getBase() + "/devices/device1")
                .contentType(Constants.DATA_PATCH).accept(Constants.DATA_DEVICE)
                .bodyValue(signed)
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.name").isEqualTo("signé");
        Mockito.verify(this.deviceManagerInputPort, Mockito.times(2)).findDeviceById(this.tenant, "device1");
        Mockito.verify(this.deviceManagerInputPort).updateDevice(Mockito.eq(this.tenant), Mockito.eq(device), Mockito.any());
    }
}
