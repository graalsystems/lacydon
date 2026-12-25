package graal.systems.system.api;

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

import graal.systems.system.ApiConfiguration;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.rest.SharedRestConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class DatawarehouseHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.dataWarehouseManagerInputPort, this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.dataWarehouseManagerInputPort, this.tenantWebArgumentResolver, this.dataWarehouseManagerInputPort);
    }

    @Test
    @DisplayName("Update a data warehouse by id, as JSON")
    public void updateDataWarehouseById_json() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse1");
        dataWarehouse.setName("XXXXXXX");
        Metadata dataWarehouseMetadata = new Metadata();
        dataWarehouseMetadata.set("hint", "example");
        dataWarehouse.setMetadata(dataWarehouseMetadata);

        DataWarehouse newDataWarehouse = new DataWarehouse();
        newDataWarehouse.setId("dataWarehouse1");
        newDataWarehouse.setName("new name 1");
        Metadata newDataWarehouseMetadata = new Metadata();
        newDataWarehouseMetadata.set("hint", "example");
        newDataWarehouse.setMetadata(newDataWarehouseMetadata);

        when(this.dataWarehouseManagerInputPort.findDataWarehouseById(this.tenant, "dataWarehouse1")).thenReturn(Mono.just(dataWarehouse));
        when(this.dataWarehouseManagerInputPort.updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse)).thenReturn(Mono.just(newDataWarehouse));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/datawarehouses/dataWarehouse1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DATAWAREHOUSE)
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
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"dataWarehouse1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehouseById(this.tenant, "dataWarehouse1");
        Mockito.verify(this.dataWarehouseManagerInputPort).updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse);
    }

    @Test
    @DisplayName("Update a data warehouse with replace method by id, as JSON")
    public void updateDataWarehouseById_replace_json() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse1");
        dataWarehouse.setName("new name 1");
        Metadata dataWarehouseMetadata = new Metadata();
        dataWarehouseMetadata.set("hint", "example");
        dataWarehouse.setMetadata(dataWarehouseMetadata);

        DataWarehouse newDataWarehouse = new DataWarehouse();
        newDataWarehouse.setId("dataWarehouse1");
        newDataWarehouse.setName("new name 1");
        Metadata newDataWarehouseMetadata = new Metadata();
        newDataWarehouseMetadata.set("hint", "example");
        newDataWarehouse.setMetadata(newDataWarehouseMetadata);
        newDataWarehouse.setDescription("new description 1");

        when(this.dataWarehouseManagerInputPort.findDataWarehouseById(this.tenant, "dataWarehouse1")).thenReturn(Mono.just(dataWarehouse));
        when(this.dataWarehouseManagerInputPort.updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse)).thenReturn(Mono.just(newDataWarehouse));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/datawarehouses/dataWarehouse1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DATAWAREHOUSE)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":"new description 1",
                                "path":"/description"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"dataWarehouse1",
                            "name":"new name 1",
                            "description":"new description 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehouseById(this.tenant, "dataWarehouse1");
        Mockito.verify(this.dataWarehouseManagerInputPort).updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse);
    }

    @Test
    @DisplayName("Update a data warehouse with add method by id, as JSON")
    public void updateDataWarehouseById_add_json() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse1");
        dataWarehouse.setName("new name 1");
        Metadata dataWarehouseMetadata = new Metadata();
        dataWarehouseMetadata.set("hint", "example");
        dataWarehouse.setMetadata(dataWarehouseMetadata);

        DataWarehouse newDataWarehouse = new DataWarehouse();
        newDataWarehouse.setId("dataWarehouse1");
        newDataWarehouse.setName("new name 1");
        Metadata newDataWarehouseMetadata = new Metadata();
        newDataWarehouseMetadata.set("hint", "example");
        newDataWarehouse.setMetadata(newDataWarehouseMetadata);
        newDataWarehouse.setDescription("new description 1");

        when(this.dataWarehouseManagerInputPort.findDataWarehouseById(this.tenant, "dataWarehouse1")).thenReturn(Mono.just(dataWarehouse));
        when(this.dataWarehouseManagerInputPort.updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse)).thenReturn(Mono.just(newDataWarehouse));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/datawarehouses/dataWarehouse1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_DATAWAREHOUSE)
                .bodyValue("""
                        [
                            {
                                "op":"add",
                                "value":"new description 1",
                                "path":"/description"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"dataWarehouse1",
                            "name":"new name 1",
                            "description":"new description 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehouseById(this.tenant, "dataWarehouse1");
        Mockito.verify(this.dataWarehouseManagerInputPort).updateDataWarehouse(this.tenant, dataWarehouse, newDataWarehouse);
    }

    @Test
    @DisplayName("Find a data warehouse by id, as JSON")
    public void findDataWarehouseById_json() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse1");
        dataWarehouse.setName("XXXXXXX");
        Metadata dataWarehouseMetadata = new Metadata();
        dataWarehouseMetadata.set("hint", "example");
        dataWarehouse.setMetadata(dataWarehouseMetadata);

        when(this.dataWarehouseManagerInputPort.findDataWarehouseById(this.tenant, "dataWarehouse1")).thenReturn(Mono.just(dataWarehouse));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/datawarehouses/dataWarehouse1")
                .accept(Constants.DATA_DATAWAREHOUSE)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"dataWarehouse1",
                            "name":"XXXXXXX",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehouseById(this.tenant, "dataWarehouse1");
    }

    @Test
    @DisplayName("Find a data warehouse by id but not found, as JSON")
    public void findDataWarehouseByIdNotFound_json() {

        // Given
        when(this.dataWarehouseManagerInputPort.findDataWarehouseById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/datawarehouses/unknown")
                .accept(Constants.DATA_DATAWAREHOUSE)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"DATAWAREHOUSE_NOT_FOUND",
                            "message":"Data Warehouse unknown doesn't exist"
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehouseById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Start a data warehouse on a cluster that refuses: 400 naming the missing right, not a 500")
    public void startDataWarehouseRefusedByItsCluster() {
        when(this.dataWarehouseManagerInputPort.startDataWarehouse(this.tenant, "dataWarehouse1")).thenReturn(Mono.error(
                new IllegalStateException("start", new io.fabric8.kubernetes.client.KubernetesClientException("secrets \"dw-1\" is forbidden: User \"u\" "
                        + "cannot patch resource \"secrets\" in API group \"\" in the namespace \"runs\"", 403, null))));

        this.webTestClient.post().uri(getBase() + "/datawarehouses/dataWarehouse1/start").exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.code").isEqualTo("INFRASTRUCTURE_CONFIGURATION_ERROR")
                .jsonPath("$.message").value(String.class, message ->
                        org.assertj.core.api.Assertions.assertThat(message).contains("may not patch secrets in the namespace runs"))
                .jsonPath("$.traceId").isNotEmpty();
        Mockito.verify(this.dataWarehouseManagerInputPort).startDataWarehouse(this.tenant, "dataWarehouse1");
    }

    @Test
    @DisplayName("Find all data warehouses, as JSON")
    public void findDataWarehouses_json() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse1");
        dataWarehouse.setName("XXXXXXX");
        Metadata dataWarehouseMetadata = new Metadata();
        dataWarehouseMetadata.set("hint", "example");
        dataWarehouse.setMetadata(dataWarehouseMetadata);

        Pageable pageRequest = PageRequest.of(Integer.parseInt(SharedRestConstants.DEFAULT_PAGE_PARAMETER_VALUE), Integer.parseInt(SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE));

        when(this.dataWarehouseManagerInputPort.findDataWarehousesWithStatus(Mockito.eq(this.tenant), Mockito.eq(pageRequest))).thenReturn(Mono.just(new PageImpl<>(List.of(dataWarehouse))));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/datawarehouses")
                .accept(Constants.DATA_DATAWAREHOUSE)
                .exchange();

        // Then
        actions
                .expectStatus()
                .isOk()
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectBody()
                .consumeWith(System.out::println)
                .jsonPath("$.content.[0].id").isEqualTo("dataWarehouse1")
                .jsonPath("$.content.[0].name").isEqualTo("XXXXXXX");
        Mockito.verify(this.dataWarehouseManagerInputPort).findDataWarehousesWithStatus(this.tenant, pageRequest);
    }

    @Test
    @DisplayName("Create a new Trino data warehouse")
    public void createTrinoDataWarehouse() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setName("Demo");
        dataWarehouse.setDescription("Demo Trino data warehouse");
        dataWarehouse.setMetadata(metadata);

        TrinoOptions options = new TrinoOptions();
        options.setConf(Collections.singletonMap("spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND", "1"));
        options.setInstanceType("instance-type");
        dataWarehouse.setOptions(options);

        DataWarehouse expectedDataWarehouse = new DataWarehouse();
        expectedDataWarehouse.setName("Demo");
        expectedDataWarehouse.setDescription("Demo Trino data warehouse");
        expectedDataWarehouse.setId("3");
        expectedDataWarehouse.setCreated(now);
        expectedDataWarehouse.setUpdated(now);
        expectedDataWarehouse.setMetadata(metadata);
        expectedDataWarehouse.setOptions(options);

        when(this.dataWarehouseManagerInputPort.createDataWarehouse(this.tenant, dataWarehouse)).thenReturn(Mono.just(expectedDataWarehouse));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/datawarehouses")
                .contentType(Constants.DATA_DATAWAREHOUSE)
                .accept(Constants.DATA_DATAWAREHOUSE)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo Trino data warehouse",
                            "metadata": {"key1":"value1"},
                            "options": {
                                "type": "trino",
                                "instance_type": "instance-type",
                                "conf": {
                                    "spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND": "1"
                                }
                            }
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(Constants.DATA_DATAWAREHOUSE)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/datawarehouses/3")
                .expectBody().json("""
                        {
                            "id":"3",
                            "metadata":{"key1":"value1"},
                            "created":"2018-08-02T13:25:54Z",
                            "updated":"2018-08-02T13:25:54Z",
                            "name": "Demo",
                            "description": "Demo Trino data warehouse",
                            "options": {
                                "type": "trino",
                                "instance_type": "instance-type",
                                "conf": {
                                    "spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND": "1"
                                }
                            }
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).createDataWarehouse(this.tenant, dataWarehouse);
    }

    @Test
    @DisplayName("Create a new Trino data warehouse with unmanaged error")
    public void createTrinoDataWarehouseWithError() {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setName("Demo");

        DataWarehouse expectedDataWarehouse = new DataWarehouse();
        expectedDataWarehouse.setId("23");
        expectedDataWarehouse.setName("Demo data warehouse");

        when(this.dataWarehouseManagerInputPort.createDataWarehouse(this.tenant, dataWarehouse)).thenThrow(new RuntimeException());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/datawarehouses")
                .contentType(Constants.DATA_DATAWAREHOUSE)
                .accept(Constants.DATA_DATAWAREHOUSE)
                .bodyValue("""
                        {
                            "name": "Demo"
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"UNKNOWN",
                            "message":"Unknown error"
                        }
                        """);
        Mockito.verify(this.dataWarehouseManagerInputPort).createDataWarehouse(this.tenant, dataWarehouse);
    }

    private String getBase() {
        return Constants.V1;
    }
}
