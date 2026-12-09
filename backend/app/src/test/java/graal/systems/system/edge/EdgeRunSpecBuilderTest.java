package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.BlobMetadata;
import graal.systems.core.BytesBlob;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Device;
import graal.systems.system.DockerOptions;
import graal.systems.system.FileLibrary;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Library;
import graal.systems.system.NotebookOptions;
import graal.systems.system.PythonOptions;
import graal.systems.system.SparkOptions;
import graal.systems.system.port.LibraryManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code EdgeRunSpec} v1 (protocole §4.1) par type de job, et les refus nommés. */
class EdgeRunSpecBuilderTest {

    final Tenant tenant = new Tenant();
    final Device device = EdgeTestKeys.agentDevice("device-1", EdgeTestKeys.p256());
    LibraryManagerInputPort libraries;
    EdgeRunSpecBuilder builder;
    final Map<String, InstanceType> types = Map.of("small", instanceType());

    static InstanceType instanceType() {
        InstanceType type = new InstanceType();
        type.setId("small");
        type.setCpus(0.5);
        type.setMemory(DataSize.ofMegabytes(512));
        return type;
    }

    @BeforeEach
    void setUp() {
        this.tenant.setId("tenant-a");
        this.libraries = Mockito.mock(LibraryManagerInputPort.class);
        this.builder = new EdgeRunSpecBuilder(new FreemarkerRenderer(Optional.empty()),
                job -> job.getOptions() instanceof DockerOptions d ? d.getImage() : "registry.example.com/graal-runtime/python:3.11",
                this.libraries, EdgeSettings.defaults());
    }

    static Job job(graal.systems.system.Options options) {
        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("projet-1");
        job.setName("mon job");
        options.setInstanceType("small");
        job.setOptions(options);
        return job;
    }

    static JobRun run() {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setJobId("job-1");
        return run;
    }

    @SuppressWarnings("unchecked")
    static String file(Map<String, Object> spec, String path) {
        return ((List<Map<String, Object>>) spec.get("files")).stream()
                .filter(f -> path.equals(f.get("path")))
                .map(f -> new String(Base64.getDecoder().decode((String) f.get("content_b64")), StandardCharsets.UTF_8))
                .findFirst().orElseThrow(() -> new AssertionError(path + " absent de " + spec.get("files")));
    }

    @Test
    @DisplayName("python : run.sh du gabarit existant, /workspace devenu /graal/workspace, bibliothèque fichier DANS la spec")
    void python() {
        PythonOptions options = new PythonOptions();
        options.setFile("main.py");
        Job job = job(options);
        FileLibrary library = new FileLibrary();
        library.setKey("cle-1");
        job.setLibraries(List.<Library>of(library));
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("main.py");
        Mockito.when(this.libraries.findMetadataForId(this.tenant, "cle-1")).thenReturn(Mono.just(metadata));
        Mockito.when(this.libraries.downloadLibrary(this.tenant, "cle-1"))
                .thenReturn(Mono.just(new BytesBlob(metadata, "print('bonjour')".getBytes(StandardCharsets.UTF_8))));

        Map<String, Object> spec = this.builder.build(this.tenant, this.device, job, run(), this.types).block();

        assertThat(spec).containsEntry("type", "python").containsEntry("mode", "batch")
                .containsEntry("image", "registry.example.com/graal-runtime/python:3.11")
                .containsEntry("command", List.of("/bin/bash", "/graal/run.sh"))
                .containsEntry("resources", Map.of("cpu", "500m", "memory", "512Mi"))
                .containsEntry("timeout_s", 3600L);
        String runSh = file(spec, "run.sh");
        assertThat(runSh).contains("python3 /graal/workspace/'main.py'").doesNotContain(" /workspace/");
        assertThat(file(spec, "workspace/main.py")).isEqualTo("print('bonjour')");
        @SuppressWarnings("unchecked")
        Map<String, String> env = (Map<String, String>) spec.get("env");
        assertThat(env).containsEntry("GRAAL_TENANT", "tenant-a").containsEntry("GRAAL_JOB", "job-1").containsEntry("GRAAL_RUN", "run-1")
                .containsEntry("GRAAL_DEVICE", "device-1").containsEntry("PIP_TARGET", "/tmp/graal-pip");
    }

