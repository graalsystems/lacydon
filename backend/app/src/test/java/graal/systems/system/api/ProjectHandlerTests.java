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

import graal.systems.system.*;
import graal.systems.core.Constraints;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.*;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class ProjectHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.jobManagerInputPort, this.tenantWebArgumentResolver, this.projectManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.jobManagerInputPort, this.tenantWebArgumentResolver, this.projectManagerInputPort);
    }

    @Test
    @DisplayName("Update an project by id, as JSON")
    public void updateProjectById_json() {

        // Given
        Project project = new Project();
        project.setId("project1");
        project.setName("XXXXXXX");
        Metadata projectMetadata = new Metadata();
        projectMetadata.set("hint", "example");
        project.setMetadata(projectMetadata);

        Project newProject = new Project();
        newProject.setId("project1");
        newProject.setName("new name 1");
        Metadata newProjectMetadata = new Metadata();
        newProjectMetadata.set("hint", "example");
        newProject.setMetadata(newProjectMetadata);

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(project));
        when(this.projectManagerInputPort.updateProject(this.tenant, project, newProject)).thenReturn(Mono.just(newProject));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_PROJECT)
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
                .expectHeader().contentType(Constants.DATA_PROJECT)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"project1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.projectManagerInputPort).updateProject(this.tenant, project, newProject);
    }

    @Test
    @DisplayName("Find an project by id, as JSON")
    public void findProjectById_json() {

        // Given
        Project project = new Project();
        project.setId("project1");
        project.setName("XXXXXXX");
        Metadata projectMetadata = new Metadata();
        projectMetadata.set("hint", "example");
        project.setMetadata(projectMetadata);

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(project));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/projects/project1")
                .accept(Constants.DATA_PROJECT)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_PROJECT)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"project1",
                            "name":"XXXXXXX",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
    }

    @Test
    @DisplayName("Find an project by id but not found, as JSON")
    public void findProjectByIdNotFound_json() {

        // Given
        when(this.projectManagerInputPort.findProjectById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/projects/unknown")
                .accept(Constants.DATA_PROJECT)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"PROJECT_NOT_FOUND",
                            "message":"Project unknown doesn't exist"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Find all projects, as JSON")
    public void findProjects_json() {

        // Given
        Project project = new Project();
        project.setId("project1");
        project.setName("XXXXXXX");
        Metadata projectMetadata = new Metadata();
        projectMetadata.set("hint", "example");
        project.setMetadata(projectMetadata);
        when(this.projectManagerInputPort.findProjects(this.tenant)).thenReturn(Flux.just(project));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/projects")
                .accept(Constants.DATA_PROJECT)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_PROJECT)
                .expectBody().json("""
                        [
                            {
                                "created":null,
                                "description":null,
                                "metadata": {
                                    "hint":"example"
                                },
                                "id":"project1",
                                "name":"XXXXXXX",
                                "updated":null
                            }
                        ]
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjects(this.tenant);
    }

    @Test
    @DisplayName("Create a new Spark job")
    public void createSparkJob() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        Job job = new Job();
        job.setScope("user");
        job.setName("Demo");
        job.setDescription("Demo Spark job");
        job.setMaxRetries(1);
        job.setTimeoutSeconds(3600L);
        job.setMetadata(metadata);
        job.setParameters(Arrays.asList("--path", "test"));
        SparkOptions options = new SparkOptions();
        options.setMainClassName("fr.layer4.data.spark.processing.Demo");
        options.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("data-processing-quality-1.0-SNAPSHOT-uber.jar");
        options.setMainLibrary(mainLibrary);
        options.setConf(Collections.singletonMap("spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND", "1"));
        options.setInstanceType("instance-type");
        options.setExecutorInstanceType("executor-instance-type");
        options.setDriverInstanceType("driver-instance-type");
        job.setOptions(options);

        Job expectedJob = new Job();
        expectedJob.setName("Demo");
        expectedJob.setDescription("Demo Spark job");
        expectedJob.setId("3");
        expectedJob.setCreated(now);
        expectedJob.setUpdated(now);
        expectedJob.setMaxRetries(1);
        expectedJob.setTimeoutSeconds(3600L);
        expectedJob.setMetadata(metadata);
        expectedJob.setParameters(Arrays.asList("--path", "test"));
        expectedJob.setOptions(options);

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.jobManagerInputPort.createJob(this.tenant, expectedProject, job)).thenReturn(Mono.just(expectedJob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/jobs")
                .contentType(Constants.DATA_JOB)
                .accept(Constants.DATA_JOB)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo Spark job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "metadata": {"key1":"value1"},
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "spark",
                                "instance_type": "instance-type",
                                "executor_instance_type": "executor-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "main_class_name": "fr.layer4.data.spark.processing.Demo",
                                "docker_image": "spark:3.0.1-jre11-hadoop3.2-azure",
                                "main_library": {
                                    "type": "file",
                                    "key": "data-processing-quality-1.0-SNAPSHOT-uber.jar"
                                },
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
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/jobs/3")
                .expectBody().json("""
                        {
                            "id":"3",
                            "metadata":{"key1":"value1"},
                            "created":"2018-08-02T13:25:54Z",
                            "updated":"2018-08-02T13:25:54Z",
                            "name": "Demo",
                            "description": "Demo Spark job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "spark",
                                "instance_type": "instance-type",
                                "executor_instance_type": "executor-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "main_class_name": "fr.layer4.data.spark.processing.Demo",
                                "docker_image": "spark:3.0.1-jre11-hadoop3.2-azure",
                                "main_library": {
                                    "type": "file",
                                    "key": "data-processing-quality-1.0-SNAPSHOT-uber.jar"
                                },
                                "conf": {
                                    "spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND": "1"
                                }
                            }
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectToEdit(this.tenant, "23");
        Mockito.verify(this.jobManagerInputPort).createJob(this.tenant, expectedProject, job);
    }

    @Test
    @DisplayName("Create a new Spark job with unmanaged error")
    public void createSparkJobWithError() {

        // Given
        Job job = new Job();
        job.setScope("user");
        job.setName("Demo");

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.jobManagerInputPort.createJob(this.tenant, expectedProject, job)).thenThrow(new RuntimeException());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/jobs")
                .contentType(Constants.DATA_JOB)
                .accept(Constants.DATA_JOB)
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
        Mockito.verify(this.projectManagerInputPort).findProjectToEdit(this.tenant, "23");
        Mockito.verify(this.jobManagerInputPort).createJob(this.tenant, expectedProject, job);
    }

    @Test
    @DisplayName("Create a new PySpark job")
    public void createPySparkJob() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        Job job = new Job();
        job.setScope("user");
        job.setName("Demo");
        job.setDescription("Demo PySpark job");
        job.setMaxRetries(1);
        job.setTimeoutSeconds(3600L);
        job.setMetadata(metadata);
        job.setParameters(Arrays.asList("--path", "test"));
        SparkOptions options = new SparkOptions();
        options.setDockerImage("spark-py:3.0.1-jre11-hadoop3.2-azure");
//        options.setPyFiles(Arrays.asList("deps.zip"));
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("data-processing-quality-1.0-SNAPSHOT-uber.whl");
        options.setMainLibrary(mainLibrary);
        options.setConf(Collections.singletonMap("spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND", "1"));
        options.setInstanceType("instance-type");
        options.setExecutorInstanceType("executor-instance-type");
        options.setDriverInstanceType("driver-instance-type");
        job.setOptions(options);

        Job expectedJob = new Job();
        expectedJob.setName("Demo");
        expectedJob.setDescription("Demo PySpark job");
        expectedJob.setId("3");
        expectedJob.setCreated(now);
        expectedJob.setUpdated(now);
        expectedJob.setMaxRetries(1);
        expectedJob.setTimeoutSeconds(3600L);
        expectedJob.setMetadata(metadata);
        expectedJob.setParameters(Arrays.asList("--path", "test"));
        expectedJob.setOptions(options);

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.jobManagerInputPort.createJob(this.tenant, expectedProject, job)).thenReturn(Mono.just(expectedJob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/jobs")
                .contentType(Constants.DATA_JOB)
                .accept(Constants.DATA_JOB)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo PySpark job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "metadata": {"key1":"value1"},
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "spark",
                                "docker_image": "spark-py:3.0.1-jre11-hadoop3.2-azure",
                                "instance_type": "instance-type",
                                "executor_instance_type": "executor-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "main_library": {
                                    "type": "file",
                                    "key": "data-processing-quality-1.0-SNAPSHOT-uber.whl"
                                },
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
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/jobs/3")
                .expectBody().json("""
                        {
                            "id":"3",
                            "metadata":{"key1":"value1"},
                            "created":"2018-08-02T13:25:54Z",
                            "updated":"2018-08-02T13:25:54Z",
                            "name": "Demo",
                            "description": "Demo PySpark job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "spark",
                                "instance_type": "instance-type",
                                "executor_instance_type": "executor-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "docker_image": "spark-py:3.0.1-jre11-hadoop3.2-azure",
                                "main_library": {
                                    "type": "file",
                                    "key": "data-processing-quality-1.0-SNAPSHOT-uber.whl"
                                },
                                "conf": {
                                    "spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND": "1"
                                }
                            }
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectToEdit(this.tenant, "23");
        Mockito.verify(this.jobManagerInputPort).createJob(this.tenant, expectedProject, job);
    }

    @Test
    @DisplayName("Create a new Bash job")
    public void createBashJob() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        Job job = new Job();
        job.setName("Demo");
        job.setScope("user");
        job.setDescription("Demo Bash job");
        job.setMaxRetries(1);
        job.setTimeoutSeconds(3600L);
        job.setMetadata(metadata);
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-1");
        job.setLibraries(Arrays.asList(fileLibrary));
        job.setParameters(Arrays.asList("--path", "test"));
        BashOptions options = new BashOptions();
        options.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
        options.setLines(Arrays.asList("cowsay"));
        job.setOptions(options);

        Job expectedJob = new Job();
        expectedJob.setName("Demo");
        expectedJob.setDescription("Demo Bash job");
        expectedJob.setId("3");
        expectedJob.setCreated(now);
        expectedJob.setUpdated(now);
        expectedJob.setMaxRetries(1);
        expectedJob.setTimeoutSeconds(3600L);
        expectedJob.setMetadata(metadata);
        expectedJob.setLibraries(Arrays.asList(fileLibrary));
        expectedJob.setParameters(Arrays.asList("--path", "test"));
        BashOptions expectedOptions = new BashOptions();
        expectedOptions.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
        expectedOptions.setLines(Arrays.asList("cowsay"));
        expectedOptions.setInstanceType("instance-type");
        expectedJob.setOptions(expectedOptions);

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.jobManagerInputPort.createJob(tenant, expectedProject, job)).thenReturn(Mono.just(expectedJob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/jobs")
                .contentType(Constants.DATA_JOB)
                .accept(Constants.DATA_JOB)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo Bash job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "metadata": {"key1":"value1"},
                            "libraries": [{"key":"key-1", "type":"file"}],
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "bash",
                                "instance_type": "instance-type",
                                "docker_image": "spark:3.0.1-jre11-hadoop3.2-azure",
                                "lines": ["cowsay"]
                            }
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/jobs/3")
                .expectBody().json("""
                        {
                            "id":"3",
                            "metadata":{"key1":"value1"},
                            "created":"2018-08-02T13:25:54Z",
                            "updated":"2018-08-02T13:25:54Z",
                            "name": "Demo",
                            "description": "Demo Bash job",
                            "libraries": [{"key":"key-1", "type":"file"}],
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "bash",
                                "instance_type": "instance-type",
                                "docker_image": "spark:3.0.1-jre11-hadoop3.2-azure",
                                "lines": ["cowsay"]
                            }
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectToEdit(this.tenant, "23");
        Mockito.verify(this.jobManagerInputPort).createJob(this.tenant, expectedProject, job);
    }

    @Test
    @DisplayName("Create a new Dask job")
    public void createDaskJob() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        Job job = new Job();
        job.setName("Demo");
        job.setScope("user");
        job.setDescription("Demo Dask job");
        job.setMaxRetries(1);
        job.setTimeoutSeconds(3600L);
        job.setMetadata(metadata);
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-1");
        job.setLibraries(Arrays.asList(fileLibrary));
        job.setParameters(Arrays.asList("--path", "test"));
        DaskOptions options = new DaskOptions();
        options.setDockerImage("docker.io/graalsystems/dask:2022.2.1-release-1");
        options.setPackageName("dask-ml-example");
        options.setModuleName("test");
        options.setFunctionName("function_test");
        options.setNumberWorkers(2);
        options.setNumberWorkersMax(2);
        options.setInstanceType("instance-type");
        options.setWorkerInstanceType("worker-instance-type");
        options.setDriverInstanceType("driver-instance-type");
        job.setOptions(options);

        Job expectedJob = new Job();
        expectedJob.setName("Demo");
        expectedJob.setDescription("Demo Dask job");
        expectedJob.setId("3");
        expectedJob.setCreated(now);
        expectedJob.setUpdated(now);
        expectedJob.setMaxRetries(1);
        expectedJob.setTimeoutSeconds(3600L);
        expectedJob.setMetadata(metadata);
        expectedJob.setLibraries(Arrays.asList(fileLibrary));
        expectedJob.setParameters(Arrays.asList("--path", "test"));
        DaskOptions expectedOptions = new DaskOptions();
        expectedOptions.setDockerImage("docker.io/graalsystems/dask:2022.2.1-release-1");
        expectedOptions.setPackageName("dask-ml-example");
        expectedOptions.setModuleName("test");
        expectedOptions.setFunctionName("function_test");
        expectedOptions.setNumberWorkers(2);
        expectedOptions.setNumberWorkersMax(2);
        expectedOptions.setInstanceType("instance-type");
        expectedOptions.setWorkerInstanceType("worker-instance-type");
        expectedOptions.setDriverInstanceType("driver-instance-type");
        expectedJob.setOptions(expectedOptions);

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.jobManagerInputPort.createJob(tenant, expectedProject, job)).thenReturn(Mono.just(expectedJob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/jobs")
                .contentType(Constants.DATA_JOB)
                .accept(Constants.DATA_JOB)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo Dask job",
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "metadata": {"key1":"value1"},
                            "libraries": [{"key":"key-1", "type":"file"}],
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "dask",
                                "instance_type": "instance-type",
                                "worker_instance_type": "worker-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "docker_image": "docker.io/graalsystems/dask:2022.2.1-release-1",
                                "package_name": "dask-ml-example",
                                "module_name": "test",
                                "function_name": "function_test",
                                "number_workers": 2,
                                "number_workers_max": 2
                            }
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/jobs/3")
                .expectBody().json("""
                        {
                            "id":"3",
                            "metadata":{"key1":"value1"},
                            "created":"2018-08-02T13:25:54Z",
                            "updated":"2018-08-02T13:25:54Z",
                            "name": "Demo",
                            "description": "Demo Dask job",
                            "libraries": [{"key":"key-1", "type":"file"}],
                            "timeout_seconds": 3600,
                            "max_retries": 1,
                            "parameters": ["--path", "test"],
                            "schedule":{"type":"once"},
                            "options": {
                                "type": "dask",
                                "instance_type": "instance-type",
                                "worker_instance_type": "worker-instance-type",
                                "driver_instance_type": "driver-instance-type",
                                "docker_image": "docker.io/graalsystems/dask:2022.2.1-release-1",
                                "package_name": "dask-ml-example",
                                "module_name": "test",
                                "function_name": "function_test",
                                "number_workers": 2,
                                "number_workers_max": 2
                            }
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectToEdit(this.tenant, "23");
        Mockito.verify(this.jobManagerInputPort).createJob(this.tenant, expectedProject, job);
    }

    @Test
    @DisplayName("Find a job by an id, but not found")
    public void findById_notfound() {

        // Given
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs/1")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"JOB_NOT_FOUND",
                            "message":"Job id 1 doesn't exist"
                        }
                        """)
        ;
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Delete a job by an id")
    public void deleteJobByJobId_json() {

        // Given
        when(this.jobManagerInputPort.deleteJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/jobs/1")
                .exchange();

        // Then
        actions
                .expectStatus().isAccepted();
        Mockito.verify(this.jobManagerInputPort).deleteJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Delete a job by an id, but not found")
    public void deleteJobByJobId_notFound() {

        // Given
        when(this.jobManagerInputPort.deleteJobByJobId(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/jobs/1")
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"JOB_NOT_FOUND",
                            "message":"Job id 1 doesn't exist"
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).deleteJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Find a job by an id, as JSON")
    public void findById_json() {

        // Given
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs/1")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectBody().json("""
                        {
                           "id":"123",
                           "name":"Test",
                           "metadata":{"key1":"value1"},
                           "created":"2018-08-02T13:25:54Z",
                           "updated":"2018-08-02T13:25:54Z"
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Create a new workflow")
    public void createWorkflow() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);

        Workflow workflow = new Workflow();
        workflow.setName("Demo");
        workflow.setDescription("Demo workflow");
        workflow.setMetadata(metadata);
        workflow.setParameters(Map.of("path", "test"));
        List<Task> tasks = new ArrayList<>();
        StartTask start = new StartTask();
        start.setName("start");
        tasks.add(start);
        JobTask step1 = new JobTask();
        step1.setName("step-1");
        step1.setRef("job-id-1");
        step1.setDepends(Arrays.asList("start"));
        tasks.add(step1);
        ScriptTask step2 = new ScriptTask();
        step2.setName("step-2");
        step2.setScript("echo \"Hello world\"");
        step2.setDepends(Arrays.asList("step-1"));
        tasks.add(step2);
        EndTask end = new EndTask();
        end.setName("end");
        end.setDepends(Arrays.asList("step-2"));
        tasks.add(end);
        workflow.setTasks(tasks);

        Workflow expectedWorkflow = new Workflow();
        expectedWorkflow.setName("Demo");
        expectedWorkflow.setDescription("Demo workflow");
        expectedWorkflow.setId("3");
        expectedWorkflow.setCreated(now);
        expectedWorkflow.setUpdated(now);
        expectedWorkflow.setMetadata(metadata);
        expectedWorkflow.setParameters(Map.of("path", "test"));
        expectedWorkflow.setTasks(tasks);

        Project expectedProject = new Project();
        expectedProject.setId("23");
        expectedProject.setName("Demo project");

        when(this.projectManagerInputPort.findProjectById(this.tenant, "23")).thenReturn(Mono.just(expectedProject));
        when(this.workflowManagerInputPort.createWorkflow(this.tenant, expectedProject, workflow)).thenReturn(Mono.just(expectedWorkflow));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/projects/23/workflows")
                .contentType(Constants.DATA_WORKFLOW)
                .accept(Constants.DATA_WORKFLOW)
                .bodyValue("""
                        {
                            "name": "Demo",
                            "description": "Demo workflow",
                            "metadata": {"key1":"value1"},
                            "parameters": {"path": "test"},
                            "schedule":{"type":"once"},
                            "tasks": [
                                {"type":"start","name":"start"},
                                {"type":"job","name":"step-1","ref":"job-id-1","depends":["start"]},
                                {
                                    "name": "step-2",
                                    "type": "script",
                                    "script": "echo \\"Hello world\\"",
                                    "depends": ["step-1"]
                                },
                                {"type":"end","name":"end","depends":["step-2"]}
                            ]
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(Constants.DATA_WORKFLOW)
                .expectHeader().valueEquals("Location", "http://localhost:" + this.port + "/api/v1/workflows/3")
                .expectBody().json("""
                        {
                            "name": "Demo",
                            "description": "Demo workflow",
                            "metadata": {"key1":"value1"},
                            "parameters": {"path": "test"},
                            "schedule":{"type":"once"},
                            "tasks": [
                                {"type":"start","name":"start"},
                                {"type":"job","name":"step-1","ref":"job-id-1","depends":["start"]},
                                {
                                    "name": "step-2",
                                    "type": "script",
                                    "script": "echo \\"Hello world\\"",
                                    "depends": ["step-1"]
                                },
                                {"type":"end","name":"end","depends":["step-2"]}
                            ]
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "23");
        Mockito.verify(this.workflowManagerInputPort).createWorkflow(this.tenant, expectedProject, workflow);
    }

    private Job getJob() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        Job job = new Job();
        job.setId("123");
        job.setCreated(now);
        job.setUpdated(now);
        job.setName("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        job.setMetadata(metadata);
        return job;
    }

    private JobRun getRun() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        JobRun jobRun = new JobRun();
        jobRun.setId("123");
        jobRun.setCreated(now);
        jobRun.setUpdated(now);
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        jobRun.setMetadata(metadata);
        return jobRun;
    }

    private String getBase() {
        return Constants.V1;
    }
}
