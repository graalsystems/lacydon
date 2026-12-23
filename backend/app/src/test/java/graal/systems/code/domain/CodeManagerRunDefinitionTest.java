// SPDX-License-Identifier: Apache-2.0
package graal.systems.code.domain;

import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.core.AuthenticationType;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.MimeType;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * fix/lowcode-definition (2026-09-29): the {@code low-code} init container no longer sends the DAG
 * definition, only the reference of its run; the code is translated from the STORED definition, and
 * only the job's identity obtains it.
 */
class CodeManagerRunDefinitionTest {

    private static final String DEFINITION = "{\"id\":\"dag\",\"tasks\":[]}";

    private final InterpreterAdapter interpreter = Mockito.mock(InterpreterAdapter.class);
    private final LowCodeRunRepositoryAdapter runs = Mockito.mock(LowCodeRunRepositoryAdapter.class);
    private final Tenant tenant = new Tenant();
    private CodeManager codeManager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.codeManager = new CodeManager(List.of(this.interpreter), this.runs);
        Mockito.when(this.interpreter.isSupported(Mockito.any(), Mockito.eq("etl"), Mockito.eq("pandas"))).thenReturn(true);
        Mockito.when(this.runs.findLowCodeRun(this.tenant, "job-id", "run-id"))
                .thenReturn(Mono.just(new LowCodeRunRepositoryAdapter.LowCodeRun("identity-id", "pandas", DEFINITION)));
    }

    @Test
    @DisplayName("the job identity gets the code of ITS stored definition")
    void theJobIdentityGetsTheStoredDefinitionCode() {
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("etl_code_archive.zip");
        metadata.setContentType(MimeType.valueOf("application/zip"));
        Blob zip = new StringBlob(metadata, "zip");
        Mockito.when(this.interpreter.isValid(DEFINITION, "etl", "pandas")).thenReturn(Mono.just(true));
        Mockito.when(this.interpreter.translate(DEFINITION, "etl", "pandas")).thenReturn(Mono.just(zip));

        Blob result = as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id")).block();

        assertThat(result).isSameAs(zip);
        Mockito.verify(this.interpreter).translate(DEFINITION, "etl", "pandas");
    }

    @Test
    @DisplayName("another identity, or a user, receives the same response as an unknown run: RUN_NOT_FOUND")
    void anotherCallerIsRefused() {
        assertThatThrownBy(() -> as("other-identity", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("RUN_NOT_FOUND");
        assertThatThrownBy(() -> this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "run-id").block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("RUN_NOT_FOUND");
        Mockito.verify(this.interpreter, Mockito.never()).translate(Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("an unknown run, or a language other than the run's: RUN_NOT_FOUND, the same message")
    void unknownRunOrWrongMode() {
        Mockito.when(this.runs.findLowCodeRun(this.tenant, "job-id", "unknown")).thenReturn(Mono.empty());
        Mockito.when(this.interpreter.isSupported(Mockito.any(), Mockito.eq("etl"), Mockito.eq("pyspark"))).thenReturn(true);

        assertThatThrownBy(() -> as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pandas", "job-id", "unknown")).block())
                .hasMessageContaining("RUN_NOT_FOUND");
        assertThatThrownBy(() -> as("identity-id", this.codeManager.downloadCodeForRun(this.tenant, "etl", "pyspark", "job-id", "run-id")).block())
                .hasMessageContaining("RUN_NOT_FOUND");
    }

    private static <T> Mono<T> as(String clientId, Mono<T> mono) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("azp", clientId).subject(clientId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        InternalAuthentication authentication = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }
}