    @Test
    @DisplayName("revue sécurité (point 9) : la bibliothèque est cherchée dans le locataire DU RUN seulement (même règle que le chemin "
            + "Kubernetes : le seau du locataire) ; absente → refus nommé LIBRARY_NOT_FOUND, rien n'est téléchargé")
    void librariesAreResolvedInTheRunTenantOnly() {
        PythonOptions options = new PythonOptions();
        options.setFile("main.py");
        Job job = job(options);
        FileLibrary library = new FileLibrary();
        library.setKey("cle-d-un-autre-locataire");
        job.setLibraries(List.<Library>of(library));
        Mockito.when(this.libraries.findMetadataForId(Mockito.any(), Mockito.anyString())).thenReturn(Mono.empty());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.builder.build(this.tenant, this.device, job, run(), this.types).block())
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("LIBRARY_NOT_FOUND"));
        Mockito.verify(this.libraries).findMetadataForId(Mockito.same(this.tenant), Mockito.eq("cle-d-un-autre-locataire"));
        Mockito.verify(this.libraries, Mockito.never()).downloadLibrary(Mockito.any(), Mockito.anyString());
    }

    @Test
    @DisplayName("bash : run.sh du gabarit, paramètres du job en mots inertes")
    void bash() {
        BashOptions options = new BashOptions();
        options.setLines(List.of("echo bonjour \"$1\""));
        Job job = job(options);
        job.setParameters(List.of("a b"));

        Map<String, Object> spec = this.builder.build(this.tenant, this.device, job, run(), this.types).block();

        assertThat(spec).containsEntry("type", "bash").containsEntry("command", List.of("/bin/bash", "/graal/run.sh"));
        assertThat(file(spec, "run.sh")).contains("echo bonjour \"$1\"").contains("main 'a b'");
    }

    @Test
    @DisplayName("notebook : le notebook inline encodé, le noyau, et /graal/workspace")
    void notebook() {
        NotebookOptions options = new NotebookOptions();
        options.setSource("{\"cells\":[],\"metadata\":{},\"nbformat\":4,\"nbformat_minor\":5}");
        Map<String, Object> spec = this.builder.build(this.tenant, this.device, job(options), run(), this.types).block();

        assertThat(spec).containsEntry("type", "notebook");
        assertThat(file(spec, "run.sh")).contains("GRAAL_NB_KERNEL='python3'").contains("cd /graal/workspace");
    }

    @Test
    @DisplayName("docker ponctuel : son image, sa commande par /bin/sh -c ; continu : mode service, port déclaré")
    void docker() {
        DockerOptions options = new DockerOptions();
        options.setImage("registry.example.com/client/capteur:1.2");
        options.setCommand("exec /app/serve");
        options.setPort("8080");
        Job batch = job(options);
        Map<String, Object> spec = this.builder.build(this.tenant, this.device, batch, run(), this.types).block();
        assertThat(spec).containsEntry("type", "docker").containsEntry("mode", "batch")
                .containsEntry("image", "registry.example.com/client/capteur:1.2")
                .containsEntry("command", List.of("/bin/sh", "-c", "exec /app/serve", "graal-docker"))
                .containsEntry("ports", List.of(Map.of("name", "http", "port", 8080)));

        Job service = job(options);
        service.setContinuous(true);
        assertThat(this.builder.build(this.tenant, this.device, service, run(), this.types).block())
                .containsEntry("mode", "service").doesNotContainKey("timeout_s");
    }

    @Test
    @DisplayName("refusés en le nommant : type hors des quatre, python continu, identité, secrets, identifiants de registre")
    void refusals() {
        assertRefused(job(new SparkOptions()), "DEVICE_JOB_TYPE_UNSUPPORTED");
        Job continuousPython = job(new PythonOptions());
        continuousPython.setContinuous(true);
        assertRefused(continuousPython, "DEVICE_JOB_TYPE_UNSUPPORTED");
        Job withIdentity = job(new PythonOptions());
        withIdentity.setIdentityId("identite-1");
        assertRefused(withIdentity, "DEVICE_IDENTITY_UNSUPPORTED");
        Job withSecrets = job(new PythonOptions());
        withSecrets.setSecrets(List.of("secret-1"));
        assertRefused(withSecrets, "DEVICE_IDENTITY_UNSUPPORTED");
        DockerOptions credentials = new DockerOptions();
        credentials.setImage("registry.example.com/client/x:1");
        credentials.setCredentials("{\"auths\":{}}");
        assertRefused(job(credentials), "DEVICE_IDENTITY_UNSUPPORTED");
        BashOptions badEnv = new BashOptions();
        badEnv.setLines(List.of("true"));
        badEnv.setEnv(Map.of("GRAAL_EDGE_TOKEN", "x"));
        assertRefused(job(badEnv), "INVALID_DEFINITION");
    }

    @Test
    @DisplayName("une bibliothèque plus grosse que le plafond du message : DEVICE_SPEC_TOO_LARGE, lecture arrêtée")
    void tooLarge() {
        EdgeRunSpecBuilder small = new EdgeRunSpecBuilder(new FreemarkerRenderer(Optional.empty()), job -> "image", this.libraries,
                EdgeSettings.defaults().withMaxMessageBytes(1024));
        PythonOptions options = new PythonOptions();
        options.setFile("gros.py");
        Job job = job(options);
        FileLibrary library = new FileLibrary();
        library.setKey("cle-2");
        job.setLibraries(List.<Library>of(library));
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("gros.py");
        Mockito.when(this.libraries.findMetadataForId(this.tenant, "cle-2")).thenReturn(Mono.just(metadata));
        Mockito.when(this.libraries.downloadLibrary(this.tenant, "cle-2")).thenReturn(Mono.just(new BytesBlob(metadata, new byte[4096])));

        assertThatThrownBy(() -> small.build(this.tenant, this.device, job, run(), this.types).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DEVICE_SPEC_TOO_LARGE"));
    }

    private void assertRefused(Job job, String code) {
        assertThat(EdgeRunSpecBuilder.refusal(this.device, job)).hasValueSatisfying(e ->
                assertThat(((InternalException) e).getError().getCode()).as(job.getOptions().getClass().getSimpleName()).isEqualTo(code));
        assertThatThrownBy(() -> this.builder.build(this.tenant, this.device, job, run(), this.types).block())
                .isInstanceOf(InternalException.class);
    }
}
